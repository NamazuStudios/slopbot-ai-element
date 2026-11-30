package dev.slopbot.element.service

import dev.slopbot.element.dao.SlopPlanDao
import dev.slopbot.element.model.SlopPlan
import java.lang.reflect.Proxy

/** The test fixture: an in-memory SlopPlanDao, a fresh registry, and dead platform services (the tests never resolve them). */
object TestCommerce {

    val planDao = object : SlopPlanDao {
        private val plans = java.util.concurrent.ConcurrentHashMap<String, SlopPlan>()
        override fun findByUserId(userId: String) = plans[userId]
        override fun findBySubscriptionId(subscriptionId: String) =
            plans.values.firstOrNull { it.subscriptionId == subscriptionId }
        override fun put(plan: SlopPlan): SlopPlan { plans[plan.userId] = plan; return plan }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> dead(type: Class<T>): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ ->
            throw IllegalStateException("no platform services in tests")
        } as T

    fun commerce() = SlopCommerce(
        planDao,
        SlopCheckoutRegistry(),
        dead(dev.getelements.elements.sdk.service.goods.ItemService::class.java),
        dead(dev.getelements.elements.sdk.service.inventory.SimpleInventoryItemService::class.java),
        dead(dev.getelements.elements.sdk.service.goods.ProductSkuSchemaService::class.java),
        dead(dev.getelements.elements.sdk.service.goods.ProductBundleService::class.java),
        dead(dev.getelements.elements.sdk.service.rewardissuance.RewardIssuanceService::class.java),
        dead(dev.getelements.elements.sdk.service.receipt.ReceiptService::class.java),
        dead(dev.getelements.elements.sdk.service.user.UserService::class.java),
    )

    /** The engine takes a Provider (per-call construction). */
    fun provider(): jakarta.inject.Provider<SlopCommerce> = jakarta.inject.Provider { commerce() }
}
