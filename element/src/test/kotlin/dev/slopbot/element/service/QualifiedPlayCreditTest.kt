package dev.slopbot.element.service

import dev.slopbot.api.slop.SlopTriggerEvent
import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.engine.InMemorySlopDao
import dev.slopbot.element.engine.InMemorySlopReactionDao
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopPlay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The engine-level credit trail (the public-slops design, pass 1): a trigger
 * play credits only when the overlay presents it, the dedupe window holds, the
 * excluded paths record their reason, a cancelled play is never recorded, and
 * the raw playCount is untouched by the qualified counters.
 */
class QualifiedPlayCreditTest {

    private class Harness {
        val dao = InMemorySlopDao()
        val events = SlopEvents()
        val config = SlopConfig(TestCommerce.configProvider())
        val engine = SlopEngine(
            dao,
            InMemorySlopReactionDao(),
            SlopEngineTest.NoopAssetDao(),
            SlopEngineTest.RecordingHistoryDao(),
            events,
            config,
            TestCommerce.provider(),
            TestCommerce.scopes(),
            TestCommerce.userDao,
        )

        /** A chat-triggered, approved slop owned by `savorysailor`. */
        fun seedTriggers(name: String = ""): String {
            val created = engine.createSlop(
                code = dev.slopbot.element.engine.validSlopSource(title = "Credited Slop", author = "testauthor"),
                creator = dev.slopbot.element.model.Participant(id = "1", login = "testauthor", displayName = "TestAuthor"),
                streamerLogin = "savorysailor",
            )
            val n = name.ifEmpty { created }
            engine.setTriggers(n, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 0, null)
            dao.update(n, SlopPatch(pending = false))
            engine.register(dao.findByName(n)!!)
            return n
        }

        fun current(): CurrentPlay? = engine.snapshotState()["plays"].let { (it as Map<*, *>)["current"] as CurrentPlay? }

        /** The overlay's presentation signal: it pulls the bundle for the live play. */
        fun present(name: String) {
            val play = current() ?: error("no current play")
            assertEquals(name, play.name)
            engine.bundle(name, chained = false, playId = play.playId)
        }

        fun event(login: String, synthetic: Boolean = false, broadcaster: Boolean = false) = SlopTriggerEvent(
            type = "chat", text = "boom", userId = "u-$login", login = login,
            synthetic = synthetic, broadcaster = broadcaster,
        )
    }

    @Test
    fun `a viewers trigger play credits when the overlay presents it`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        // Not yet presented: nothing is recorded or credited.
        assertEquals(0L, h.dao.findByName(name)!!.qualifiedPlays)
        assertTrue(h.dao.plays.isEmpty())
        h.present(name)
        val doc = h.dao.findByName(name)!!
        assertEquals(1L, doc.qualifiedPlays)
        assertEquals(1L, doc.qualifiedPlays7d)
        assertEquals(1L, doc.qualifiedPlays30d)
        assertTrue(h.dao.plays.single().qualified)
        assertNull(h.dao.plays.single().reason)
        assertEquals("viewer1", h.dao.plays.single().actorLogin)
        assertEquals("savorysailor", h.dao.plays.single().channel)
        // The registry entry mirrors the counters.
        assertEquals(1L, h.engine.registryEntry(name)!!.qualifiedPlays)
    }

    @Test
    fun `the same user inside the ten-minute window plays but does not re-credit`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        h.present(name)
        h.engine.playEnded(name, h.current()!!.playId)
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        h.present(name)
        assertEquals(1L, h.dao.findByName(name)!!.qualifiedPlays)
        assertEquals(2, h.dao.plays.size)
        assertFalse(h.dao.plays[1].qualified)
        assertEquals(SlopPlay.REASON_DEDUPED, h.dao.plays[1].reason)
        // Another viewer credits independently.
        h.engine.playEnded(name, h.current()!!.playId)
        assertTrue(h.engine.dispatchTrigger(h.event("viewer2")))
        h.present(name)
        assertEquals(2L, h.dao.findByName(name)!!.qualifiedPlays)
    }

    @Test
    fun `outside the window the same user credits again`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        // A qualified play twenty minutes ago (the durable window check reads the trail).
        h.dao.recordPlay(SlopPlay().apply {
            slopName = name; slopId = h.dao.findByName(name)!!.id.toHexString()
            channel = "savorysailor"; actorLogin = "viewer1"; qualified = true
            timestamp = System.currentTimeMillis() - 20 * 60 * 1000L
        })
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        h.present(name)
        assertEquals(1L, h.dao.findByName(name)!!.qualifiedPlays)
        assertTrue(h.dao.plays.last().qualified)
    }

    @Test
    fun `the streamers own trigger never credits`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(h.event("savorysailor", broadcaster = true)))
        h.present(name)
        assertEquals(0L, h.dao.findByName(name)!!.qualifiedPlays)
        assertEquals(SlopPlay.REASON_STREAMER, h.dao.plays.single().reason)
    }

    @Test
    fun `a manual deck play never credits`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.play(name, "deck", chained = false))
        h.present(name)
        assertEquals(0L, h.dao.findByName(name)!!.qualifiedPlays)
        assertEquals(SlopPlay.REASON_MANUAL, h.dao.plays.single().reason)
        // The raw playCount is a different statistic — it still bumps.
        assertEquals(1L, h.dao.findByName(name)!!.playCount)
    }

    @Test
    fun `a synthetic dispatch never credits`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1", synthetic = true)))
        h.present(name)
        assertEquals(SlopPlay.REASON_SYNTHETIC, h.dao.plays.single().reason)
        assertEquals(0L, h.dao.findByName(name)!!.qualifiedPlays)
    }

    @Test
    fun `an offline play never credits`() {
        val h = Harness()
        val name = h.seedTriggers()
        // No stream-start notice: the channel is offline.
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        h.present(name)
        assertEquals(SlopPlay.REASON_OFFLINE, h.dao.plays.single().reason)
        assertEquals(0L, h.dao.findByName(name)!!.qualifiedPlays)
    }

    @Test
    fun `a queued play cancelled before presentation is never recorded`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        h.present(name)
        h.engine.playEnded(name, h.current()!!.playId)
        // Queue a second play behind a busy stage, then remove it before it airs.
        assertTrue(h.engine.dispatchTrigger(h.event("viewer2")))
        h.present(name)
        assertTrue(h.engine.dispatchTrigger(h.event("viewer3")))
        h.engine.cancelAllPlays()
        assertEquals(2, h.dao.plays.size) // viewer1 + viewer2 only; viewer3 never aired
        assertEquals(2L, h.dao.findByName(name)!!.qualifiedPlays)
    }

    @Test
    fun `the end report is the fallback presentation signal`() {
        val h = Harness()
        val name = h.seedTriggers()
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(h.event("viewer1")))
        // No bundle fetch — the overlay reports the end directly.
        assertTrue(h.engine.playEnded(name, h.current()!!.playId))
        assertEquals(1L, h.dao.findByName(name)!!.qualifiedPlays)
        assertEquals(1, h.dao.plays.size)
    }

    @Test
    fun `an event-trigger play — a raid — counts as qualified`() {
        val h = Harness()
        val created = h.engine.createSlop(
            code = dev.slopbot.element.engine.validSlopSource(title = "Raid Horn", author = "testauthor"),
            creator = dev.slopbot.element.model.Participant(id = "1", login = "testauthor", displayName = "TestAuthor"),
            streamerLogin = "savorysailor",
        )
        h.engine.setTriggers(created, listOf(mapOf("type" to "raid")), 0, null)
        h.dao.update(created, SlopPatch(pending = false))
        h.engine.register(h.dao.findByName(created)!!)
        h.engine.noteStreamStart()
        assertTrue(h.engine.dispatchTrigger(SlopTriggerEvent(type = "raid", userId = "u-raider", login = "raider", viewers = 30)))
        h.present(created)
        assertEquals(1L, h.dao.findByName(created)!!.qualifiedPlays)
        assertEquals("raid", h.dao.plays.single().triggerType)
    }

    @Test
    fun `existing slops read UNLISTED with zero qualified counts — and the patch writes the new fields`() {
        val h = Harness()
        val name = h.seedTriggers()
        val doc = h.dao.findByName(name)!!
        assertEquals(Slop.VISIBILITY_UNLISTED, doc.visibility)  // the two-state default (2026-12-10)
        assertEquals(0L, doc.qualifiedPlays)
        assertNull(doc.publishedAt)
        assertNull(doc.shareToken)
        assertEquals(0, doc.assignmentCount)
        h.dao.update(name, SlopPatch(visibility = Slop.VISIBILITY_PUBLIC, publishedAt = 123L, shareToken = "tok"))
        val patched = h.dao.findByName(name)!!
        assertEquals(Slop.VISIBILITY_PUBLIC, patched.visibility)
        assertEquals(123L, patched.publishedAt)
        assertEquals("tok", patched.shareToken)
        // A re-put (the update path) keeps the public-slops fields.
        h.dao.put(patched, "export const meta = { title: 'x' };", streamerLogin = "savorysailor")
        assertEquals(Slop.VISIBILITY_PUBLIC, h.dao.findByName(name)!!.visibility)
    }

    @Test
    fun `the rollups drive the seven and thirty day windows`() {
        val h = Harness()
        val name = h.seedTriggers()
        val doc = h.dao.findByName(name)!!
        val slopId = doc.id.toHexString()
        h.dao.playDays["$slopId|2026-12-10"] = 3L
        h.dao.playDays["$slopId|2026-12-05"] = 2L   // inside 7d
        h.dao.playDays["$slopId|2026-11-25"] = 5L   // outside 7d, inside 30d
        h.dao.playDays["$slopId|2026-10-01"] = 7L   // outside both
        h.dao.creditQualifiedPlay(name, "2026-12-10", System.currentTimeMillis())
        val after = h.dao.findByName(name)!!
        assertEquals(6L, after.qualifiedPlays7d)     // 3 + 2 + the new credit (same day as the 3)
        assertEquals(11L, after.qualifiedPlays30d)   // 6 + 5
        assertEquals(1L, after.qualifiedPlays)
    }
}
