package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Id
import dev.morphia.annotations.Indexed
import dev.morphia.annotations.IndexOptions
import org.bson.types.ObjectId

/**
 * The one-subscription-at-a-time arbiter (Commerce §One subscription at a
 * time): the unique userId index structurally enforces a single active
 * Stripe plan. PAYG (no record) is the default state. Bits never touch
 * this entity — Plan C is orthogonal.
 */
@Entity("slop_plan")
class SlopPlan {
    @Id
    var id: ObjectId = ObjectId()

    /** The Elements user (the streamer) — unique. */
    @Indexed(options = IndexOptions(unique = true))
    var userId: String = ""

    var stripeCustomerId: String = ""
    var subscriptionId: String = ""

    /** The Stripe price id — which plan is in effect. */
    var planPriceId: String = ""

    /** The plan's monthly grant (the QUANTITY_SET target each cycle). */
    var quota: Int = 0

    /** The current billing period's end (the renewal/top-off instant). */
    var currentPeriodEnd: Long = 0

    /** ACTIVE | INACTIVE — cancelled/failed plans keep the record for history. */
    var status: String = STATUS_ACTIVE

    var updatedAt: Long = 0

    companion object {
        const val STATUS_ACTIVE = "ACTIVE"
        const val STATUS_INACTIVE = "INACTIVE"
    }
}
