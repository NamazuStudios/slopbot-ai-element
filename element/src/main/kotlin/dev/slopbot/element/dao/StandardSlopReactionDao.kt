package dev.slopbot.element.dao

import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.Filters as MongoFilters
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Updates
import dev.morphia.query.filters.Filters
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopReaction
import dev.slopbot.element.spi.SlopbotDatabase
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.bson.Document

/**
 * The standard [SlopReactionDao] — Morphia against the element's `slopbot`
 * database, hearts edition (the 2026-12-10 simplification: one heart per
 * user per slop; the emote vocabulary is retired). The set and the clear
 * ride the RAW driver on the mapped collection — `findOneAndUpdate` /
 * `findOneAndDelete` — because Morphia 2.4's `findAndModify(Query,
 * UpdateOperations, …)` overload is the LEGACY API and throws at runtime
 * (seen live on the instance, 2026-12-10); the raw calls are the same
 * semantics with none of that risk, and match the counter write's raw
 * `$inc`/`$set` in [StandardSlopDao].
 */
@Singleton
class StandardSlopReactionDao @Inject constructor(
    private val database: SlopbotDatabase,
) : SlopReactionDao {

    private val datastore get() = database.datastore

    init {
        // The unique (slopId, userId) index — the one-heart rule, built at
        // first use (the mapped entity must also be pre-mapped in
        // SlopbotDatabaseProvider for this to resolve on the element's loader).
        datastore.ensureIndexes()
    }

    override fun find(slopId: String, userId: String): SlopReaction? =
        datastore.find(SlopReaction::class.java)
            .filter(Filters.eq("slopId", slopId), Filters.eq("userId", userId))
            .first()

    override fun heart(slopId: String, slopName: String, userId: String, userLogin: String): Boolean {
        val now = System.currentTimeMillis()
        // BEFORE + upsert: the returned document is the PREVIOUS state — null
        // when this call created the heart (+1), non-null when it already
        // stood (the idempotent no-op). One round trip; the document lock
        // serializes concurrent attempts.
        val previous = datastore.getCollection(SlopReaction::class.java).findOneAndUpdate(
            MongoFilters.and(
                MongoFilters.eq("slopId", slopId),
                MongoFilters.eq("userId", userId),
            ),
            Updates.combine(
                Updates.setOnInsert("slopName", slopName),
                Updates.setOnInsert("userLogin", userLogin),
                Updates.setOnInsert("createdAt", now),
                Updates.set("updatedAt", now),
            ),
            FindOneAndUpdateOptions()
                .returnDocument(ReturnDocument.BEFORE)
                .upsert(true),
        )
        return previous == null
    }

    override fun clear(slopId: String, userId: String): Boolean {
        // findOneAndDelete returns the removed document — a removal is +1's
        // exact undo; null = nothing to clear (the idempotent no-op).
        val removed = datastore.getCollection(SlopReaction::class.java).findOneAndDelete(
            MongoFilters.and(
                MongoFilters.eq("slopId", slopId),
                MongoFilters.eq("userId", userId),
            ),
        )
        return removed != null
    }

    override fun mineFor(slopIds: Collection<String>, userId: String): Set<String> {
        if (slopIds.isEmpty()) return emptySet()
        return datastore.find(SlopReaction::class.java)
            .filter(Filters.eq("userId", userId), Filters.`in`("slopId", slopIds))
            .iterator()
            .asSequence()
            .map { it.slopId }
            .toSet()
    }

    override fun tally(slopId: String): Long =
        datastore.getCollection(SlopReaction::class.java).countDocuments(
            MongoFilters.eq("slopId", slopId),
        )

    override fun repairAll(slops: List<Slop>): Int {
        // Group the reaction documents by slop in one aggregation, then write
        // only the slops whose cached count disagrees. This is both the boot
        // repair sweep and the one-time migration: the legacy per-emote
        // counters fold into `reactionCount` because the documents never
        // changed — only their meaning (a heart) did.
        val counts = mutableMapOf<String, Long>()
        val aggregate = datastore.getDatabase()
            .getCollection("slop_reactions")
            .aggregate(listOf(Document("\$group", Document("_id", "\$slopId").append("n", Document("\$sum", 1)))))
        val docs: List<Document> = aggregate.into(ArrayList())
        for (doc in docs) counts[doc.getString("_id")] = (doc["n"] as? Number)?.toLong() ?: 0L
        var repaired = 0
        val slopsCollection = datastore.getCollection(Slop::class.java)
        for (slop in slops) {
            val trueCount = counts[slop.id.toHexString()] ?: 0L
            if (slop.reactionCount != trueCount) {
                slopsCollection.updateOne(
                    MongoFilters.eq("_id", slop.id),
                    Updates.combine(
                        Updates.set("reactionCount", trueCount),
                        Updates.unset("reactionLike"),
                        Updates.unset("reactionLaugh"),
                        Updates.unset("reactionLove"),
                    ),
                )
                repaired += 1
            }
        }
        return repaired
    }
}
