package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Field
import dev.morphia.annotations.Id
import dev.morphia.annotations.Index
import dev.morphia.annotations.IndexOptions
import dev.morphia.annotations.Indexes
import org.bson.types.ObjectId

/**
 * One user's heart on one slop — the simplified reaction (the designer's
 * 2026-12-10 ruling: "simplify likes to just a heart that you toggle per
 * user; the three types of likes are too complicated"). One heart per
 * (user, slop), enforced by the unique index — the Like/Laugh/Love
 * vocabulary and the emote column are RETIRED.
 *
 * These documents are the RECORD; the heart count on [Slop]
 * (`reactionCount`) is the cache the cards read, maintained by the same
 * write and repaired by the recount.
 */
@Entity("slop_reactions")
@Indexes(
    Index(fields = [Field("slopId"), Field("userId")], options = IndexOptions(unique = true)),
    Index(fields = [Field("userId"), Field("updatedAt")]),
)
class SlopReaction {
    @Id
    var id: ObjectId = ObjectId()

    /** The slop's record id (hex). */
    var slopId: String = ""

    /** The slop's unique name — denormalized for readable review. */
    var slopName: String = ""

    /** The hearting Elements user's id — the STABLE identity. */
    var userId: String = ""

    /** Denormalized login — the moderation-review column. */
    var userLogin: String = ""

    var createdAt: Long = 0

    var updatedAt: Long = 0

    companion object {
        // The retired emote vocabulary (2026-12-10): kept only as the legacy
        // Mongo keys on pre-revision documents — Morphia ignores them, the
        // migration folds their counters into the single heart tally.
        const val LEGACY_EMOTE_LIKE = "LIKE"
        const val LEGACY_EMOTE_LAUGH = "LAUGH"
        const val LEGACY_EMOTE_LOVE = "LOVE"
    }
}

/** The acting user at the routes' boundary — the identity a heart records. */
data class ReactionActor(
    val id: String,
    val login: String? = null,
    val superuser: Boolean = false,
)
