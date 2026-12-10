package dev.slopbot.element.dao

import com.mongodb.client.model.ReturnDocument
import dev.morphia.query.filters.Filters
import dev.slopbot.element.model.ReactionTally
import dev.slopbot.element.model.SlopReaction
import dev.slopbot.element.spi.SlopbotDatabase
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * The standard [SlopReactionDao] — Morphia against the element's `slopbot`
 * database. The cast is a single `findAndModify` upsert that returns the
 * document BEFORE the update (null on insert), so the previous-emote state
 * the counter delta needs comes back from the same server round trip — the
 * document lock serializes concurrent casts and the caller's derived delta
 * can never double-count a race.
 */
@Singleton
class StandardSlopReactionDao @Inject constructor(
    private val database: SlopbotDatabase,
) : SlopReactionDao {

    private val datastore get() = database.datastore

    init {
        // The unique (slopId, userId) index — the one-reaction rule, built at
        // first use (the mapped entity must also be pre-mapped in
        // SlopbotDatabaseProvider for this to resolve on the element's loader).
        datastore.ensureIndexes()
    }

    override fun find(slopId: String, userId: String): SlopReaction? =
        datastore.find(SlopReaction::class.java)
            .filter(Filters.eq("slopId", slopId), Filters.eq("userId", userId))
            .first()

    override fun cast(
        slopId: String,
        slopName: String,
        userId: String,
        userLogin: String,
        emote: String,
    ): String? {
        val now = System.currentTimeMillis()
        val query = datastore.find(SlopReaction::class.java)
            .filter(Filters.eq("slopId", slopId), Filters.eq("userId", userId))
        val ops = datastore.createUpdateOperations(SlopReaction::class.java)
            .set("emote", emote)
            .set("slopName", slopName)
            .set("userLogin", userLogin)
            .set("updatedAt", now)
            .setOnInsert("createdAt", now)
        // BEFORE + upsert: the returned document is the PREVIOUS state —
        // null on the first cast, the old emote on a switch, the same emote
        // on an idempotent re-cast. One round trip, no read-then-write race.
        // (The builder's inherited methods return the ModifyOptions
        // supertype, so the chain is applied, not assigned.)
        val options = dev.morphia.FindAndModifyOptions().apply {
            returnDocument(ReturnDocument.BEFORE)
            upsert(true)
        }
        val previous = datastore.findAndModify(query, ops, options)
        return previous?.emote
    }

    override fun clear(slopId: String, userId: String): String? {
        // findAndDelete returns the removed document — the removed emote rides
        // back on the same delete, so the -1 delta is exact; null = nothing to
        // clear (the idempotent no-op).
        val removed = datastore.findAndDelete(
            datastore.find(SlopReaction::class.java)
                .filter(Filters.eq("slopId", slopId), Filters.eq("userId", userId)),
        )
        return removed?.emote
    }

    override fun mineFor(slopIds: Collection<String>, userId: String): Map<String, String> {
        if (slopIds.isEmpty()) return emptyMap()
        return datastore.find(SlopReaction::class.java)
            .filter(Filters.eq("userId", userId), Filters.`in`("slopId", slopIds))
            .iterator()
            .asSequence()
            .associate { it.slopId to it.emote }
    }

    override fun tally(slopId: String): ReactionTally {
        var like = 0L
        var laugh = 0L
        var love = 0L
        // Counted from the documents — the record repairs the cache, never
        // the other way around. A slop's reactions are bounded by its
        // audience, so the scan is fine for the (rare) recount path.
        datastore.find(SlopReaction::class.java)
            .filter(Filters.eq("slopId", slopId))
            .iterator()
            .forEach { r ->
                when (r.emote) {
                    SlopReaction.EMOTE_LIKE -> like += 1
                    SlopReaction.EMOTE_LAUGH -> laugh += 1
                    SlopReaction.EMOTE_LOVE -> love += 1
                }
            }
        return ReactionTally(like = like, laugh = laugh, love = love)
    }
}
