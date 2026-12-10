package dev.slopbot.element.engine

/**
 * The reaction write cap (the slop-reactions design, revised 2026-12-10):
 * 100 reaction writes (casts, switches, clears) per user per minute — the
 * designer's revision from the original 10, on the reasoning that the login
 * is Twitch-only (Twitch's own account security fronts the surface) and a
 * human mashing the switch button stays well under it, while anything
 * scripted is still far slower than the cap allows. A best-effort, in-memory
 * sliding window (the [FloodCap]'s shape, per user). A breached cap answers
 * `slow down` (429 at the route).
 */
class ReactionRateCap(
    private val perMinute: Int = 100,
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
