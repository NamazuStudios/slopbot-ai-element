package dev.slopbot.element.engine

import dev.slopbot.element.model.SlopPlay

/**
 * The qualified-play decision — the public-slops design's credit model
 * (GREENLIT 2026-12-10), in one pure function. A play is **qualified** — the
 * only kind that feeds a slop's rating — when ALL of these hold:
 *
 * 1. **Not the streamer of the playing channel.** The originating actor is an
 *    identified chat user whose login is not that channel's streamer (mods
 *    count — they are chat users; the streamer never counts, whatever the path).
 * 2. **Caused by that chat user through the trigger pipeline** (a chat /
 *    firstchat pattern, a follow / sub / raid / cheer / redemption event, or a
 *    viewer-typed `!slop`). Event-trigger plays count.
 * 3. **On stream** — the channel was live and the overlay actually presented
 *    the play. A queued play cancelled before presentation never counts.
 * 4. **Within the per-user window** — one credit per (channel, slop, user)
 *    per rolling window; re-triggers still play but do not re-credit.
 *
 * Never qualified: manual/deck/preview/tooling plays, synthetic dispatches and
 * trigger tests, the HTTP trigger key, streamer-attributed events. A cameo
 * inherits its parent play's qualification (the engine carries the parent's
 * credit event onto the chained play).
 */
object QualifiedPlays {

    /** The per-user dedupe window — the designer's ruling (2026-12-10): 10 minutes. */
    const val DEFAULT_WINDOW_MS: Long = 10 * 60 * 1000L

    /** The decision: whether the play credits, and — when it does not — why. */
    data class Decision(val qualified: Boolean, val reason: String?)

    /**
     * Evaluates one presented play. The rules run in a fixed order so every
     * unqualified play records exactly one reason.
     *
     * @param actorLogin the originating chat user's login, or null when the
     *   play is not attributable to one (a deck click, a hotkey, a resume).
     * @param broadcaster true when the event carries the broadcaster flag.
     * @param synthetic true for trigger tests and the HTTP trigger key.
     * @param live whether the channel was live at presentation.
     * @param deduped true when the actor already credited this slop on this
     *   channel inside the window.
     */
    fun evaluate(
        actorLogin: String?,
        channelStreamerLogin: String?,
        broadcaster: Boolean,
        synthetic: Boolean,
        live: Boolean,
        deduped: Boolean,
    ): Decision {
        // 1. Attributable to a chat user at all — manual/tooling/hotkey plays
        //    carry no actor and never credit.
        val actor = actorLogin?.trim().orEmpty()
        if (actor.isEmpty()) return Decision(false, SlopPlay.REASON_MANUAL)
        // 2. Synthetic dispatches (trigger tests, the HTTP key) never credit.
        if (synthetic) return Decision(false, SlopPlay.REASON_SYNTHETIC)
        // 3. The playing channel's streamer never counts, whatever the path.
        val streamer = channelStreamerLogin?.trim().orEmpty()
        if (broadcaster || (streamer.isNotEmpty() && actor.equals(streamer, ignoreCase = true))) {
            return Decision(false, SlopPlay.REASON_STREAMER)
        }
        // 4. On stream: an offline play never credits.
        if (!live) return Decision(false, SlopPlay.REASON_OFFLINE)
        // 5. Inside the per-user window the play is a repeat — no re-credit.
        if (deduped) return Decision(false, SlopPlay.REASON_DEDUPED)
        return Decision(true, null)
    }

    /** The day key of a timestamp — UTC, `yyyy-MM-dd` (the rollups' grain). */
    fun dayOf(atMs: Long): String =
        java.time.Instant.ofEpochMilli(atMs).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString()
}
