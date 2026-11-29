package dev.slopbot.element.service

import dev.slopbot.element.dao.SlopPlanDao
import dev.slopbot.element.model.SlopPlan

/** The test's in-memory SlopPlanDao + a commerce instance whose platform services never resolve (the burn no-ops on a missing tenant user). */
object TestCommerce {
    val planDao = object : SlopPlanDao {
        private val plans = java.util.concurrent.ConcurrentHashMap<String, SlopPlan>()
        override fun findByUserId(userId: String) = plans[userId]
        override fun findBySubscriptionId(subscriptionId: String) =
            plans.values.firstOrNull { it.subscriptionId == subscriptionId }
        override fun put(plan: SlopPlan): SlopPlan { plans[plan.userId] = plan; return plan }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> dead(): jakarta.inject.Provider<T> =
        jakarta.inject.Provider { throw IllegalStateException("no platform services in tests") }

    fun commerce() = dev.slopbot.element.service.SlopCommerce(
        planDao,
        dead(), dead(), dead(), dead(), dead(), dead(), dead(), dead(),
    )
}
