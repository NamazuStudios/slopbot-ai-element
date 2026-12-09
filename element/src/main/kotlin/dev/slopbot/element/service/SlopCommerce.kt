package dev.slopbot.element.service

import com.fasterxml.jackson.databind.ObjectMapper
import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.getelements.elements.sdk.model.application.Application
import dev.getelements.elements.sdk.model.goods.CreateItemRequest
import dev.getelements.elements.sdk.model.goods.ItemCategory
import dev.getelements.elements.sdk.model.goods.ProductBundle
import dev.getelements.elements.sdk.model.application.ProductBundleReward
import dev.getelements.elements.sdk.model.exception.DuplicateException
import dev.getelements.elements.sdk.model.profile.Profile
import dev.getelements.elements.sdk.model.receipt.CreateReceiptRequest
import dev.getelements.elements.sdk.model.user.User
import dev.getelements.elements.sdk.service.goods.ItemService
import dev.getelements.elements.sdk.service.goods.ProductBundleService
import dev.getelements.elements.sdk.service.goods.ProductSkuSchemaService
import dev.getelements.elements.sdk.service.inventory.SimpleInventoryItemService
import dev.getelements.elements.sdk.service.receipt.ReceiptService
import dev.getelements.elements.sdk.service.rewardissuance.RewardIssuanceService
import dev.getelements.elements.sdk.service.user.UserService
import dev.getelements.elements.sdk.util.SimpleAttributes
import dev.slopbot.element.AttrUnwrap
import dev.slopbot.element.dao.SlopPlanDao
import dev.slopbot.element.model.SlopPlan
import jakarta.inject.Inject
import org.slf4j.LoggerFactory

/**
 * The commerce operations (Commerce — Slop Tokens, Packs, Subscription &
 * Twitch Bits — Design): two currencies ([ITEM_WALLET] the persistent
 * paid-credit wallet, [ITEM_QUOTA] the use-it-or-lose-it monthly
 * Plan-credit stack), the one-subscription rule ([SlopPlan]), the burn in
 * the slop-creation path (Plan credits first, then paid — always the
 * streamer's balances), and the fulfillment paths.
 *
 * CONSTRUCTED PER REQUEST (the SlopAuth pattern — the module binds it
 * non-eager): the platform services inject directly and resolve against
 * the REQUEST's auth scope. Never make this a singleton — the platform's
 * user-scoped service providers freeze their identity at first
 * construction, so a singleton would bake one request's identity into
 * every later call.
 */
class SlopCommerce @Inject constructor(
    private val planDao: SlopPlanDao,
    private val checkoutRegistry: SlopCheckoutRegistry,
    // The config surface: pure state (no user identity) — safe to inject
    // into a per-request service; the provider catalog + the keys live here.
    private val config: dev.slopbot.element.engine.SlopConfig,
    // The platform services as LAZY PROVIDERS: the platform's providers
    // freeze their identity at first construction, so the first get() must
    // happen INSIDE the system scope (SlopCommerceScopes.asSystem — the
    // caller's job). Direct injection froze whichever scope touched the
    // first construction (seen live: the streamer's requests 500'd on the
    // SKU-schema provider's unprivileged check).
    private val itemServiceProvider: jakarta.inject.Provider<ItemService>,
    private val inventoryProvider: jakarta.inject.Provider<SimpleInventoryItemService>,
    private val skuSchemasProvider: jakarta.inject.Provider<ProductSkuSchemaService>,
    private val bundlesProvider: jakarta.inject.Provider<ProductBundleService>,
    private val rewardIssuancesProvider: jakarta.inject.Provider<RewardIssuanceService>,
    private val receiptsProvider: jakarta.inject.Provider<ReceiptService>,
    private val userServiceProvider: jakarta.inject.Provider<UserService>,
    // The platform's direct DAO (the 2026-12-09 fix): findUserByNameOrEmail
    // resolves the live tenant where the SDK user search does not — the same
    // lookup the engine's credit-back path already proved working.
    private val userDaoProvider: jakarta.inject.Provider<dev.getelements.elements.sdk.dao.UserDao>,
) {

    private val log = LoggerFactory.getLogger(SlopCommerce::class.java)
    private val mapper = ObjectMapper()

    private val element: Element by lazy {
        ElementSupplier.getElementLocal(SlopCommerce::class.java).get()
    }
    private val itemService get() = itemServiceProvider.get()
    private val inventory get() = inventoryProvider.get()
    private val skuSchemas get() = skuSchemasProvider.get()
    private val bundles get() = bundlesProvider.get()
    private val rewardIssuances get() = rewardIssuancesProvider.get()
    private val receipts get() = receiptsProvider.get()
    private val userService get() = userServiceProvider.get()

    init {
        // The freeze-control: the FIRST resolution of each platform service
        // happens HERE — inside whatever scope constructed this instance
        // (the caller's asSystem) — so the providers freeze as the
        // superuser variants. The tests' dead providers throw; swallowed.
        try {
            itemService; inventory; skuSchemas; bundles; rewardIssuances; receipts; userService
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------
    // Scope entry — the commerce primitives' user-context requirement.
    // ------------------------------------------------------------------
    /** The element's application id — the deployment attribute. */
    private fun applicationId(): String = AttrUnwrap.unwrap(
        element.getElementRecord().attributes()
            .getAttributeOptional("dev.slopbot.element.application.id").orElse(null)
    ) ?: ""

    /**
     * The profile the commerce primitives need: the bundle service reads
     * ONLY profile.getApplication().getId(), so a synthetic Profile POJO
     * carrying the real user + the application id (the deployment
     * attribute) is honest — and immune to the platform's request-scoped
     * service freezing.
     */
    private fun profileFor(user: User): Profile {
        val appId = applicationId()
        if (appId.isEmpty()) throw IllegalStateException(
            "dev.slopbot.element.application.id is not set on the deployment — the commerce surface cannot resolve the tenant's application")
        val app = Application()
        app.id = appId
        val synthetic = Profile()
        synthetic.user = user
        synthetic.application = app
        return synthetic
    }

    /** Run a block inside a user-scoped ElementScope for the target user —
     * via the ElementScopes util (the auth filter's recipe): the platform's
     * services read the sdk-service element's scope, which element.withScope()
     * (my element's own) never reaches. */
    fun <T> asUser(user: User, block: () -> T): T {
        val attrs = SimpleAttributes(mapOf(
            User.USER_ATTRIBUTE to user,
            Profile.PROFILE_ATTRIBUTE to profileFor(user),
            Application.APPLICATION_ATTRIBUTE to profileFor(user).application,
        ))
        val handle = try {
            dev.getelements.elements.sdk.util.ElementScopes.builder()
                .withRegistry(element.getElementRegistry())
                .withAttributes(attrs)
                .withNameFrom(SlopCommerce::class.java)
                .withElementsNamed("dev.getelements.elements.sdk.service")
                .build()
                .enter()
        } catch (_: Exception) { null }
        if (handle == null) return block()
        handle.use { return block() }
    }

    /** The scope attributes for the target user (the events consumer's bootstrap uses this shape too). */
    fun scopeAttributes(user: User): SimpleAttributes {
        val profile = profileFor(user)
        return SimpleAttributes(mapOf(
            User.USER_ATTRIBUTE to user,
            Profile.PROFILE_ATTRIBUTE to profile,
            Application.APPLICATION_ATTRIBUTE to profile.application,
        ))
    }

    // ------------------------------------------------------------------
    // Startup — the currencies + both SKU schemas (application-independent;
    // runs inside the first commerce request's scope).
    // ------------------------------------------------------------------
    fun ensureCatalog() {
        try {
            skuSchemas.ensureProductSkuSchema("stripe")
            skuSchemas.ensureProductSkuSchema("com.twitch.extension")
            ensureItem(ITEM_WALLET, "Slop Token", "the persistent paid-credit wallet (PAYG packs + Bits)")
            ensureItem(ITEM_QUOTA, "Slop Token (Monthly)", "the Plan-credit stack — wiped and re-set each billing cycle")
            ensureBundles()
            log.info("commerce catalog ensured (the two currencies + both SKU schemas)")
        } catch (e: Exception) {
            log.warn("the commerce catalog ensure failed (the surface degrades): {}", e.toString())
        }
    }

    private fun ensureItem(name: String, displayName: String, description: String) {
        try {
            val existing = itemService.getItemByIdOrName(name)
            // The currency items MUST be publicVisible: the superuser's
            // cross-user inventory read returns only public items — a
            // non-public wallet reads as EMPTY (seen live: the wallet held
            // 43 tokens and the burn read 0). The model's isPublicVisible
            // defaults true and the DAO doesn't map the field back, so the
            // check lies — update UNCONDITIONALLY (idempotent).
            val upd = dev.getelements.elements.sdk.model.goods.UpdateItemRequest()
            upd.isPublicVisible = true
            itemService.updateItem(existing.id, upd)
        } catch (_: Exception) {
            val req = CreateItemRequest()
            req.name = name
            req.displayName = displayName
            req.description = description
            req.category = ItemCategory.FUNGIBLE
            req.tags = listOf("slop", "currency")
            req.isPublicVisible = true
            itemService.createItem(req)
            log.info("created the {} item", name)
        }
    }

    /** The deployment's catalog: [{kind, priceId, productId, displayName, tokens?, quota?}]. */
    fun catalog(): List<Map<String, Any?>> {
        val raw = AttrUnwrap.unwrap(
            element.getElementRecord().attributes()
                .getAttributeOptional("dev.slopbot.element.commerce.catalog").orElse(null)
        ) ?: return emptyList()
        return try {
            @Suppress("UNCHECKED_CAST")
            mapper.readValue(raw, List::class.java).map { it as Map<String, Any?> }
        } catch (_: Exception) { emptyList() }
    }

    /** Ensure the ProductBundles for the catalog (application-scoped; idempotent). */
    private fun ensureBundles() {
        val appId = applicationId()
        if (appId.isEmpty()) return
        for (entry in catalog()) {
            val productId = entry["productId"]?.toString() ?: continue
            val itemId = if (entry["kind"] == "plan") ITEM_QUOTA else ITEM_WALLET
            val quantity = ((entry["quota"] ?: entry["tokens"]) as? Number)?.toInt() ?: continue
            try {
                try {
                    bundles.getProductBundle(appId, "stripe", productId)
                    continue // exists
                } catch (_: Exception) { /* create below */ }
                val bundle = ProductBundle()
                bundle.schema = "stripe"
                val app = Application()
                app.id = appId
                bundle.application = app
                bundle.productId = productId
                bundle.displayName = entry["displayName"]?.toString() ?: productId
                bundle.setDisplay(true)
                bundle.tags = listOf("slopbot", if (entry["kind"] == "plan") "plan" else "payg")
                val reward = ProductBundleReward()
                reward.itemId = itemId
                reward.quantity = quantity
                bundle.productBundleRewards = listOf(reward)
                bundles.createProductBundle(bundle)
                log.info("created the product bundle {} → {} x{}", productId, itemId, quantity)
            } catch (e: Exception) {
                log.warn("the bundle ensure for {} failed: {}", productId, e.toString())
            }
        }
    }

    // ------------------------------------------------------------------
    // Balances + the burn.
    // ------------------------------------------------------------------
    data class Balances(val wallet: Int, val quota: Int, val quotaMax: Int)

    fun balances(user: User): Balances = asUser(user) {
        val items = inventory.getInventoryItems(0, 100, user.id).objects
        val wallet = items.firstOrNull { it.item.name == ITEM_WALLET }?.quantity ?: 0
        val quotaItem = items.firstOrNull { it.item.name == ITEM_QUOTA }
        Balances(wallet = wallet, quota = quotaItem?.quantity ?: 0, quotaMax = quotaMaxFor(user))
    }

    /** The plan's quota (the QUANTITY_SET target) — 0 without an ACTIVE plan. */
    fun quotaMaxFor(user: User): Int =
        planDao.findByUserId(user.id)?.let { if (it.status == SlopPlan.STATUS_ACTIVE) it.quota else 0 } ?: 0

    /** The user's inventory items (the events consumer's quota operations). */
    fun inventoryItems(user: User) = asUser(user) { inventory.getInventoryItems(0, 100, user.id).objects }

    /** The absolute quota write (the invoice top-off / the cancellation zeroing). */
    fun setQuota(user: User, inventoryItemId: String, quantity: Int) = asUser(user) {
        inventory.updateInventoryItem(inventoryItemId, quantity)
    }

    /**
     * The burn: 1 token per slop, Plan credits first then the wallet —
     * always the streamer's balances (viewer-triggered included). Returns
     * false when both stacks are empty (fail closed).
     */
    fun burnForBuild(streamerLogin: String): Boolean {
        val user = resolveStreamer(streamerLogin)
        if (user == null) {
            // Fail-open ONLY for an unresolvable tenant (the pre-tenancy dev
            // flow) — but LOUDLY: a silent skip here looks exactly like the
            // burn not working.
            log.warn("the burn skipped: no tenant user resolves for '{}' (the build runs free)", streamerLogin)
            return true
        }
        return asUser(user) {
            val items = inventory.getInventoryItems(0, 100, user.id).objects
            val quotaItem = items.firstOrNull { it.item.name == ITEM_QUOTA }
            if (quotaItem != null && quotaItem.quantity > 0) {
                inventory.adjustInventoryItemQuantity(quotaItem.id, user.id, -1)
                return@asUser true
            }
            val walletItem = items.firstOrNull { it.item.name == ITEM_WALLET }
            if (walletItem != null && walletItem.quantity > 0) {
                inventory.adjustInventoryItemQuantity(walletItem.id, user.id, -1)
                return@asUser true
            }
            log.info("the burn rejected the build for {} — out of Slop Tokens", streamerLogin)
            false
        }
    }

    /** The streamer's Elements user (the tenant): login == channel == the user name. */
    fun resolveStreamer(streamerLogin: String): User? {
        // The UserDao lookup FIRST (the 2026-12-09 fix): the SDK search below
        // failed to resolve the live tenant ('the burn skipped: no tenant user
        // resolves' — every build ran FREE) while the credit-back's
        // findUserByNameOrEmail resolved the same name fine, so the wallet
        // only ever moved UPWARD on failures. One lookup for both directions.
        val byNameOrEmail = try {
            userDaoProvider.get().findUserByNameOrEmail(streamerLogin).orElse(null)
        } catch (_: Exception) { null }
        if (byNameOrEmail != null && byNameOrEmail.level != User.Level.UNPRIVILEGED) return byNameOrEmail
        return try {
            val byId = userService.getUser(streamerLogin)
            if (byId.level != User.Level.UNPRIVILEGED) byId else null
        } catch (_: Exception) {
            try {
                userService.getUsers(0, 25, streamerLogin).objects
                    .firstOrNull { it.name == streamerLogin && it.level != User.Level.UNPRIVILEGED }
            } catch (_: Exception) { null }
        }
    }

    /**
     * Credit the streamer's wallet (the mulligan's credit-back, refunds,
     * and the admin/support grant). Ensures the item exists (0-first).
     * Returns the new balance.
     */
    fun creditWallet(streamerLogin: String, amount: Int): Int {
        val user = resolveStreamer(streamerLogin)
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(404).entity(mapOf("error" to "no tenant for $streamerLogin")).build())
        return asUser(user) {
            val item = inventory.getInventoryItems(0, 100, user.id).objects
                .firstOrNull { it.item.name == ITEM_WALLET }
                ?: inventory.createInventoryItem(user.id, ITEM_WALLET, 0)
            inventory.adjustInventoryItemQuantity(item.id, user.id, amount)
            item.quantity + amount
        }
    }

    fun userById(id: String): User? = try {
        val u = userService.getUser(id)
        if (u.level != User.Level.UNPRIVILEGED) u else null
    } catch (_: Exception) { null }

    fun userByIdOrEmpty(id: String): User? = userById(id)

    // ------------------------------------------------------------------
    // The provider's model list (the panel's picker — the ELM proxies the
    // provider's own /models; the browser can't: no CORS on the providers).
    // ------------------------------------------------------------------
    /** The known providers' default endpoints (mirrors the sidecar's table). */
    val DEFAULT_HOSTS = mapOf(
        "hyper" to "https://hyper.charm.land/v1",
        "opencode" to "https://opencode.ai/zen/v1",
        "anthropic" to "https://api.anthropic.com/v1",
        "openrouter" to "https://openrouter.ai/api/v1",
        "groq" to "https://api.groq.com/openai/v1",
        "mistral" to "https://api.mistral.ai/v1",
        "deepseek" to "https://api.deepseek.com/v1",
    )

    /**
     * The provider's model ids (the OpenAI-compatible GET /models). The
     * qualified ids come back ("provider/model") — the panel's picker adds
     * them straight into the approved catalog.
     */
    fun listProviderModels(providerName: String): List<String> {
        val name = providerName.trim().lowercase()
        val entry = config.inferenceProviders().firstOrNull { it["name"] == name }
        val baseURL = entry?.get("baseURL")?.toString()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_HOSTS[name]
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(404).entity(mapOf(
                    "error" to "unknown provider '$name' — configure it with a host first",
                )).build())
        val key = entry?.get("apiKey")?.toString()?.takeIf { it.isNotEmpty() }
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf(
                    "error" to "provider '$name' has no API key stored — set it in the panel first",
                )).build())
        val client = java.net.http.HttpClient.newHttpClient()
        val req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(baseURL.trimEnd('/') + "/models"))
            .header("Authorization", "Bearer $key")
            .GET()
            .build()
        val resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() != 200) {
            throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(502).entity(mapOf(
                    "error" to "the provider's /models answered ${resp.statusCode()}",
                    "body" to resp.body().take(300),
                )).build())
        }
        val node = mapper.readTree(resp.body())
        return node.get("data")?.toList()?.mapNotNull { it.get("id")?.asText() }
            ?.map { "$name/$it" }?.sorted() ?: emptyList()
    }

    // ------------------------------------------------------------------
    // Stripe checkout / portal (the stripe-element, a sibling element).
    // ------------------------------------------------------------------
    private val stripeElement: Element? by lazy {
        try {
            element.getElementRegistry()
                .find("dev.getelements.elements.stripe").findFirst().orElse(null)
        } catch (_: Exception) { null }
    }

    fun stripeAvailable(): Boolean = stripeElement != null

    private fun stripeService(): dev.getelements.elements.stripe.service.StripeService =
        stripeElement?.getServiceLocator()
            ?.getInstance(dev.getelements.elements.stripe.service.StripeService::class.java)
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(503).entity(mapOf(
                    "error" to "the stripe-element is not deployed on this instance"
                )).build())

    /**
     * Create a Stripe Checkout Session for a catalog entry. One
     * subscription at a time: a plan checkout with an ACTIVE plan → 409
     * (portal instead). Packs are purchasable while subscribed.
     */
    fun checkout(user: User, priceId: String): dev.getelements.elements.stripe.model.CreateCheckoutSessionResponse {
        val entry = catalog().firstOrNull { it["priceId"] == priceId }
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(404).entity(mapOf("error" to "no such price in the catalog")).build())
        val kind = entry["kind"]?.toString() ?: "pack"
        val productId = entry["productId"]?.toString() ?: priceId
        if (kind == "plan") {
            val existing = planDao.findByUserId(user.id)
            if (existing?.status == SlopPlan.STATUS_ACTIVE) {
                throw jakarta.ws.rs.WebApplicationException(
                    jakarta.ws.rs.core.Response.status(409).entity(mapOf(
                        "error" to "already subscribed — manage the plan in the billing portal",
                    )).build())
            }
        }
        val request = dev.getelements.elements.stripe.model.CreateCheckoutSessionRequest(
            /* customerId = */ planDao.findByUserId(user.id)?.stripeCustomerId,
            /* priceId = */ priceId,
            /* successUrl = */ elmUrl() + "/twitch-callback.html?result=authorized",
            /* cancelUrl = */ elmUrl() + "/dashboard.html",
            /* mode = */ if (kind == "plan") "subscription" else "payment",
            /* idempotencyKey = */ "slopbot.${user.id}.$priceId.${System.currentTimeMillis() / 60_000}",
            /* metadata = */ mapOf("userId" to user.id, "packId" to productId, "kind" to kind),
        )
        val response = stripeService().createCheckoutSession(request)
        checkoutRegistry.put(SlopCheckoutRegistry.Entry(
            sessionId = response.sessionId(), userId = user.id, kind = kind,
            productId = productId, priceId = priceId,
        ))
        return response
    }

    fun checkoutSession(sessionId: String) = checkoutRegistry.get(sessionId)

    fun recordCheckoutConfirmation(sessionId: String, paymentIntentId: String?, subscriptionId: String?) =
        checkoutRegistry.confirm(sessionId, paymentIntentId, subscriptionId)

    fun billingPortal(user: User): String {
        val customerId = planDao.findByUserId(user.id)?.stripeCustomerId
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(404).entity(mapOf("error" to "no billing profile — subscribe first")).build())
        return stripeService().createBillingPortalSession(customerId, elmUrl() + "/dashboard.html")
    }

    private fun elmUrl(): String = AttrUnwrap.unwrap(
        element.getElementRecord().attributes()
            .getAttributeOptional("dev.slopbot.element.elm.url").orElse(null)
    ) ?: ""

    // ------------------------------------------------------------------
    // Fulfillment — the stock idempotent path, under the user's scope.
    // ------------------------------------------------------------------
    /** processVerifiedPurchase + immediate redemption — safe to call twice. */
    fun fulfill(user: User, schema: String, productId: String, transactionId: String, rawBody: String? = null): Int {
        val issuances = asUser(user) { bundles.processVerifiedPurchase(schema, productId, transactionId) }
        var granted = 0
        for (issuance in issuances) {
            if (issuance.state == dev.getelements.elements.sdk.model.reward.RewardIssuance.State.REDEEMED) continue
            asUser(user) { rewardIssuances.redeemRewardIssuance(issuance.id) }
            granted += issuance.itemQuantity
        }
        if (schema != "stripe") { // the stripe-element writes its own receipts
            try {
                receipts.createReceipt(CreateReceiptRequest().apply {
                    this.schema = schema
                    this.originalTransactionId = transactionId
                    this.userId = user.id
                    this.purchaseTime = System.currentTimeMillis()
                    this.body = rawBody ?: "{}"
                })
            } catch (_: DuplicateException) {
                // the idempotency guard — a replay writes nothing
            }
        }
        return granted
    }

    // ------------------------------------------------------------------
    // The Bits path (Plan C).
    // ------------------------------------------------------------------
    fun bitsMinimum(): Int = AttrUnwrap.unwrap(
        element.getElementRecord().attributes()
            .getAttributeOptional("dev.slopbot.element.commerce.bits.minimum").orElse(null)
    )?.toIntOrNull() ?: 100

    /**
     * The extension frontend's post-transaction claim: the viewer's Bits
     * deposit into the STREAMER's wallet (the streamer always pays for the
     * slops). Idempotent by the Twitch transaction id.
     */
    fun bitsClaim(transactionId: String, sku: String, broadcasterLogin: String, bits: Int): Balances {
        val streamer = resolveStreamer(broadcasterLogin)
            ?: throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(404).entity(mapOf("error" to "no tenant for $broadcasterLogin")).build())
        if (bits < bitsMinimum()) {
            throw jakarta.ws.rs.WebApplicationException(
                jakarta.ws.rs.core.Response.status(400).entity(mapOf(
                    "error" to "below the minimum bit price", "minimum" to bitsMinimum(),
                )).build())
        }
        fulfill(streamer, "com.twitch.extension", sku, transactionId)
        return balances(streamer)
    }

    // ------------------------------------------------------------------
    // The plan view.
    // ------------------------------------------------------------------
    /** The plan endpoint's payload: the balances + the plan + the renewal. */
    fun planView(user: User): Map<String, Any?> {
        ensureCatalog()
        val p = planDao.findByUserId(user.id)
        val b = balances(user)
        return mapOf(
            "wallet" to b.wallet,
            "quota" to b.quota,
            "quotaMax" to b.quotaMax,
            "plan" to p?.let {
                mapOf(
                    "status" to it.status,
                    "priceId" to it.planPriceId,
                    "quota" to it.quota,
                    "currentPeriodEnd" to it.currentPeriodEnd,
                    "subscriptionId" to it.subscriptionId,
                )
            },
            "catalog" to catalog(),
            "stripeAvailable" to stripeAvailable(),
        )
    }

    companion object {
        const val ITEM_WALLET = "slop_token"
        const val ITEM_QUOTA = "slop_token_quota"
    }
}
