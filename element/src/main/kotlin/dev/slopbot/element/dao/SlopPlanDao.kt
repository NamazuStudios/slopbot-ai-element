package dev.slopbot.element.dao

import dev.slopbot.element.model.SlopPlan

/** The one-subscription-at-a-time store (Commerce §One subscription at a time). */
interface SlopPlanDao {
    fun findByUserId(userId: String): SlopPlan?
    fun findBySubscriptionId(subscriptionId: String): SlopPlan?
    fun put(plan: SlopPlan): SlopPlan
}
