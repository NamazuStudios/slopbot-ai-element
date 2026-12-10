package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Field
import dev.morphia.annotations.Id
import dev.morphia.annotations.Index
import dev.morphia.annotations.Indexes
import org.bson.types.ObjectId

/**
 * One play event — the append-only credit trail of the qualified-play model
 * (the public-slops design, GREENLIT 2026-12-10). Every STAGE play lands here
 * once it is presented or ends: qualified plays carry [qualified] = true and
 * feed the slop's rating; every other play records the [reason] it never
 * credited (manual / synthetic / streamer / offline / not-presented /
 * deduped). A play cancelled before presentation is never recorded — it never
 * happened on stream.
 */
@Entity("slop_plays")
@Indexes(
    Index(fields = [Field("slopId"), Field("timestamp")]),
    Index(fields = [Field("channel"), Field("slopId"), Field("actorLogin"), Field("timestamp")]),
)
class SlopPlay {
    @Id
    var id: ObjectId = ObjectId()

    /** The slop's record id (hex). */
    var slopId: String = ""

    /** The slop's unique name — denormalized for readable audits. */
    var slopName: String = ""

    /** The channel the play happened on (the streamer's login). */
    var channel: String = ""

    /** The originating chat user, when the play is attributable to one. */
    var actorLogin: String? = null

    /** The trigger type (`chat`, `raid`, `http`, …) or the play's `via` when manual. */
    var triggerType: String = ""

    /** The play's routing (`trigger: chat`, `deck`, `resume`, …). */
    var via: String = ""

    /** Whether the play rode a public-slop trigger assignment (pass 3). */
    var viaBinding: Boolean = false

    var timestamp: Long = 0

    var qualified: Boolean = false

    /** Why the play did not credit — null for qualified plays. */
    var reason: String? = null

    companion object {
        const val REASON_MANUAL = "manual"
        const val REASON_SYNTHETIC = "synthetic"
        const val REASON_STREAMER = "streamer"
        const val REASON_OFFLINE = "offline"
        const val REASON_NOT_PRESENTED = "not-presented"
        const val REASON_DEDUPED = "deduped"
    }
}
