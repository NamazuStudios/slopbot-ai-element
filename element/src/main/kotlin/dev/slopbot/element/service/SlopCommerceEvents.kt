package dev.slopbot.element.service

import com.fasterxml.jackson.databind.ObjectMapper
import dev.getelements.elements.sdk.Element
import dev.getelements.elements.sdk.ElementSupplier
import dev.getelements.elements.sdk.annotation.ElementEventConsumer
import dev.getelements.elements.sdk.annotation.ElementServiceExport
import dev.getelements.elements.sdk.model.user.User
import dev.getelements.elements.sdk.util.SimpleAttributes
import dev.slopbot.element.AttrUnwrap
import dev.slopbot.element.dao.SlopPlanDao
import dev.slopbot.element.model.SlopPlan
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * The stripe-element's typed-event consumers (the fallback fulfillment +
 * the subscription lifecycle) — a SINGLETON (the consumers register
 * through this exported service record) whose methods bootstrap the target
 * user via the DAO layer (scope-free by design), enter an explicit
 * ElementScope for that user, then construct a fresh [SlopCommerce] INSIDE
 * the scope — its platform-service injections then resolve with the
 * scope's identity (the per-request construction pattern SlopAuth follows,
 * applied to a background context).
 */
@Singleton
@ElementServiceExport(SlopCommerceEvents::class)
class SlopCommerceEvents @Inject constructor(
    private val planDao: SlopPlanDao,
    private val checkoutRegistry: SlopCheckoutRegistry,
    private val userDao: dev.getelements.elements.sdk.dao.UserDao,
    private val injector: com.google.inject.Injector,
) {

    private val log = LoggerFactory.getLogger(SlopCommerceEvents::class.java)
    private val mapper = ObjectMapper()

    private val element: Element by lazy {
        ElementSupplier.getElementLocal(SlopCommerceEvents::class.java).get()
    }

    /** Construct a SlopCommerce INSIDE the user's scope and run the block with it. */
    private fun <T> asUser(user: User, block: (SlopCommerce) -> T): T {
        val commerce = injector.getInstance(SlopCommerce::class.java)
        // SlopCommerce's own asUser carries the synthetic-profile machinery.
        return commerce.asUser(user) { block(commerce) }
    }

    private fun userByIdOrEmpty(id: String): User? = try {
        val u = userDao.getUser(id)
        if (u.level == User.Level.UNPRIVILEGED) null else u
    } catch (_: Exception) { null }

    @ElementEventConsumer(dev.getelements.elements.stripe.StripeEvents.CHECKOUT_SESSION_COMPLETED)
    fun onCheckoutSessionCompleted(event: dev.getelements.elements.stripe.event.StripeCheckoutSessionCompletedEvent) {
        val meta = event.metadata() ?: return
        val userId = meta["userId"] ?: return
        val user = userByIdOrEmpty(userId) ?: run { log.warn("checkout {}: no user {}", event.sessionId(), userId); return }
        checkoutRegistry.confirm(event.sessionId(), event.paymentIntentId(), event.subscriptionId())
        asUser(user) { commerce ->
            when (meta["kind"]) {
                "plan" -> {
                    val plan = planDao.findByUserId(userId) ?: SlopPlan()
                    plan.userId = userId
                    plan.stripeCustomerId = event.customerId() ?: ""
                    plan.subscriptionId = event.subscriptionId() ?: ""
                    val entry = commerce.catalog().firstOrNull { it["productId"] == meta["packId"] }
                    plan.planPriceId = entry?.get("priceId")?.toString() ?: ""
                    plan.quota = (entry?.get("quota") as? Number)?.toInt() ?: plan.quota
                    plan.status = SlopPlan.STATUS_ACTIVE
                    plan.updatedAt = System.currentTimeMillis()
                    planDao.put(plan)
                    log.info("the subscription started for {} ({})", userId, plan.planPriceId)
                }
                else -> event.paymentIntentId()?.let { pi ->
                    val productId = meta["packId"] ?: ""
                    val granted = commerce.fulfill(user, "stripe", productId, pi)
                    log.info("the webhook fulfilled a pack for {} (+{} tokens)", userId, granted)
                }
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
                    val user = userByIdOrEmpty(plan.userId) ?: return
                    asUser(user) { commerce ->
                        val entry = commerce.catalog().firstOrNull { it["priceId"] == plan.planPriceId }
                            ?: commerce.catalog().firstOrNull { it["kind"] == "plan" } ?: return@asUser
                        val productId = entry["productId"]?.toString() ?: return@asUser
                        commerce.fulfill(user, "stripe", productId, invoiceId)
                        // SET semantics — the quota stack wipes at each renewal.
                        val quotaItem = commerce.inventoryItems(user).firstOrNull { it.item.name == SlopCommerce.ITEM_QUOTA }
                        if (quotaItem != null) commerce.setQuota(user, quotaItem.id, plan.quota)
                        plan.currentPeriodEnd = invoice.get("period_end")?.asLong(0) ?: 0
                        plan.updatedAt = System.currentTimeMillis()
                        planDao.put(plan)
                        log.info("the invoice topped off {}'s quota (set to {})", plan.userId, plan.quota)
                    }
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
        val user = userByIdOrEmpty(plan.userId) ?: return
        asUser(user) { commerce ->
            val quotaItem = commerce.inventoryItems(user).firstOrNull { it.item.name == SlopCommerce.ITEM_QUOTA }
            if (quotaItem != null && quotaItem.quantity > 0) commerce.setQuota(user, quotaItem.id, 0)
            plan.status = SlopPlan.STATUS_INACTIVE
            plan.updatedAt = System.currentTimeMillis()
            planDao.put(plan)
            log.info("the subscription cancelled for {} — the quota stack zeroed, the wallet persists", plan.userId)
        }
    }
}
