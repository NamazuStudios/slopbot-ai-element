package dev.slopbot.element.model

import dev.morphia.annotations.Entity
import dev.morphia.annotations.Id
import dev.morphia.annotations.Indexed
import dev.morphia.annotations.IndexOptions
import org.bson.types.ObjectId

/**
 * The first-class Slop record — the database authority for a slop (ticket 03's
 * data model, ported to Morphia). One shared `slopbot` database, tenant-scoped
 * by [streamer]. (Morphia 2.4's @Entity has no useDatabase attribute — the
 * element builds its own Datastore on the `slopbot` database; see
 * SlopbotDatabase.)
 */
@Entity("slops")
class Slop {
    @Id
    var id: ObjectId = ObjectId()

    /** Unique system-readable reference, e.g. `savorysailor-tomato-tribunal.js`. */
    @Indexed(options = IndexOptions(unique = true))
    var name: String = ""

    /** The human title (meta.title). */
    var displayName: String = ""

    /** 64-bit ms since epoch. */
    var timestamp: Long = 0

    /** Indexed tags — e.g. `["legacy"]`. */
    var tags: MutableList<String> = mutableListOf()

    /** The chat user who prompted. */
    var creator: Participant? = null

    /** The tenant owner — the streamer whose chat created it. */
    var streamer: Participant? = null

    /** `PENDING|APPROVED|REJECTED` — the SUSPENDED state is retired
     *  (2026-12-11): the per-channel Enabled toggle is the trigger on/off,
     *  and the superuser deletes. */
    var moderation: String = "PENDING"

    /** The designer's NSFW flag — NSFW slops render glassed in the UI. */
    var nsfw: Boolean = false

    /** The soft-delete flag (the designer's 2026-12-07 ruling): a deleted
     *  slop is HIDDEN from users — never erased. The record and its source
     *  are retained; the registry and every user-facing surface skip it. */
    var hidden: Boolean = false

    var triggers: MutableList<Trigger> = mutableListOf()

    var cooldownSeconds: Int = 0

    var slopCommand: Boolean = true

    var playCount: Long = 0

    var lastPlayedAt: Long? = null

    var metadata: Metadata = Metadata()

    /** The source code, in the Large Object store (GridFS). */
    var source: LargeObjectRef? = null

    /** Process remarks: narration, CHAT SUMMARY, build notes. */
    var agentRemarks: MutableList<Remark> = mutableListOf()

    /** Remarks about the contents. */
    var contentRemarks: MutableList<Remark> = mutableListOf()

    /** The build's cost/metrics — ADMIN-ONLY data (the cost, the tokens, the
     * turn duration). The user-facing serializers never map this field; the
     * user sees only [BuildMetrics.totalSeconds] via the registry entry. */
    var buildMetrics: BuildMetrics? = null

    /** The HTTP trigger's secret key (the 'HTTP Trigger Key' design): a
     *  server-minted token (24 random bytes, base64url) that both identifies
     *  and plays this slop via POST /trigger. NEVER exposed on open surfaces
     *  (the snapshot, the SSE registry broadcast, the bundle) — only the
     *  manage-gated trigger routes return it. Null until an http trigger is
     *  saved; retired when the last http trigger goes. */
    var triggerKey: String? = null

    // --- the public-slops design (GREENLIT 2026-12-10, pass 1) -----------------

    /** The visibility enum — the third axis next to moderation and suspension:
     *  `PRIVATE` (default) lives only in the owner's library, `PUBLIC` sits in
     *  the public gallery, `UNLISTED` is reachable only through its share link.
     *  Set by the owner (or a superuser) — never by the agent. */
    // The two-state ruling (2026-12-10): PRIVATE is DROPPED — a slop is
    // UNLISTED (the default; reachable only through its permanent id link)
    // or PUBLIC (in the general list, available for everyone to use). The
    // legacy PRIVATE converts to UNLISTED at the migration.
    var visibility: String = VISIBILITY_UNLISTED

    /** The first time the slop left PRIVATE — drives the "New" sort. */
    var publishedAt: Long? = null

    /** The UNLISTED share link's token (16 URL-safe chars, unique, sparse) —
     *  shown only to the owner; retired when the slop returns to PRIVATE. */
    @Indexed(options = IndexOptions(unique = true, sparse = true))
    var shareToken: String? = null

    /** The lifetime count of QUALIFIED plays (the rating basis) — a play
     *  credited only when an identified non-streamer chat user caused it, on a
     *  live stream, and the overlay actually presented it. The raw [playCount]
     *  stays the unqualified statistic. */
    var qualifiedPlays: Long = 0

    /** Rolling windows, maintained from the daily rollups (`slop_play_days`). */
    var qualifiedPlays7d: Long = 0
    var qualifiedPlays30d: Long = 0

    /** The last credited (qualified) play. */
    var lastQualifiedAt: Long? = null

    /** The number of channels with an active trigger assignment on this slop —
     *  the owner-facing usage readout ("used on N channels"). Maintained by the
     *  binding lifecycle (pass 3). */
    var assignmentCount: Int = 0

    // --- the slop-reactions design (GREENLIT 2026-12-10; simplified to the
    // heart by the revision of the same day) ----------------------------------
    //
    // ONE heart tally per slop — the Like/Laugh/Love vocabulary retired.
    // The `slop_reactions` documents are the record; this is the cache the
    // cards read, maintained by the same write and repaired by the recount.
    // The migration folds the three legacy per-emote counters into this one.

    /** The heart tally (one per user per slop — the unique index enforces it). */
    var reactionCount: Long = 0

    /** The most recent heart or clear. */
    var lastReactedAt: Long? = null

    companion object {
        const val MODERATION_PENDING = "PENDING"
        const val MODERATION_APPROVED = "APPROVED"
        const val MODERATION_REJECTED = "REJECTED"

        const val VISIBILITY_PRIVATE = "PRIVATE"
        const val VISIBILITY_PUBLIC = "PUBLIC"
        const val VISIBILITY_UNLISTED = "UNLISTED"
    }
}
