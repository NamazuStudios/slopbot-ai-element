package dev.slopbot.element.engine

import dev.slopbot.element.dao.SlopReactionDao
import dev.slopbot.element.model.ReactionTally
import dev.slopbot.element.model.SlopReaction

/**
 * The in-memory reaction DAO — the engine tests' store double. Mirrors the
 * findAndModify semantics of the standard DAO (the cast returns the PREVIOUS
 * emote; the clear returns the removed one) without MongoDB.
 */
class InMemorySlopReactionDao : SlopReactionDao {

    private val docs = java.util.concurrent.ConcurrentHashMap<String, SlopReaction>()

    private fun key(slopId: String, userId: String) = "$slopId|$userId"

    override fun find(slopId: String, userId: String): SlopReaction? = docs[key(slopId, userId)]

    override fun cast(slopId: String, slopName: String, userId: String, userLogin: String, emote: String): String? {
        val now = System.currentTimeMillis()
        val previous = docs[key(slopId, userId)]
        docs[key(slopId, userId)] = SlopReaction().apply {
            this.slopId = slopId
            this.slopName = slopName
            this.userId = userId
            this.userLogin = userLogin
            this.emote = emote
            createdAt = previous?.createdAt ?: now
            updatedAt = now
        }
        return previous?.emote
    }

    override fun clear(slopId: String, userId: String): String? = docs.remove(key(slopId, userId))?.emote

    override fun mineFor(slopIds: Collection<String>, userId: String): Map<String, String> =
        docs.values.filter { it.userId == userId && it.slopId in slopIds }.associate { it.slopId to it.emote }

    override fun tally(slopId: String): ReactionTally {
        var like = 0L
        var laugh = 0L
        var love = 0L
        for (r in docs.values.filter { it.slopId == slopId }) {
            when (r.emote) {
                SlopReaction.EMOTE_LIKE -> like += 1
                SlopReaction.EMOTE_LAUGH -> laugh += 1
                else -> love += 1
            }
        }
        return ReactionTally(like = like, laugh = laugh, love = love)
    }
}
