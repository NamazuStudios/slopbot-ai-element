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
 * Trigger assignments (the public-slops design, pass 3): using a public slop is
 * assigning it triggers on your own channel — the only admission path. No copy,
 * no manual play, no `!slop` hit; the cooldown is per assignment; the credit
 * lands on the one record with the using channel; unpublish clears, a verdict
 * leaves inert.
 */
class TriggerAssignmentsTest {

    private class Harness {
        val dao = InMemorySlopDao()
        val events = SlopEvents()
        val config = SlopConfig(TestCommerce.configProvider())
        val engine = SlopEngine(
            dao, InMemorySlopReactionDao(), SlopEngineTest.NoopAssetDao(), SlopEngineTest.RecordingHistoryDao(),
            events, config, TestCommerce.provider(), TestCommerce.scopes(), TestCommerce.userDao,
        )
        val notes = java.util.concurrent.CopyOnWriteArrayList<String>()

        init {
            events.subscribe { type, payload -> if (type == "note") notes.add(payload["text"]?.toString() ?: "") }
        }

        /** This engine is playing [channel]'s stream. */
        fun playing(channel: String) = engine.config.configure(mapOf("channel" to channel))

        /** An APPROVED slop owned by [owner], with a record trigger on "boom". */
        fun seed(owner: String, title: String = "Owned Slop"): String {
            val name = engine.createSlop(
                code = dev.slopbot.element.engine.validSlopSource(title = title, author = "author"),
                creator = dev.slopbot.element.model.Participant(id = "c", login = "chatter", displayName = "Chatter"),
                streamerLogin = owner,
            )
            engine.setTriggers(name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 0, null)
            dao.update(name, SlopPatch(pending = false))
            engine.register(dao.findByName(name)!!)
            return name
        }

        fun current(): CurrentPlay? = engine.snapshotState()["plays"].let { (it as Map<*, *>)["current"] as CurrentPlay? }

        fun present(name: String) = engine.bundle(name, chained = false, playId = current()?.playId ?: error("no current play"))

        fun boom(login: String) = SlopTriggerEvent(type = "chat", text = "boom", userId = "u-$login", login = login)
    }

    private val owner = "ownerchannel"
    private val using = "usingchannel"

    @Test
    fun `a binding is one per channel and slop, validated, and counted when it can fire`() {
        val h = Harness()
        h.playing(using)
        val name = h.seed(owner)
        // A hidden (soft-deleted) slop cannot be assigned.
        h.dao.update(name, SlopPatch(hidden = true))
        assertEquals("this slop is not available", h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), null, null, null)["error"])
        h.dao.update(name, SlopPatch(hidden = false))
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        // The owner CAN now assign/bookmark their own slop (the unified-trigger
        // ruling, 2026-12-10: the owner is a channel — the guard is retired).
        val ownBm = h.engine.upsertBinding(owner, name, null, null, null, true)
        assertEquals(true, ownBm["ok"])
        // A bookmark alone: saved, cannot play, not counted.
        val bookmark = h.engine.upsertBinding(using, name, null, null, null, true)
        assertEquals(true, bookmark["ok"])
        assertEquals(0, h.dao.findByName(name)!!.assignmentCount)
        assertEquals(1, h.dao.listBindings(using).size)
        // Edit in place: triggers added — still one binding, now counted.
        val assigned = h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 90, true, true)
        assertEquals(true, assigned["ok"])
        assertEquals(1, h.dao.listBindings(using).size)
        assertEquals(90, h.dao.findBinding(using, name)!!.cooldownSeconds)
        assertEquals(1, h.dao.findByName(name)!!.assignmentCount)
        assertEquals(1, h.engine.registryEntry(name)!!.assignmentCount)
        // The cooldown clamps.
        h.engine.upsertBinding(using, name, null, 100_000, null, null)
        assertEquals(86400, h.dao.findBinding(using, name)!!.cooldownSeconds)
        // The record is untouched — no copy, no edit of the owner's slop.
        assertEquals(owner, h.dao.findByName(name)!!.streamer!!.login)
        assertEquals(Slop.VISIBILITY_PUBLIC, h.dao.findByName(name)!!.visibility)
    }

    @Test
    fun `a public slop plays on the using channel only through its binding triggers`() {
        val h = Harness()
        h.playing(using)
        val name = h.seed(owner)
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        h.engine.noteStreamStart()
        // No binding: the owner's own record trigger does NOT fire here.
        assertFalse(h.engine.dispatchTrigger(h.boom("viewer1")))
        // Assign, and the same event plays — via the binding.
        h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 0, true, null)
        assertTrue(h.engine.dispatchTrigger(h.boom("viewer1")))
        val play = h.current()!!
        assertEquals(name, play.name)
        assertTrue(play.viaBinding)
        // Presentation credits the ONE record, on the using channel.
        h.present(name)
        assertEquals(1L, h.dao.findByName(name)!!.qualifiedPlays)
        val record = h.dao.plays.single()
        assertEquals(using, record.channel)
        assertTrue(record.viaBinding)
        assertEquals("viewer1", record.actorLogin)
        // Manual play and search stay shut on this channel.
        h.engine.playEnded(name, play.playId)
        assertFalse(h.engine.play(name, "deck", chained = false))
        assertFalse(h.engine.searchableNames().contains(name))
        // Removing the binding stops it.
        assertEquals(true, h.engine.removeBinding(using, name)["ok"])
        assertFalse(h.engine.dispatchTrigger(h.boom("viewer2")))
        assertEquals(0, h.engine.registryEntry(name)!!.assignmentCount)
    }

    @Test
    fun `the cooldown is per assignment — the record and other channels are untouched`() {
        val h = Harness()
        h.playing(using)
        val name = h.seed(owner)
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        h.engine.noteStreamStart()
        h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 60, true, null)
        assertTrue(h.engine.dispatchTrigger(h.boom("viewer1")))
        h.present(name)
        h.engine.playEnded(name, h.current()!!.playId)
        assertTrue(h.engine.bindingCooldowns.onCooldown("$using/$name"))
        assertFalse(h.engine.cooldowns.onCooldown(name)) // the owner's record cooldown never armed
        // Cooled here: the same trigger does not fire again.
        assertFalse(h.engine.dispatchTrigger(h.boom("viewer2")))
        // The owner's channel plays it from the record trigger as always.
        h.playing(owner)
        h.engine.playEnded(name, h.current()?.playId)
        assertTrue(h.engine.dispatchTrigger(h.boom("viewer3")))
        assertTrue(h.engine.manualPlayAllowed(name)) // and the deck may play it there
    }

    @Test
    fun `the using channels streamer never credits and own manual play still works for the owner`() {
        val h = Harness()
        h.playing(using)
        val name = h.seed(owner)
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        h.engine.noteStreamStart()
        h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 0, true, null)
        assertTrue(h.engine.dispatchTrigger(h.boom(using)))
        h.present(name)
        assertEquals(SlopPlay.REASON_STREAMER, h.dao.plays.single().reason)
        assertEquals(using, h.dao.plays.single().channel)
        // The owner's own channel: manual play allowed, search resolves it.
        h.playing(owner)
        assertTrue(h.engine.manualPlayAllowed(name))
        assertTrue(h.engine.searchableNames().contains(name))
    }

    @Test
    fun `a verdict leaves the binding inert and unlisting preserves it`() {
        val h = Harness()
        h.playing(using)
        val name = h.seed(owner)
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        h.engine.noteStreamStart()
        h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 0, true, null)
        // Reject: pulled private, binding kept, cannot fire.
        h.engine.rejectPending(name, "nope")
        assertEquals(1, h.dao.listBindings(using).size)
        assertFalse(h.engine.dispatchTrigger(h.boom("viewer1")))
        // Re-publish (fresh start is for unpublish; a verdict kept the binding) — it fires again.
        h.dao.update(name, SlopPatch(moderation = Slop.MODERATION_APPROVED))
        h.engine.register(h.dao.findByName(name)!!)
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        assertTrue(h.engine.dispatchTrigger(h.boom("viewer1")))
        // Unlisting PRESERVES (confirmed 2026-12-10): the permalink still
        // resolves, only list membership changes — the binding stands.
        h.engine.setVisibility(name, Slop.VISIBILITY_UNLISTED)
        assertEquals(1, h.dao.listBindings(using).size)
    }

    @Test
    fun `the gallery scopes read this channels bindings and cards carry the flags`() {
        val h = Harness()
        h.playing(using)
        val name = h.seed(owner)
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        assertEquals(0, (h.engine.publicGallery(scope = "available", channel = using)["items"] as List<*>).size)
        assertEquals(0, (h.engine.publicGallery(scope = "available")["items"] as List<*>).size) // anonymous
        h.engine.upsertBinding(using, name, null, null, null, true) // bookmark only
        assertEquals(1, (h.engine.publicGallery(scope = "bookmarked", channel = using)["items"] as List<*>).size)
        assertEquals(0, (h.engine.publicGallery(scope = "available", channel = using)["items"] as List<*>).size)
        h.engine.upsertBinding(using, name, listOf(mapOf("type" to "chat", "patterns" to listOf("boom"))), 0, true, null)
        val scoped = h.engine.publicGallery(scope = "available", channel = using)
        assertEquals(1, (scoped["items"] as List<*>).size)
        val card = (scoped["items"] as List<*>).first() as Map<*, *>
        assertEquals(true, card["bound"])
        assertEquals(true, card["bookmarked"])
        // Another channel sees neither flag.
        val other = (h.engine.publicGallery(channel = "thirdchannel")["items"] as List<*>).first() as Map<*, *>
        assertEquals(false, other["bound"])
        assertEquals(false, other["bookmarked"])
        // The bindings list carries the card and the assignment.
        val listed = h.engine.bindings(using).single()
        assertEquals(name, listed["name"])
        assertEquals(true, (listed["binding"] as Map<*, *>)["enabled"])
        assertNull(h.engine.bindings("nobody").firstOrNull())
    }
}
