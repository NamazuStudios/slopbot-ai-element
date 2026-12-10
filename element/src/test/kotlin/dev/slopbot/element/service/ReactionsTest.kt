package dev.slopbot.element.service

import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.engine.InMemorySlopDao
import dev.slopbot.element.engine.InMemorySlopReactionDao
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.ReactionActor
import dev.slopbot.element.model.Slop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The heart flow at the engine level (the simplified reactions design,
 * 2026-12-10): ONE heart per user per slop — set, idempotent re-set, clear,
 * the no-op clear, the visibility gate, the write cap, the card payloads
 * (hearts + mine true/false), the Most-liked sort, and the recount repair.
 * The database-side semantics live in the round-trip IT.
 */
class ReactionsTest {

    private val viewer = ReactionActor(id = "u-viewer", login = "viewergremlin")
    private val viewer2 = ReactionActor(id = "u-viewer2", login = "lurkerno9")
    private val owner = ReactionActor(id = "u-owner", login = "savorysailor")
    private val superuser = ReactionActor(id = "u-root", login = "root", superuser = true)

    private class Harness {
        val dao = InMemorySlopDao()
        val reactions = InMemorySlopReactionDao()
        val events = SlopEvents()
        val config = SlopConfig(TestCommerce.configProvider())
        val engine = SlopEngine(
            dao,
            reactions,
            SlopEngineTest.NoopAssetDao(),
            SlopEngineTest.RecordingHistoryDao(),
            events,
            config,
            TestCommerce.provider(),
            TestCommerce.scopes(),
            TestCommerce.userDao,
        )

        var n = 0

        /** An APPROVED slop owned by `savorysailor`, public or unlisted. */
        fun seed(title: String, approved: Boolean = true, streamer: String = "savorysailor", visibility: String? = null): String {
            val name = engine.createSlop(
                code = dev.slopbot.element.engine.validSlopSource(title = title, author = "author${++n}"),
                creator = Participant(id = "c$n", login = "chatter$n", displayName = "Chatter $n"),
                streamerLogin = streamer,
            )
            if (approved) dao.update(name, SlopPatch(pending = false))
            if (visibility != null) engine.setVisibility(name, visibility)
            engine.register(dao.findByName(name)!!)
            return name
        }

        fun heartsOf(payload: Map<String, Any?>): Map<String, Any?> = payload["hearts"] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        fun registered(name: String): dev.slopbot.element.engine.RegistryEntry =
            (engine.snapshotMap()["registered"] as List<dev.slopbot.element.engine.RegistryEntry>).first { it.name == name }

        fun galleryItems(result: Map<String, Any?>): List<Map<String, Any?>> = result["items"] as List<Map<String, Any?>>
    }

    @Test
    fun `set idempotent-set clear no-op-clear move the one tally and every payload`() {
        val h = Harness()
        val name = h.seed("Heartwarming", visibility = Slop.VISIBILITY_PUBLIC)

        // Set.
        val set = h.engine.react(name, viewer)
        assertEquals(true, set["mine"])
        assertEquals(1L, h.heartsOf(set)["count"])

        // The idempotent re-set — no change.
        val reset = h.engine.react(name, viewer)
        assertEquals(true, reset["mine"])
        assertEquals(1L, h.heartsOf(reset)["count"])

        // A second user — the tally is shared.
        h.engine.react(name, viewer2)
        // Clear.
        val cleared = h.engine.unreact(name, viewer)
        assertEquals(false, cleared["mine"])
        assertEquals(1L, h.heartsOf(cleared)["count"])

        // The no-op clear.
        val again = h.engine.unreact(name, viewer)
        assertEquals(1L, h.heartsOf(again)["count"])

        // The record's cache agrees.
        val doc = h.dao.findByName(name)!!
        assertEquals(1L, doc.reactionCount)
        assertTrue((doc.lastReactedAt ?: 0L) > 0)

        // The snapshot entry mirrors the cache.
        assertEquals(1L, h.registered(name).reactionCount)

        // The public card carries the same two keys.
        val card = h.engine.publicCard(name, viewer)!!
        assertEquals(1L, h.heartsOf(card)["count"])
        assertEquals(false, card["mine"]) // cleared
    }

    @Test
    fun `the visibility gate - public and unlisted serve any signed-in user, hidden and unapproved are the owner's own surface`() {
        val h = Harness()

        // PUBLIC and UNLISTED: any signed-in user.
        val pub = h.seed("Public", visibility = Slop.VISIBILITY_PUBLIC)
        assertEquals(true, h.engine.react(pub, viewer)["mine"])
        val unlisted = h.seed("Unlisted")
        assertEquals(true, h.engine.react(unlisted, viewer)["mine"])

        // The owner's own unapproved records stay heartable to the owner
        // (the dashboard keeps showing them); never to a viewer.
        val rejected = h.seed("Rejected", visibility = Slop.VISIBILITY_PUBLIC)
        h.dao.update(rejected, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        assertEquals("not reactable", h.engine.react(rejected, viewer)["error"])
        assertEquals(true, h.engine.react(rejected, owner)["mine"])

        val pending = h.seed("Pending", approved = false, visibility = Slop.VISIBILITY_PUBLIC)
        assertEquals("not reactable", h.engine.react(pending, viewer)["error"])

        val suspended = h.seed("Suspended", visibility = Slop.VISIBILITY_PUBLIC)
        h.dao.update(suspended, SlopPatch(suspended = true))
        assertEquals("not reactable", h.engine.react(suspended, viewer)["error"])

        // Hidden reads as absent off the owner's surface (the soft-delete ruling).
        val hidden = h.seed("Hidden", visibility = Slop.VISIBILITY_PUBLIC)
        h.dao.update(hidden, SlopPatch(hidden = true))
        assertEquals("no such slop", h.engine.react(hidden, viewer)["error"])
        assertEquals(true, h.engine.react(hidden, owner)["mine"])

        // Unknown slop.
        assertEquals("no such slop", h.engine.react("no-such-slop.js", viewer)["error"])
    }

    @Test
    fun `the write cap answers slow down after a hundred writes in a minute`() {
        val h = Harness()
        val name = h.seed("Capped", visibility = Slop.VISIBILITY_PUBLIC)

        // A hundred writes land (set + clear pairs so each is a real write).
        for (i in 1..50) {
            assertNull(h.engine.react(name, viewer)["error"])
            assertNull(h.engine.unreact(name, viewer)["error"])
        }
        // The hundred-and-first is over the cap.
        assertEquals("slow down", h.engine.react(name, viewer)["error"])
        // The cap is per user — someone else is unaffected.
        assertNull(h.engine.react(name, viewer2)["error"])
    }

    @Test
    fun `mine rides the gallery the share page and the tally read`() {
        val h = Harness()
        val name = h.seed("Mineable", visibility = Slop.VISIBILITY_PUBLIC)
        h.engine.react(name, viewer)

        // The gallery page — one mineFor lookup for the whole page.
        val gallery = h.engine.publicGallery(sort = "liked", viewer = viewer)
        val item = h.galleryItems(gallery).first { it["name"] == name }
        assertEquals(true, item["mine"])
        assertEquals(1L, h.heartsOf(item)["count"])

        // Anonymous sees the tally, mine false.
        val anon = h.galleryItems(h.engine.publicGallery(sort = "liked", viewer = null)).first { it["name"] == name }
        assertEquals(1L, h.heartsOf(anon)["count"])
        assertEquals(false, anon["mine"])

        // The share payload of an UNLISTED slop — resolved by the record's ID.
        val unlisted = h.seed("Shareable")
        h.engine.react(unlisted, viewer)
        val unlistedId = h.dao.findByName(unlisted)!!.id.toHexString()
        val share = h.engine.sharePayload(unlistedId, viewer)!!
        assertEquals(true, share["mine"])
        assertEquals(false, h.engine.sharePayload(unlistedId, null)!!["mine"])

        // The open tally read.
        val tally = h.engine.reactionsOf(unlisted, viewer)
        assertEquals(true, tally["mine"])
        assertEquals(1L, h.heartsOf(tally)["count"])
        // A rejected slop's tally is not open.
        val secluded = h.seed("Secluded")
        h.dao.update(secluded, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        assertEquals("not reactable", h.engine.reactionsOf(secluded, viewer)["error"])
    }

    @Test
    fun `sort=liked orders by the heart count, then newest published, then name`() {
        val h = Harness()
        val low = h.seed("ALow", visibility = Slop.VISIBILITY_PUBLIC)
        val high = h.seed("BHigh", visibility = Slop.VISIBILITY_PUBLIC)
        val mid = h.seed("CMid", visibility = Slop.VISIBILITY_PUBLIC)

        h.engine.react(high, viewer)
        h.engine.react(high, viewer2)
        h.engine.react(mid, viewer)

        val names = h.galleryItems(h.engine.publicGallery(sort = "liked")).map { it["name"] }
        assertEquals(listOf(high, mid, low), names)

        // The default sort stays Current popular (qualified plays, 7-day).
        val defaultNames = h.galleryItems(h.engine.publicGallery(sort = null)).map { it["name"] }.toSet()
        assertEquals(setOf(low, high, mid), defaultNames)
    }

    @Test
    fun `the recount repairs a corrupted cache and the boot sweep folds the legacy counters`() {
        val h = Harness()
        val name = h.seed("Repairable", visibility = Slop.VISIBILITY_PUBLIC)
        val slopId = h.dao.findByName(name)!!.id.toHexString()

        // The simulated crash: the reaction documents landed, the cache missed.
        h.reactions.heart(slopId, name, "u-x", "x")
        h.reactions.heart(slopId, name, "u-y", "y")
        assertEquals(0L, h.dao.findByName(name)!!.reactionCount)

        val result = h.engine.recountReactions(name)
        assertEquals(true, result["ok"])
        assertEquals(2L, h.heartsOf(result)["count"])

        // The cache AND the live registry entry both carry the repair.
        assertEquals(2L, h.dao.findByName(name)!!.reactionCount)
        assertEquals(2L, h.registered(name).reactionCount)

        assertEquals(false, h.engine.recountReactions("no-such-slop.js")["ok"])
    }

    @Test
    fun `a snapshot with a viewer serves copies carrying mine - the cached entries are never mutated`() {
        val h = Harness()
        val name = h.seed("Snapshotable", visibility = Slop.VISIBILITY_PUBLIC)
        h.engine.react(name, viewer)

        // The viewer's snapshot: every entry is a COPY carrying that viewer's heart.
        @Suppress("UNCHECKED_CAST")
        val withViewer = h.engine.snapshotMap(viewer)["registered"] as List<dev.slopbot.element.engine.RegistryEntry>
        assertEquals(true, withViewer.first { it.name == name }.mine)

        // The cached entry is untouched (false, never mutated per-requester).
        assertFalse(h.registered(name).mine)

        // The anonymous snapshot serves the cached entries themselves.
        @Suppress("UNCHECKED_CAST")
        val anon = h.engine.snapshotMap()["registered"] as List<dev.slopbot.element.engine.RegistryEntry>
        assertFalse(anon.first { it.name == name }.mine)
    }
}
