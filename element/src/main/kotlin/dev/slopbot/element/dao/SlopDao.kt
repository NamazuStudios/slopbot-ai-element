package dev.slopbot.element.dao

import dev.slopbot.element.model.BuildMetrics
import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.Remark
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.Trigger

/**
 * The write-through patch shape of the reference `updateSlop` (`lib/store.js`):
 * never touches the source ref. `pending` maps onto `moderation`.
 */
data class SlopPatch(
    val triggers: List<Trigger>? = null,
    val cooldownSeconds: Int? = null,
    val slopCommand: Boolean? = null,
    val suspended: Boolean? = null,
    val nsfw: Boolean? = null,
    val pending: Boolean? = null,
    val title: String? = null,
    val moderation: String? = null,
    val tags: List<String>? = null,
    val agentRemarks: List<Remark>? = null,
    val contentRemarks: List<Remark>? = null,
    /** Attribution repair (admin reassign): the tenant owner (streamer). */
    val owner: Participant? = null,
    /** Attribution repair (admin reassign): the chat user who prompted. */
    val creator: Participant? = null,
    /** The build's cost/metrics (admin-only — the driver's builds.metrics report). */
    val metrics: BuildMetrics? = null,
    /** The soft-delete flag (the 2026-12-07 ruling): hidden, retained. */
    val hidden: Boolean? = null,
    /** The public-slops design (pass 1): the visibility state, the publish
     *  timestamp, and the UNLISTED share token. Owner/superuser writes only. */
    val visibility: String? = null,
    val publishedAt: Long? = null,
    val shareToken: String? = null,
    /** The owner-facing usage count — maintained by the binding lifecycle. */
    val assignmentCount: Int? = null,
)

/**
 * The Slop DAO — tenant-scoped queries (`streamer.login`) and the write-through
 * semantics ported from `lib/store.js`: register, triggers save, suspend,
 * cooldown changes, verdicts, `$inc` play statistics; the source is written to
 * the [SourceStore] on every registration.
 */
interface SlopDao {

    /** Every slop, newest first. */
    fun list(): List<Slop>

    /** Every slop owned by a streamer (tenant scope: `streamer.login`). */
    fun findByStreamer(streamerLogin: String): List<Slop>

    /** One slop by its unique name. */
    fun findByName(name: String): Slop?

    /**
     * One slop by its record id (hex) — the share permalink's resolve path
     * (the designer's ruling, 2026-12-10: the id IS the share link). Null for
     * anything that is not a valid id.
     */
    fun findById(id: String): Slop?

    /** All known names — the naming collision check. */
    fun names(): Set<String>

    /**
     * The write-through upsert (`store.putSlop`): new builds and modified
     * builds both land here. The creator is the chat user who prompted; the
     * streamer is the tenant owner. The source bytes go to the [SourceStore]
     * and the ref lands on the record.
     */
    fun put(
        slop: Slop,
        source: String,
        tags: List<String> = emptyList(),
        streamerLogin: String? = null,
    ): Slop

    /** The partial write-through (`store.updateSlop`). */
    fun update(name: String, patch: SlopPatch): Slop?

    /** Sets or retires the HTTP trigger's secret key (null retires). The key
     *  lives on the record but never rides a patch — dedicated writes only. */
    fun setTriggerKey(name: String, key: String?): Boolean

    /** `$inc` play statistics (`store.bumpPlay`). */
    fun bumpPlay(name: String): Boolean

    // --- the reaction counters (the slop-reactions design, pass 1) ----------------

    /**
     * Applies ONE heart transition (`+1` on set, `-1` on clear) as a
     * DATABASE-SIDE atomic `$inc` on the slop record's `reactionCount` —
     * never read-modify-save (a public slop takes heart writes from visitors
     * on other streamers' pods). The reaction documents are the record; the
     * count is the cache, and `atMs` stamps `lastReactedAt` in the same
     * write. **The never-below-zero invariant (the designer's ruling,
     * 2026-12-10): the decrement clamps at zero** — a raced or replayed
     * clear can never leave a negative tally.
     *
     * @return false when the slop no longer exists (nothing was applied —
     * the recount is the repair path; the heart itself still stands).
     */
    fun applyHeartDelta(name: String, delta: Long, atMs: Long): Boolean

    /**
     * The recount repair: sets the heart count from the tally counted off
     * the reaction documents — one write, the record repairing the cache
     * (never the other way around). `atMs` re-stamps `lastReactedAt` when
     * non-null.
     */
    fun setHeartCount(name: String, count: Long, atMs: Long?): Boolean

    // --- the qualified-play credit trail (the public-slops design, pass 1) ------

    /** Appends a play event — every presented/ended stage play lands here,
     *  qualified or not (the unqualified ones carry their reason). */
    fun recordPlay(play: dev.slopbot.element.model.SlopPlay)

    /** True when [actorLogin] already has a QUALIFIED play of this slop on
     *  [channel] at or after [sinceMs] — the per-user dedupe window. */
    fun hasQualifiedPlay(name: String, channel: String, actorLogin: String, sinceMs: Long): Boolean

    /**
     * Credits a qualified play: bumps the slop's lifetime counter and
     * `lastQualifiedAt`, upserts the day's rollup, and recomputes the rolling
     * 7-day / 30-day windows from the rollups.
     */
    fun creditQualifiedPlay(name: String, day: String, atMs: Long)

    /** The sum of a slop's daily rollups on or after [sinceDay] (`yyyy-MM-dd`). */
    fun qualifiedPlaysSince(name: String, sinceDay: String): Long

    // --- publishing & the public gallery (the public-slops design, pass 2) --------

    /** Sets or retires the UNLISTED share token (null retires). */
    fun setShareToken(name: String, token: String?): Boolean

    /** The slop behind a share token, if any. */
    fun findByShareToken(token: String): Slop?

    /** Every PUBLIC, approved, unsuspended, non-hidden slop — the gallery's candidate set. */
    fun listPublic(): List<Slop>

    /** Removes every trigger assignment/bookmark on a slop — the owner's
     *  unpublish (the designer's ruling: clearing them; a platform verdict
     *  leaves bindings in place, inert). Returns the number removed. */
    fun deleteBindingsForSlop(slopId: String): Int

    /** A channel's trigger assignments and bookmarks (pass 3). */
    fun listBindings(channel: String): List<dev.slopbot.element.model.SlopBinding>

    /** The one binding of (channel, slop) — there is never a second. */
    fun findBinding(channel: String, slopName: String): dev.slopbot.element.model.SlopBinding?

    fun putBinding(binding: dev.slopbot.element.model.SlopBinding): dev.slopbot.element.model.SlopBinding

    fun deleteBinding(channel: String, slopName: String): Boolean

    /** Bindings on a slop that can actually fire (enabled, with triggers). */
    fun activeAssignments(slopId: String): List<dev.slopbot.element.model.SlopBinding>

    /**
     * Deletes the record, its source bytes, and its own (non-shared) assets.
     */
    fun delete(name: String): Boolean

    /** Reads the slop's source through its ref (the DB ↔ playback round-trip). */
    fun readSource(name: String): String?
}
