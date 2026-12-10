package dev.slopbot.element.dao

/**
 * The hearts surface's persistence (the slop-reactions design, simplified
 * 2026-12-10: ONE heart per user per slop — the emote vocabulary retired).
 * The unique (slopId, userId) index enforces the one-heart rule; the count
 * on the [dev.slopbot.element.model.Slop] record (`reactionCount`) is the
 * cache written by the same transition.
 */
interface SlopReactionDao {

    /** The user's heart on the slop, or null when they never hearted. */
    fun find(slopId: String, userId: String): dev.slopbot.element.model.SlopReaction?

    /**
     * Set the heart — the atomic upsert. Returns FALSE when the heart was
     * already set (the idempotent no-op: no counter change), TRUE when this
     * call created it (+1). The unique index makes a second heart an update
     * of the same document, never a duplicate.
     */
    fun heart(slopId: String, slopName: String, userId: String, userLogin: String): Boolean

    /**
     * Clear the user's heart. Returns TRUE when a heart was removed (−1),
     * FALSE when there was nothing to clear (the idempotent no-op).
     */
    fun clear(slopId: String, userId: String): Boolean

    /** The slop ids the user has hearted — the `mine` set for a page of cards. */
    fun mineFor(slopIds: Collection<String>, userId: String): Set<String>

    /**
     * The AUTHORITATIVE heart count, tallied from the reaction documents —
     * the recount's source of truth (the record repairs the cache, never the
     * other way around). The migration folds the three legacy per-emote
     * counters into this count implicitly: the documents are unchanged, only
     * their meaning (a heart) is.
     */
    fun tally(slopId: String): Long

    /**
     * The boot-time repair sweep: recounts every slop's heart cache from the
     * reaction documents, writing only where the cache disagrees. Doubles as
     * the one-time migration (the legacy per-emote counters fold into the
     * single `reactionCount`).
     */
    fun repairAll(slops: List<dev.slopbot.element.model.Slop>): Int
}
