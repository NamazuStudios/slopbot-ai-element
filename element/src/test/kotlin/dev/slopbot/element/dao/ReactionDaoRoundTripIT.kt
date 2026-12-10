package dev.slopbot.element.dao

import dev.morphia.Morphia
import dev.morphia.query.filters.Filters
import dev.slopbot.element.model.ReactionDelta
import dev.slopbot.element.model.ReactionTally
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopReaction
import dev.slopbot.element.service.SlopEngineTest
import dev.slopbot.element.spi.SlopbotDatabase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * The reaction write against a REAL MongoDB — the slop-reactions design's
 * database-side semantics (GREENLIT 2026-12-10, pass 1):
 *
 * - the `findAndModify` cast returns the PREVIOUS emote from the same round
 *   trip (null on the first cast, the old emote on a switch, equal on an
 *   idempotent re-cast);
 * - the unique (slopId, userId) index holds under concurrent casts — one
 *   document per (user, slop), no matter the interleaving;
 * - the counter transition is a database-side atomic `$inc` — concurrent
 *   writers on one slop never lose an increment;
 * - the recount rebuilds a corrupted cache from the reaction documents;
 * - legacy documents (no reaction fields) read as zero.
 *
 * Requires MongoDB — excluded from the default build; runs under the
 * `-Pintegration` profile:
 *
 *     MONGO_URI=mongodb://localhost:27017 mvn verify -Pintegration -pl element
 */
@EnabledIfEnvironmentVariable(named = "MONGO_URI", matches = ".+")
class ReactionDaoRoundTripIT {

    private fun database(): SlopbotDatabase {
        val client = com.mongodb.client.MongoClients.create(System.getenv("MONGO_URI"))
        val datastore = Morphia.createDatastore(client, "slopbot-reactions-test-${System.nanoTime()}")
        datastore.mapper.apply {
            map(Slop::class.java)
            map(SlopReaction::class.java)
        }
        datastore.ensureIndexes()
        return SlopbotDatabase(datastore)
    }

    /** A minimal slop record — the counters' host. */
    private fun seedSlop(database: SlopbotDatabase, name: String): Slop {
        val slop = Slop()
        slop.name = name
        slop.displayName = name
        database.datastore.save(slop)
        return slop
    }

    private fun slopDao(database: SlopbotDatabase): StandardSlopDao =
        StandardSlopDao(database, InMemorySourceStore(), SlopEngineTest.NoopAssetDao())

    @Test
    fun `cast switch clear - the previous emote rides every transition`() {
        val database = database()
        val dao = StandardSlopReactionDao(database)
        val deltas = slopDao(database)
        val slop = seedSlop(database, "reactions-roundtrip.js")
        val slopId = slop.id.toHexString()

        // First cast — null previous; the transition lands on the cache.
        assertNull(dao.cast(slopId, slop.name, "user-1", "viewerone", SlopReaction.EMOTE_LIKE))
        assertTrue(deltas.applyReactionDelta(slop.name, ReactionDelta.of(SlopReaction.EMOTE_LIKE), 1L))
        val doc = dao.find(slopId, "user-1")!!
        assertEquals(SlopReaction.EMOTE_LIKE, doc.emote)
        assertEquals("viewerone", doc.userLogin)
        assertTrue(doc.createdAt > 0)   // the cast stamps the wall clock
        assertTrue(doc.updatedAt >= doc.createdAt)

        // Idempotent re-cast — equal previous, no transition.
        assertEquals(SlopReaction.EMOTE_LIKE, dao.cast(slopId, slop.name, "user-1", "viewerone", SlopReaction.EMOTE_LIKE))

        // Switch — the OLD emote rides back and the transition moves one count.
        assertEquals(SlopReaction.EMOTE_LIKE, dao.cast(slopId, slop.name, "user-1", "viewerone", SlopReaction.EMOTE_LOVE))
        assertTrue(
            deltas.applyReactionDelta(
                slop.name,
                ReactionDelta.switch(SlopReaction.EMOTE_LIKE, SlopReaction.EMOTE_LOVE),
                2L,
            ),
        )
        assertEquals(SlopReaction.EMOTE_LOVE, dao.find(slopId, "user-1")!!.emote)

        // Clear — the removed emote rides back; the caller applies the -1.
        val removed = dao.clear(slopId, "user-1")
        assertEquals(SlopReaction.EMOTE_LOVE, removed)
        assertTrue(deltas.applyReactionDelta(slop.name, ReactionDelta.ofRemoval(removed!!), 3L))
        assertNull(dao.clear(slopId, "user-1")) // the second clear is a no-op

        // The cache followed every delta: +1 like, -1 like (switch), +1 love,
        // -1 love (clear) — and the last APPLIED stamp was the clear's.
        val after = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(0L, after.reactionLike)
        assertEquals(0L, after.reactionLove)
        assertEquals(0L, after.reactionLike + after.reactionLaugh + after.reactionLove)
        assertEquals(3L, after.lastReactedAt) // the clear's stamp; the second clear applied none
    }

    @Test
    fun `the unique index holds under concurrent casts - one document per user and slop`() {
        val database = database()
        val dao = StandardSlopReactionDao(database)
        val slop = seedSlop(database, "reactions-concurrent.js")
        val slopId = slop.id.toHexString()

        // 16 threads cast the SAME (user, slop) at once — the unique index
        // and the upsert's document lock keep it to one document; the
        // returned previous values chain exactly (one null, the rest LIKE).
        val threads = 16
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val firsts = AtomicInteger(0)
        val recast = AtomicInteger(0)
        (1..threads).map {
            Thread {
                ready.countDown()
                go.await()
                when (dao.cast(slopId, slop.name, "user-race", "racer", SlopReaction.EMOTE_LIKE)) {
                    null -> firsts.incrementAndGet()
                    SlopReaction.EMOTE_LIKE -> recast.incrementAndGet()
                }
            }.apply { start() }
        }
        ready.await()
        go.countDown()
        Thread.sleep(400)

        assertEquals(1, firsts.get()) // exactly one insert
        assertEquals(threads - 1, recast.get()) // the rest re-cast the same emote
        assertEquals(
            1,
            database.datastore.find(SlopReaction::class.java).filter(Filters.eq("slopId", slopId)).toList().size,
        )
    }

    @Test
    fun `concurrent counter increments never lose a count`() {
        val database = database()
        val deltas = slopDao(database)
        val dao = StandardSlopReactionDao(database)
        val slop = seedSlop(database, "reactions-counter-race.js")

        val threads = 24
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        (1..threads).map { i ->
            Thread {
                ready.countDown()
                go.await()
                // DISTINCT users casting — the same $inc path the engine takes.
                dao.cast(slop.id.toHexString(), slop.name, "user-$i", "u$i", SlopReaction.EMOTE_LAUGH)
                deltas.applyReactionDelta(slop.name, ReactionDelta.of(SlopReaction.EMOTE_LAUGH), System.currentTimeMillis())
            }.apply { start() }
        }
        ready.await()
        go.countDown()
        Thread.sleep(400)

        val after = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(threads.toLong(), after.reactionLaugh) // every increment survived
    }

    @Test
    fun `the recount repairs a corrupted cache from the record`() {
        val database = database()
        val deltas = slopDao(database)
        val dao = StandardSlopReactionDao(database)
        val slop = seedSlop(database, "reactions-recount.js")
        val slopId = slop.id.toHexString()

        dao.cast(slopId, slop.name, "u1", "one", SlopReaction.EMOTE_LIKE)
        dao.cast(slopId, slop.name, "u2", "two", SlopReaction.EMOTE_LAUGH)
        dao.cast(slopId, slop.name, "u3", "three", SlopReaction.EMOTE_LOVE)
        dao.cast(slopId, slop.name, "u4", "four", SlopReaction.EMOTE_LOVE)

        // The simulated crash: the cache missed every write.
        val before = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(0L, before.reactionLove)

        // The recount: the record repairs the cache.
        val tally = dao.tally(slopId)
        assertEquals(ReactionTally(like = 1, laugh = 1, love = 2), tally)
        assertEquals(4, tally.total)
        assertTrue(deltas.setReactionTally(slop.name, tally, null))

        val after = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(1L, after.reactionLike)
        assertEquals(1L, after.reactionLaugh)
        assertEquals(2L, after.reactionLove)

        // mineFor — the page-of-cards lookup, one query for a whole page.
        assertEquals(SlopReaction.EMOTE_LOVE, dao.mineFor(listOf(slopId), "u3")[slopId])
        assertTrue(dao.mineFor(listOf(slopId), "nobody").isEmpty())
        assertTrue(dao.mineFor(emptyList(), "u1").isEmpty())
    }

    @Test
    fun `legacy documents read as zero and a missing slop answers false`() {
        val database = database()
        val deltas = slopDao(database)
        val slop = seedSlop(database, "reactions-legacy.js")

        // A record that predates the feature: no reaction fields at all.
        database.datastore.getCollection(Slop::class.java).updateOne(
            com.mongodb.client.model.Filters.eq("name", slop.name),
            com.mongodb.client.model.Updates.combine(
                com.mongodb.client.model.Updates.unset("reactionLike"),
                com.mongodb.client.model.Updates.unset("reactionLaugh"),
                com.mongodb.client.model.Updates.unset("reactionLove"),
                com.mongodb.client.model.Updates.unset("lastReactedAt"),
            ),
        )
        val legacy = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(0L, legacy.reactionLike)
        assertEquals(0L, legacy.reactionLaugh)
        assertEquals(0L, legacy.reactionLove)
        assertNull(legacy.lastReactedAt)

        // A no-op transition never writes; a missing slop answers false.
        assertTrue(deltas.applyReactionDelta(slop.name, ReactionDelta(), 5L))
        assertFalse(deltas.applyReactionDelta("no-such-slop.js", ReactionDelta.of(SlopReaction.EMOTE_LIKE), 5L))
        assertFalse(deltas.setReactionTally("no-such-slop.js", ReactionTally(), null))
    }
}
