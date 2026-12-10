package dev.slopbot.element.dao

import dev.slopbot.element.model.ReactionTally
import dev.slopbot.element.model.SlopReaction

/**
 * The reactions surface's persistence (the slop-reactions design, GREENLIT
 * 2026-12-10). One document per (user, slop) — the unique (slopId, userId)
 * index enforces the one-reaction rule; the per-emote counters live on the
 * [dev.slopbot.element.model.Slop] record as a cache written by the same
 * transition (see [SlopDao.applyReactionDelta]).
 */
interface SlopReactionDao {

    /** The user's current reaction on the slop, or null when they never cast. */
    fun find(slopId: String, userId: String): SlopReaction?

    /**
     * Cast or switch — the atomic upsert. Stores the new emote and returns
     * the PREVIOUS one:
     * - `null` — this was the user's first reaction on the slop (+1 the new emote);
     * - equal to the new emote — an idempotent re-cast (no counter change);
     * - some other emote — a switch (-1 the old, +1 the new).
     *
     * The previous state comes back from the SAME server round trip
     * (`findAndModify` returning the document BEFORE the update, upsert on)
     * — the document lock serializes concurrent casts, so the caller's
     * derived counter delta can never double-count a race.
     */
    fun cast(slopId: String, slopName: String, userId: String, userLogin: String, emote: String): String?

    /**
     * Clear the user's reaction. Returns the removed emote, or null when
     * there was nothing to clear (the idempotent no-op — no counter change).
     */
    fun clear(slopId: String, userId: String): String?

    /** The user's emote per slop id — the `mineEmote` for a page of cards, one query. */
    fun mineFor(slopIds: Collection<String>, userId: String): Map<String, String>

    /**
     * The AUTHORITATIVE tally, counted from the reaction documents — the
     * recount's source of truth (the record repairs the cache, never the
     * other way around).
     */
    fun tally(slopId: String): ReactionTally
}
