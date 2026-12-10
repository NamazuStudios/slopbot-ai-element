package dev.slopbot.element.engine

import dev.slopbot.element.dao.SlopReactionDao
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopReaction

/**
 * The in-memory reaction DAO — the engine tests' store double. Mirrors the
 * hearts semantics of the standard DAO (the set returns false when the heart
 * already stood; the clear returns true only when one was removed).
 */
class InMemorySlopReactionDao : SlopReactionDao {

    private val docs = java.util.concurrent.ConcurrentHashMap<String, SlopReaction>()

    private fun key(slopId: String, userId: String) = "$slopId|$userId"

    override fun find(slopId: String, userId: String): SlopReaction? = docs[key(slopId, userId)]

    override fun heart(slopId: String, slopName: String, userId: String, userLogin: String): Boolean {
        val now = System.currentTimeMillis()
        val k = key(slopId, userId)
        val previous = docs[k]
        docs[k] = SlopReaction().apply {
            this.slopId = slopId
            this.slopName = slopName
            this.userId = userId
            this.userLogin = userLogin
            createdAt = previous?.createdAt ?: now
            updatedAt = now
        }
        return previous == null
    }

    override fun clear(slopId: String, userId: String): Boolean = docs.remove(key(slopId, userId)) != null

    override fun mineFor(slopIds: Collection<String>, userId: String): Set<String> =
        docs.values.filter { it.userId == userId && it.slopId in slopIds }.map { it.slopId }.toSet()

    override fun tally(slopId: String): Long = docs.values.count { it.slopId == slopId }.toLong()

    override fun repairAll(slops: List<Slop>): Int {
        var repaired = 0
        for (slop in slops) {
            val trueCount = tally(slop.id.toHexString())
            if (slop.reactionCount != trueCount) { slop.reactionCount = trueCount; repaired += 1 }
        }
        return repaired
    }
}
