package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Field
import dev.morphia.annotations.Id
import dev.morphia.annotations.Index
import dev.morphia.annotations.IndexOptions
import dev.morphia.annotations.Indexes
import org.bson.types.ObjectId

/**
 * One user's reaction on one slop — the slop-reactions design (GREENLIT
 * 2026-12-10). The Facebook/Instagram-style "like" with three emotes
 * ([EMOTE_LIKE] / [EMOTE_LAUGH] / [EMOTE_LOVE]): every emote counts toward
 * the same shared tally, and a user holds exactly ONE reaction per slop —
 * enforced by the unique (slopId, userId) index, not by application
 * diligence. Switching the emote is an upsert of this one document;
 * clicking the active emote again clears it (the document goes away).
 *
 * These documents are the RECORD; the per-emote counters on [Slop]
 * (`reactionLike` / `reactionLaugh` / `reactionLove`) are a cache maintained
 * by the same write and repaired by the recount.
 */
@Entity("slop_reactions")
@Indexes(
    Index(fields = [Field("slopId"), Field("userId")], options = IndexOptions(unique = true)),
    Index(fields = [Field("slopId"), Field("emote")]),
    Index(fields = [Field("userId"), Field("updatedAt")]),
)
class SlopReaction {
    @Id
    var id: ObjectId = ObjectId()

    /** The slop's record id (hex). */
    var slopId: String = ""

    /** The slop's unique name — denormalized for readable review (the `slop_plays` pattern). */
    var slopName: String = ""

    /** The reacting Elements user's id — the STABLE identity (renames never break it). */
    var userId: String = ""

    /** Denormalized login — the moderation-review column (the `actorLogin` pattern). */
    var userLogin: String = ""

    /** LIKE | LAUGH | LOVE. */
    var emote: String = EMOTE_LIKE

    /** First cast. */
    var createdAt: Long = 0

    /** Re-stamped on every switch. */
    var updatedAt: Long = 0

    companion object {
        const val EMOTE_LIKE = "LIKE"
        const val EMOTE_LAUGH = "LAUGH"
        const val EMOTE_LOVE = "LOVE"

        /** The wire vocabulary, in display order. */
        val EMOTES = listOf(EMOTE_LIKE, EMOTE_LAUGH, EMOTE_LOVE)

        /** Case-insensitive parse of a route's `emote` body — null = 400. */
        fun parse(raw: String?): String? = when (raw?.trim()?.uppercase()) {
            EMOTE_LIKE -> EMOTE_LIKE
            EMOTE_LAUGH -> EMOTE_LAUGH
            EMOTE_LOVE -> EMOTE_LOVE
            else -> null
        }

        /** The lowercase wire form — the payloads' `mineEmote` (requests are case-insensitive, responses are not). */
        fun wire(emote: String?): String? = emote?.lowercase()
    }
}

/**
 * The acting user at the routes' boundary — the identity a reaction is
 * recorded against (the design's §"Who a user is (identity)").
 */
data class ReactionActor(
    /** The Elements user id — the stable identity the reaction records. */
    val id: String,
    /** The login — the owner-gate comparison (login == the tenant streamer). */
    val login: String? = null,
    /** SUPERUSER opens every gate (the comprehensive ruling). */
    val superuser: Boolean = false,
)

/**
 * The per-slop reaction tally. The `total` is DERIVED (like + laugh + love)
 * — never stored on the record, one less cache to drift.
 */
data class ReactionTally(
    val like: Long = 0,
    val laugh: Long = 0,
    val love: Long = 0,
) {
    val total: Long get() = like + laugh + love

    /** The leading emote for the card's pill (ties resolve Like → Laugh → Love). */
    fun leading(): String = when {
        like >= laugh && like >= love -> SlopReaction.EMOTE_LIKE
        laugh >= love -> SlopReaction.EMOTE_LAUGH
        else -> SlopReaction.EMOTE_LOVE
    }

    fun countOf(emote: String): Long = when (emote) {
        SlopReaction.EMOTE_LIKE -> like
        SlopReaction.EMOTE_LAUGH -> laugh
        else -> love
    }
}

/**
 * One counter transition, derived from the cast's returned previous emote:
 * new cast +1; switch -1 old / +1 new; clear -1. Never read-modify-save —
 * the transition applies as ONE database-side atomic `$inc`.
 */
data class ReactionDelta(val like: Long = 0, val laugh: Long = 0, val love: Long = 0) {
    val none: Boolean get() = like == 0L && laugh == 0L && love == 0L

    companion object {
        /** New cast → +1 the emote. */
        fun of(emote: String) = when (emote) {
            SlopReaction.EMOTE_LIKE -> ReactionDelta(like = 1)
            SlopReaction.EMOTE_LAUGH -> ReactionDelta(laugh = 1)
            else -> ReactionDelta(love = 1)
        }

        /** Switch → -1 the old, +1 the new. */
        fun switch(from: String, to: String): ReactionDelta {
            val out = of(to)
            val undo = of(from)
            return ReactionDelta(like = out.like - undo.like, laugh = out.laugh - undo.laugh, love = out.love - undo.love)
        }

        /** Clear → -1 the removed emote. */
        fun ofRemoval(emote: String) = when (emote) {
            SlopReaction.EMOTE_LIKE -> ReactionDelta(like = -1)
            SlopReaction.EMOTE_LAUGH -> ReactionDelta(laugh = -1)
            else -> ReactionDelta(love = -1)
        }
    }
}
