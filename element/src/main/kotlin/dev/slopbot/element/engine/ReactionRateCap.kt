package dev.slopbot.element.engine

/**
 * The reaction write cap (the slop-reactions design, GREENLIT 2026-12-10):
 * 10 reaction writes (casts, switches, clears) per user per minute — a
 * best-effort, in-memory sliding window (the [FloodCap]'s shape, per user).
 * A breached cap answers `slow down` (429 at the route): spamming the switch
 * button must stay cheap to absorb, never a denial-of-tally.
 */
class ReactionRateCap(
    private val perMinute: Int = 10,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val writes = java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<Long>>()

    /** Takes one write slot for [userId] — false when the cap is breached. */
    fun take(userId: String): Boolean {
        val log = writes.computeIfAbsent(userId) { java.util.ArrayDeque() }
        synchronized(log) {
            val nowMs = now()
            while (log.isNotEmpty() && nowMs - log.first() > 60_000) log.pollFirst()
            if (log.size >= perMinute) return false
            log.addLast(nowMs)
        }
        return true
    }
}
