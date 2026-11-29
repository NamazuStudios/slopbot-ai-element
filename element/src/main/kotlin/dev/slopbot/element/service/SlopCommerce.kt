package dev.slopbot.element.service

import com.fasterxml.jackson.databind.ObjectMapper
import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.getelements.elements.sdk.annotation.ElementEventConsumer
import dev.getelements.elements.sdk.model.exception.DuplicateException
import dev.getelements.elements.sdk.model.goods.CreateItemRequest
import dev.getelements.elements.sdk.model.goods.ItemCategory
import dev.getelements.elements.sdk.model.goods.ProductBundle
import dev.getelements.elements.sdk.model.application.ProductBundleReward
import dev.getelements.elements.sdk.model.profile.Profile
import dev.getelements.elements.sdk.model.receipt.CreateReceiptRequest
import dev.getelements.elements.sdk.model.user.User
import dev.getelements.elements.sdk.service.goods.ItemService
import dev.getelements.elements.sdk.service.goods.ProductBundleService
import dev.getelements.elements.sdk.service.goods.ProductSkuSchemaService
import dev.getelements.elements.sdk.service.inventory.SimpleInventoryItemService
import dev.getelements.elements.sdk.service.profile.ProfileService
import dev.getelements.elements.sdk.service.receipt.ReceiptService
import dev.getelements.elements.sdk.service.rewardissuance.RewardIssuanceService
import dev.getelements.elements.sdk.service.user.UserService
import dev.getelements.elements.sdk.util.SimpleAttributes
import dev.slopbot.element.AttrUnwrap
import dev.slopbot.element.dao.SlopPlanDao
import dev.slopbot.element.model.SlopPlan
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * The commerce layer (Commerce — Slop Tokens, Packs, Subscription & Twitch
 * Bits — Design): two currencies ([ITEM_WALLET] the persistent paid-credit
 * wallet, [ITEM_QUOTA] the use-it-or-lose-it monthly Plan-credit stack),
 * the one-subscription rule ([SlopPlan]), the burn in the slop-creation
 * path (Plan credits first, then paid — always the streamer's balances),
 * and the fulfillment paths (Stripe checkout claim + the typed-event
 * fallback, Bits transaction claim + receipt).
 *
 * Everything monetary rides the STOCK Elements commerce primitives —
 * ProductSkuSchema / ProductBundle / RewardIssuance / Receipt / ItemLedger —
 * so deposits and burns are idempotent and auditable by construction.
 */
@Singleton
class SlopCommerce @Inject constructor(
    private val planDao: SlopPlanDao,
    // The platform services, as PROVIDERS: construction defers to call
    // time, so each resolution lands inside whatever ElementScope is active
    // (the request's auth scope for the REST surface, the asUser scope for
    // the fulfillment/consumer paths). Injecting the services directly into
    // a singleton would freeze the loading request's identity — the same
    // request-scoping trap the module documents for SlopAuth.
    private val itemServiceProvider: jakarta.inject.Provider<ItemService>,
    private val inventoryProvider: jakarta.inject.Provider<SimpleInventoryItemService>,
    private val skuSchemasProvider: jakarta.inject.Provider<ProductSkuSchemaService>,
    private val bundlesProvider: jakarta.inject.Provider<ProductBundleService>,
    private val rewardIssuancesProvider: jakarta.inject.Provider<RewardIssuanceService>,
    private val receiptsProvider: jakarta.inject.Provider<ReceiptService>,
    private val userServiceProvider: jakarta.inject.Provider<UserService>,
    private val profileServiceProvider: jakarta.inject.Provider<ProfileService>,
) {

    private val log = LoggerFactory.getLogger(SlopCommerce::class.java)
    private val mapper = ObjectMapper()
    private val catalogEnsured = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The one-time catalog ensure — runs inside the first commerce request's scope. */
    fun ensureCatalogOnce() {
        if (catalogEnsured.compareAndSet(false, true)) ensureCatalog()
    }

    /** The checkout sessions this element created (sessionId → what it is). */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, CheckoutSession>()

    fun checkoutSession(sessionId: String): CheckoutSession? = sessions[sessionId]

    fun userById(id: String): User? = try {
        userService.getUser(id)
    } catch (_: Exception) { null }

    data class CheckoutSession(
        val sessionId: String,
        val userId: String,
        val kind: String,          // "pack" | "plan"
        val productId: String,
        val priceId: String,
        var paymentIntentId: String? = null,
        var subscriptionId: String? = null,
    )

    // ------------------------------------------------------------------
    // The platform services resolve lazily from the element's own locator
    // (the codebase's established pattern — SlopAuth resolves this way).
    // ------------------------------------------------------------------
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
    private val profileService get() = profileServiceProvider.get()

    /** Run a block inside a user-scoped ElementScope (the commerce primitives' user-context requirement). */
    private fun <T> asUser(user: User, block: () -> T): T {
        val profile = profileFor(user)
        element.withScope().named("dev.getelements.elements.sdk.service")
            .with(SimpleAttributes(mapOf(
                User.USER_ATTRIBUTE to user,
                Profile.PROFILE_ATTRIBUTE to profile,
                dev.getelements.elements.sdk.model.application.Application.APPLICATION_ATTRIBUTE to profile.application,
            )))
            .enter().use { return block() }
    }

    /** The user's profile for this element's application (the bundle lookup keys off it). */
    private fun profileFor(user: User): Profile {
        val found = profileService.getProfiles(0, 20, user.name ?: user.id)
        return found.objects.firstOrNull { p -> p.user?.id == user.id }
            ?: found.objects.firstOrNull()
            ?: throw IllegalStateException("no profile for ${user.name} — the tenant's dashboard login creates it")
    }

    // ------------------------------------------------------------------
    // Startup — the currencies + both SKU schemas (application-independent).
    // The bundles ensure lazily under a profile (they are application-scoped).
    // ------------------------------------------------------------------
    fun ensureCatalog() {
        try {
            skuSchemas.ensureProductSkuSchema("stripe")
            skuSchemas.ensureProductSkuSchema("com.twitch.extension")
            ensureItem(ITEM_WALLET, "Slop Token", "the persistent paid-credit wallet (PAYG packs + Bits)")
            ensureItem(ITEM_QUOTA, "Slop Token (Monthly)", "the Plan-credit stack — wiped and re-set each billing cycle")
            log.info("commerce catalog ensured (the two currencies + both SKU schemas)")
        } catch (e: Exception) {
            log.warn("the commerce catalog ensure failed (the surface degrades): {}", e.toString())
        }
    }

    private fun ensureItem(name: String, displayName: String, description: String) {
        try {
            itemService.getItemByIdOrName(name)
        } catch (_: Exception) {
            val req = CreateItemRequest()
            req.name = name
            req.displayName = displayName
            req.description = description
            req.category = ItemCategory.FUNGIBLE
            req.tags = listOf("slop", "currency")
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
    private fun ensureBundles(profile: Profile) {
        val app = profile.application ?: return
        for (entry in catalog()) {
            val productId = entry["productId"]?.toString() ?: continue
            val itemId = if (entry["kind"] == "plan") ITEM_QUOTA else ITEM_WALLET
            val quantity = ((entry["quota"] ?: entry["tokens"]) as? Number)?.toInt() ?: continue
            try {
                try {
                    bundles.getProductBundle(app.id, "stripe", productId)
                    continue // exists
                } catch (_: Exception) { /* create below */ }
                val bundle = ProductBundle()
                bundle.schema = "stripe"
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

    fun balances(user: User): Balances {
        val items = inventory.getInventoryItems(0, 100, user.id).objects
        val wallet = items.firstOrNull { it.item.name == ITEM_WALLET }?.quantity ?: 0
        val quotaItem = items.firstOrNull { it.item.name == ITEM_QUOTA }
        return Balances(wallet = wallet, quota = quotaItem?.quantity ?: 0, quotaMax = quotaMaxFor(user))
    }

    /** The plan's quota (the QUANTITY_SET target) — 0 without an ACTIVE plan. */
    fun quotaMaxFor(user: User): Int =
        planDao.findByUserId(user.id)?.let { if (it.status == SlopPlan.STATUS_ACTIVE) it.quota else 0 } ?: 0

    /** The plan endpoint's payload: the balances + the plan + the renewal. */
    fun planView(user: User): Map<String, Any?> {
        ensureCatalogOnce()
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

    /**
     * The burn: 1 token per slop, Plan credits first then the wallet —
     * always the streamer's balances (viewer-triggered included). Returns
     * false when both stacks are empty (fail closed).
     */
    fun burnForBuild(streamerLogin: String): Boolean {
        val user = resolveStreamer(streamerLogin) ?: return true // no tenant user (pre-link dev flow) — don't gate
        val items = inventory.getInventoryItems(0, 100, user.id).objects
        val quotaItem = items.firstOrNull { it.item.name == ITEM_QUOTA }
        if (quotaItem != null && quotaItem.quantity > 0) {
            inventory.adjustInventoryItemQuantity(quotaItem.id, user.id, -1)
            return true
        }
        val walletItem = items.firstOrNull { it.item.name == ITEM_WALLET }
        if (walletItem != null && walletItem.quantity > 0) {
            inventory.adjustInventoryItemQuantity(walletItem.id, user.id, -1)
            return true
        }
        log.info("the burn rejected the build for {} — out of Slop Tokens", streamerLogin)
        return false
    }

    /** The streamer's Elements user (the tenant): login == channel == the user name. */
    fun resolveStreamer(streamerLogin: String): User? {
        // getUser(idOrName) resolves ids; the login is a NAME — search, then match exactly.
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
        val item = inventory.getInventoryItems(0, 100, user.id).objects
            .firstOrNull { it.item.name == ITEM_WALLET }
            ?: inventory.createInventoryItem(user.id, ITEM_WALLET, 0)
        inventory.adjustInventoryItemQuantity(item.id, user.id, amount)
        return item.quantity + amount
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
        val profile = profileFor(user)
        ensureBundles(profile)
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
        sessions[response.sessionId()] = CheckoutSession(response.sessionId(), user.id, kind, productId, priceId)
        return response
    }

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
        val profile = profileFor(user)
        ensureBundles(profile)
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
    // The stripe-element's typed events (the fallback fulfillment +
    // the subscription lifecycle).
    // ------------------------------------------------------------------
    @ElementEventConsumer(dev.getelements.elements.stripe.StripeEvents.CHECKOUT_SESSION_COMPLETED)
    fun onCheckoutSessionCompleted(event: dev.getelements.elements.stripe.event.StripeCheckoutSessionCompletedEvent) {
        val meta = event.metadata() ?: return
        val userId = meta["userId"] ?: return
        val user = try { userService.getUser(userId) } catch (_: Exception) { return }
        val session = sessions.computeIfAbsent(event.sessionId()) {
            CheckoutSession(event.sessionId(), userId, meta["kind"] ?: "pack", meta["packId"] ?: "", "")
        }
        session.paymentIntentId = event.paymentIntentId()
        session.subscriptionId = event.subscriptionId()
        when (meta["kind"]) {
            "plan" -> {
                val plan = planDao.findByUserId(userId) ?: SlopPlan()
                plan.userId = userId
                plan.stripeCustomerId = event.customerId() ?: ""
                plan.subscriptionId = event.subscriptionId() ?: ""
                val entry = catalog().firstOrNull { it["productId"] == meta["packId"] }
                plan.planPriceId = entry?.get("priceId")?.toString() ?: ""
                plan.quota = (entry?.get("quota") as? Number)?.toInt() ?: plan.quota
                plan.status = SlopPlan.STATUS_ACTIVE
                plan.updatedAt = System.currentTimeMillis()
                planDao.put(plan)
                log.info("the subscription started for {} ({})", userId, plan.planPriceId)
            }
            else -> event.paymentIntentId()?.let { pi ->
                val granted = fulfill(user, "stripe", session.productId, pi)
                log.info("the webhook fulfilled a pack for {} (+{} tokens)", userId, granted)
            }
        }
    }

    @ElementEventConsumer(dev.getelements.elements.stripe.StripeEvents.RAW_WEBHOOK)
    fun onRawWebhook(event: dev.getelements.elements.stripe.event.StripeRawEvent) {
        try {
            when (event.type()) {
                "invoice.payment_succeeded" -> {
                    val payload = mapper.readTree(event.rawJson())
                    val invoice = payload.get("data")?.get("object") ?: return
                    val subscriptionId = invoice.get("subscription")?.asText("") ?: ""
                    val invoiceId = invoice.get("id")?.asText("") ?: return
                    if (subscriptionId.isEmpty()) return
                    val plan = planDao.findBySubscriptionId(subscriptionId) ?: return
                    val entry = catalog().firstOrNull { it["priceId"] == plan.planPriceId }
                        ?: catalog().firstOrNull { it["kind"] == "plan" } ?: return
                    val productId = entry["productId"]?.toString() ?: return
                    val user = userService.getUser(plan.userId)
                    fulfill(user, "stripe", productId, invoiceId)
                    // SET semantics — the quota stack wipes at each renewal.
                    val quotaItem = inventory.getInventoryItems(0, 100, user.id).objects
                        .firstOrNull { it.item.name == ITEM_QUOTA }
                    if (quotaItem != null) inventory.updateInventoryItem(quotaItem.id, plan.quota)
                    plan.currentPeriodEnd = invoice.get("period_end")?.asLong(0) ?: 0
                    plan.updatedAt = System.currentTimeMillis()
                    planDao.put(plan)
                    log.info("the invoice topped off {}'s quota (set to {})", plan.userId, plan.quota)
                }
                "invoice.payment_failed" -> {
                    val payload = mapper.readTree(event.rawJson())
                    val subscriptionId = payload.get("data")?.get("object")?.get("subscription")?.asText("") ?: ""
                    val plan = planDao.findBySubscriptionId(subscriptionId) ?: return
                    log.warn("the invoice payment failed for {} — the dunning window starts", plan.userId)
                }
            }
        } catch (e: Exception) {
            log.warn("the raw webhook handling failed: {}", e.toString())
        }
    }

    @ElementEventConsumer(dev.getelements.elements.stripe.StripeEvents.SUBSCRIPTION_CANCELLED)
    fun onSubscriptionCancelled(event: dev.getelements.elements.stripe.event.StripeSubscriptionCancelledEvent) {
        val plan = planDao.findBySubscriptionId(event.subscriptionId()) ?: return
        val user = try { userService.getUser(plan.userId) } catch (_: Exception) { return }
        val quotaItem = inventory.getInventoryItems(0, 100, user.id).objects
            .firstOrNull { it.item.name == ITEM_QUOTA }
        if (quotaItem != null && quotaItem.quantity > 0) inventory.updateInventoryItem(quotaItem.id, 0)
        plan.status = SlopPlan.STATUS_INACTIVE
        plan.updatedAt = System.currentTimeMillis()
        planDao.put(plan)
        log.info("the subscription cancelled for {} — the quota stack zeroed, the wallet persists", plan.userId)
    }

    companion object {
        const val ITEM_WALLET = "slop_token"
        const val ITEM_QUOTA = "slop_token_quota"
    }
}
