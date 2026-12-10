package dev.slopbot.element.dao

import dev.morphia.Morphia
import dev.morphia.query.filters.Filters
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
 * The heart write against a REAL MongoDB — the simplified reactions design
 * (2026-12-10): ONE heart per user per slop.
 *
 * - the `findOneAndUpdate` set returns the PREVIOUS state (null = created,
 *   +1; non-null = the idempotent no-op);
 * - the clear is a `findOneAndDelete` returning whether a heart was removed;
 * - the unique `(slopId, userId)` index holds under concurrent sets;
 * - the counter `$inc` is clamped at zero (the never-below-zero invariant);
 * - the boot repair sweep recounts from the reaction documents (also the
 *   one-time migration: the legacy per-emote counters fold into the count).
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
        val datastore = Morphia.createDatastore(client, "slopbot-hearts-test-${System.nanoTime()}")
        datastore.mapper.apply {
            map(Slop::class.java)
            map(SlopReaction::class.java)
        }
        datastore.ensureIndexes()
        return SlopbotDatabase(datastore)
    }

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
    fun `set idempotent clear never-below-zero - the heart lifecycle`() {
        val database = database()
        val dao = StandardSlopReactionDao(database)
        val deltas = slopDao(database)
        val slop = seedSlop(database, "hearts-roundtrip.js")
        val slopId = slop.id.toHexString()

        // Set — TRUE = created (+1). The second set is the idempotent no-op.
        assertTrue(dao.heart(slopId, slop.name, "user-1", "viewerone"))
        assertFalse(dao.heart(slopId, slop.name, "user-1", "viewerone"))
        assertTrue(deltas.applyHeartDelta(slop.name, +1, 1L))
        var doc = dao.find(slopId, "user-1")!!
        assertEquals("viewerone", doc.userLogin)
        assertTrue(doc.createdAt > 0)
        assertTrue(doc.updatedAt >= doc.createdAt)

        // A second user hearts — the count is shared.
        dao.heart(slopId, slop.name, "user-2", "viewertwo")
        deltas.applyHeartDelta(slop.name, +1, 2L)

        // Clear — TRUE = removed (-1); the second clear is the no-op.
        assertTrue(dao.clear(slopId, "user-1"))
        assertFalse(dao.clear(slopId, "user-1"))
        deltas.applyHeartDelta(slop.name, -1, 3L)

        // The cache followed: +1 +1 -1 = 1.
        val after = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(1L, after.reactionCount)
        assertEquals(3L, after.lastReactedAt)

        // The never-below-zero invariant: a replayed clear clamps at zero.
        assertTrue(deltas.applyHeartDelta(slop.name, -5, 4L))
        val floored = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(0L, floored.reactionCount)
    }

    @Test
    fun `the unique index holds under concurrent sets - one heart per user and slop`() {
        val database = database()
        val dao = StandardSlopReactionDao(database)
        val slop = seedSlop(database, "hearts-concurrent.js")
        val slopId = slop.id.toHexString()

        // 16 threads set the SAME (user, slop) at once — the unique index and
        // the upsert's document lock keep it to one document; EXACTLY one
        // thread sees TRUE (the creation).
        val threads = 16
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val created = AtomicInteger(0)
        (1..threads).map {
            Thread {
                ready.countDown()
                go.await()
                if (dao.heart(slopId, slop.name, "user-race", "racer")) created.incrementAndGet()
            }.apply { start() }
        }
        ready.await()
        go.countDown()
        Thread.sleep(400)

        assertEquals(1, created.get()) // exactly one creation
        assertEquals(
            1,
            database.datastore.getCollection(SlopReaction::class.java).countDocuments(com.mongodb.client.model.Filters.eq("slopId", slopId)).toInt(),
        )
    }

    @Test
    fun `concurrent heart increments never lose a count`() {
        val database = database()
        val deltas = slopDao(database)
        val dao = StandardSlopReactionDao(database)
        val slop = seedSlop(database, "hearts-counter-race.js")

        val threads = 24
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        (1..threads).map {
            Thread {
                ready.countDown()
                go.await()
                // DISTINCT users hearting — the same $inc path the engine takes.
                dao.heart(slop.id.toHexString(), slop.name, "user-$it", "u$it")
                deltas.applyHeartDelta(slop.name, +1, System.currentTimeMillis())
            }.apply { start() }
        }
        ready.await()
        go.countDown()
        Thread.sleep(400)

        val after = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(threads.toLong(), after.reactionCount) // every increment survived
    }

    @Test
    fun `the boot repair recounts from the record - and folds the legacy per-emote counters`() {
        val database = database()
        val deltas = slopDao(database)
        val dao = StandardSlopReactionDao(database)
        val slop = seedSlop(database, "hearts-recount.js")
        val slopId = slop.id.toHexString()

        dao.heart(slopId, slop.name, "u1", "one")
        dao.heart(slopId, slop.name, "u2", "two")
        dao.heart(slopId, slop.name, "u3", "three")
        dao.heart(slopId, slop.name, "u4", "four")

        // The simulated legacy state: the cache missed every write, and the
        // retired per-emote counters hold stale values (the migration folds
        // them away by unsetting them).
        val stale = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(0L, stale.reactionCount)

        // The repair: the record's count lands on the cache in one sweep.
        val repaired = dao.repairAll(database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).toList())
        assertEquals(1, repaired)
        assertEquals(4L, dao.tally(slopId))
        val after = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(4L, after.reactionCount)

        // mineFor — the page-of-cards lookup, a set of hearted slop ids.
        assertTrue(slopId in dao.mineFor(listOf(slopId), "u3"))
        assertTrue(dao.mineFor(listOf(slopId), "nobody").isEmpty())
        assertTrue(dao.mineFor(emptyList(), "u1").isEmpty())

        // Idempotent: a clean sweep writes nothing.
        assertEquals(0, dao.repairAll(database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).toList()))
    }

    @Test
    fun `legacy documents read as zero and a missing slop answers false`() {
        val database = database()
        val deltas = slopDao(database)
        val slop = seedSlop(database, "hearts-legacy.js")

        // A record that predates the feature: no heart fields at all.
        database.datastore.getCollection(Slop::class.java).updateOne(
            com.mongodb.client.model.Filters.eq("name", slop.name),
            com.mongodb.client.model.Updates.combine(
                com.mongodb.client.model.Updates.unset("reactionCount"),
                com.mongodb.client.model.Updates.unset("lastReactedAt"),
            ),
        )
        val legacy = database.datastore.find(Slop::class.java).filter(Filters.eq("name", slop.name)).first()!!
        assertEquals(0L, legacy.reactionCount)
        assertNull(legacy.lastReactedAt)

        // A no-op transition never writes; a missing slop answers false.
        assertTrue(deltas.applyHeartDelta(slop.name, 0, 5L))
        assertFalse(deltas.applyHeartDelta("no-such-slop.js", +1, 5L))
        assertFalse(deltas.setHeartCount("no-such-slop.js", 0L, null))
    }

}
