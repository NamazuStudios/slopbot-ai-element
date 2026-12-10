package dev.slopbot.element.service

import dev.slopbot.element.dao.InMemorySlopConfigDao
import dev.slopbot.element.dao.SlopConfigDao
import dev.slopbot.element.dao.SlopPlanDao
import dev.slopbot.element.model.SlopPlan
import java.lang.reflect.Proxy

/** The test fixture: in-memory DAOs and dead platform services (the tests never resolve them). */
object TestCommerce {

    val planDao = object : SlopPlanDao {
        private val plans = java.util.concurrent.ConcurrentHashMap<String, SlopPlan>()
        override fun findByUserId(userId: String) = plans[userId]
        override fun findBySubscriptionId(subscriptionId: String) =
            plans.values.firstOrNull { it.subscriptionId == subscriptionId }
        override fun put(plan: SlopPlan): SlopPlan { plans[plan.userId] = plan; return plan }
    }

    /** The config surface's persistence: a FRESH in-memory dao per call (no cross-test leakage). */
    fun configProvider(): jakarta.inject.Provider<SlopConfigDao> = jakarta.inject.Provider { InMemorySlopConfigDao() }

    fun config() = dev.slopbot.element.engine.SlopConfig(configProvider())

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> dead(type: Class<T>): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ ->
            throw IllegalStateException("no platform services in tests")
        } as T

    fun commerce() = SlopCommerce(
        planDao,
        SlopCheckoutRegistry(),
        dev.slopbot.element.engine.SlopConfig(configProvider()),
        deadProvider(dev.getelements.elements.sdk.service.goods.ItemService::class.java),
        deadProvider(dev.getelements.elements.sdk.service.inventory.SimpleInventoryItemService::class.java),
        deadProvider(dev.getelements.elements.sdk.service.goods.ProductSkuSchemaService::class.java),
        deadProvider(dev.getelements.elements.sdk.service.goods.ProductBundleService::class.java),
        deadProvider(dev.getelements.elements.sdk.service.rewardissuance.RewardIssuanceService::class.java),
        deadProvider(dev.getelements.elements.sdk.service.receipt.ReceiptService::class.java),
        deadProvider(dev.getelements.elements.sdk.service.user.UserService::class.java),
        deadProvider(dev.getelements.elements.sdk.dao.UserDao::class.java),
    )

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> deadProvider(type: Class<T>): jakarta.inject.Provider<T> =
        jakarta.inject.Provider { dead(type) }

    /** The engine takes a Provider (per-call construction). */
    fun provider(): jakarta.inject.Provider<SlopCommerce> = jakarta.inject.Provider { commerce() }

    val templateDao = object : dev.slopbot.element.dao.SlopTemplateDao {
        private val templates = java.util.concurrent.ConcurrentHashMap<String, dev.slopbot.element.model.SlopTemplate>()
        private fun key(s: String, n: String) = "$s/$n"
        override fun findByStreamer(streamer: String): List<dev.slopbot.element.model.SlopTemplate> =
            templates.entries.filter { it.key.startsWith("$streamer/") }.map { it.value }.sortedByDescending { it.updatedAt }
        override fun find(streamer: String, name: String) = templates[key(streamer, name)]
        override fun put(template: dev.slopbot.element.model.SlopTemplate): dev.slopbot.element.model.SlopTemplate { templates[key(template.streamer, template.name)] = template; return template }
        override fun delete(streamer: String, name: String) { templates.remove(key(streamer, name)) }
    }

    /** The scope helper: a dead injector — the engine's credit-back try/catch swallows the failure in tests. */
    fun scopes() = SlopCommerceScopes(provider())

    /** The scope-free user bootstrap — dead in tests (the credit-back path isn't exercised). */
    val userDao: dev.getelements.elements.sdk.dao.UserDao =
        dead(dev.getelements.elements.sdk.dao.UserDao::class.java)
}
