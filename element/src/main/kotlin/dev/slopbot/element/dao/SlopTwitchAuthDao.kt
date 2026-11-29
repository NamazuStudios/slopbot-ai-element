package dev.slopbot.element.dao

import dev.slopbot.element.model.TwitchAuth

/** The Twitch bot-authorization store: the ONE bot (a second Twitch user,
 *  connected by an operator from the admin panel) whose credentials the
 *  worker pods use to post chat and listen to EventSub in the streamer's
 *  channel. The bot is its own account — the consenting identity is NOT the
 *  operator's session user and NOT the streamer. */
interface SlopTwitchAuthDao {
    fun findByStreamer(streamer: String): TwitchAuth?

    /** The global bot record (streamer == "" is the global-bot sentinel). */
    fun findBot(): TwitchAuth?

    fun put(auth: TwitchAuth): TwitchAuth

    fun delete(streamer: String)
}
