package dev.slopbot.element.dao

import com.google.inject.Inject
import dev.slopbot.element.model.SlopPlan
import dev.slopbot.element.spi.SlopbotDatabase
import dev.morphia.query.filters.Filters
import jakarta.inject.Singleton

@Singleton
class StandardSlopPlanDao @Inject constructor(
    private val database: SlopbotDatabase,
) : SlopPlanDao {

    private val datastore get() = database.datastore

    override fun findByUserId(userId: String): SlopPlan? =
        datastore.find(SlopPlan::class.java).filter(Filters.eq("userId", userId)).first()

    override fun findBySubscriptionId(subscriptionId: String): SlopPlan? =
        datastore.find(SlopPlan::class.java).filter(Filters.eq("subscriptionId", subscriptionId)).first()

    override fun put(plan: SlopPlan): SlopPlan {
        datastore.save(plan)
        return plan
    }
}
