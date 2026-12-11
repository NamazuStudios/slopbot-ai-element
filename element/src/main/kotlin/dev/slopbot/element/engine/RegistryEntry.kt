package dev.slopbot.element.engine

import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.Trigger

/**
 * The registry entry — the engine's live view of one slop. The DB is
 * authoritative for the streamer-saved state (title/author, triggers,
 * cooldown, !name command, moderation) — the reference's
 * `store.entryFields` merged over the meta-derived fields.
 */
data class RegistryEntry(
    var id: String = "",
    var name: String = "",
    var title: String = "",
    var author: String = "anonymous",
    var short: String = "",
    var summary: String? = null,
    var controls: String? = null,
    var moderationLevel: String? = null,
    var nsfw: Boolean = false,
    var triggers: List<Trigger> = emptyList(),
    var cooldownSeconds: Int = 60,
    var cooldownUntil: Long = 0,
    var slopCommand: Boolean = true,
    var pending: Boolean = false,
    /** The moderation state riding the entry (the 2026-12-07 ruling):
     *  REJECTED slops stay in the registry — glassed, re-approvable. The
     *  SUSPENDED state is retired (2026-12-11): the per-channel Enabled
     *  toggle is the trigger on/off, and the superuser deletes. */
    var moderation: String = "APPROVED",
    var creator: Participant? = null,
    var streamer: Participant? = null,
    var createdAt: Long? = null,
    var playCount: Long = 0,
    /** The user-facing metrics slice (the designer's ruling): ONLY the total
     * generation time, in seconds. The cost/tokens are admin-only and never
     * ride this entry. */
    var buildSeconds: Int? = null,

    // --- the public-slops design (GREENLIT 2026-12-10, pass 1) -----------------
    /** `PRIVATE` | `PUBLIC` | `UNLISTED`. */
    var visibility: String = "PRIVATE",
    var publishedAt: Long? = null,
    /** The lifetime qualified-play count — the rating basis. */
    var qualifiedPlays: Long = 0,
    var qualifiedPlays7d: Long = 0,
    var qualifiedPlays30d: Long = 0,
    var lastQualifiedAt: Long? = null,
    /** Channels with an active trigger assignment (owner-facing usage). */
    var assignmentCount: Int = 0,
    /** Whether THIS channel holds a trigger assignment on the slop (pass 3). */
    var bound: Boolean = false,

    // --- the slop-reactions design (GREENLIT 2026-12-10, pass 2) ----------------
    /** The reaction tally cache, mirrored onto the entry so the snapshot never
     *  serves a stale count after a cast (the same in-place pattern the
     *  qualified-play credit uses). The shared total is derived, never stored. */
    var reactionCount: Long = 0,
    /** Per-REQUESTER, never cached: set only on the copies a snapshot with a
     *  signed-in viewer serves (the engine copies the entry; the shared
     *  registry object is never mutated). False everywhere else. */
    var mine: Boolean = false,
) {
    /** The rating IS the qualified-play count (the design: derived, not cast). */
    val rating: Long get() = qualifiedPlays
}
