package dev.slopbot.element.service

import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.engine.InMemorySlopDao
import dev.slopbot.element.engine.InMemorySlopReactionDao
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.ReactionActor
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopReaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reaction flow at the engine level (the slop-reactions design, GREENLIT
 * 2026-12-10, pass 2): the cast/switch/clear transitions, the visibility
 * gate, the idempotence, the write cap, the card payloads (the public card,
 * the gallery, the share page, the snapshot entry), the Most liked sort, and
 * the recount repair. The database-side semantics (findAndModify, the unique
 * index, the atomic $inc) live in [dev.slopbot.element.dao.ReactionDaoRoundTripIT].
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

        /** An APPROVED slop owned by `savorysailor`, published or not per [visibility]. */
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

        @Suppress("UNCHECKED_CAST")
        fun reactionsOf(payload: Map<String, Any?>): Map<String, Any?> = payload["reactions"] as Map<String, Any?>

        /** The snapshot's registry entries — RegistryEntry objects, not maps. */
        @Suppress("UNCHECKED_CAST")
        fun registered(name: String): dev.slopbot.element.engine.RegistryEntry =
            (engine.snapshotMap()["registered"] as List<dev.slopbot.element.engine.RegistryEntry>).first { it.name == name }

        @Suppress("UNCHECKED_CAST")
        fun galleryItems(result: Map<String, Any?>): List<Map<String, Any?>> = result["items"] as List<Map<String, Any?>>
    }

    @Test
    fun `cast switch clear move the counters and every card payload`() {
        val h = Harness()
        val name = h.seed("Reactionary", visibility = Slop.VISIBILITY_PUBLIC)

        // Cast.
        val cast = h.engine.react(name, viewer, "like")
        assertEquals("like", cast["emote"])
        assertEquals(1L, h.reactionsOf(cast)["like"])
        assertEquals(1L, h.reactionsOf(cast)["total"])

        // Switch — one reaction per user per slop: the count MOVES.
        val switch = h.engine.react(name, viewer, "love")
        assertEquals("love", switch["emote"])
        assertEquals(0L, h.reactionsOf(switch)["like"])
        assertEquals(1L, h.reactionsOf(switch)["love"])
        assertEquals(1L, h.reactionsOf(switch)["total"])

        // A second user casts the same emote — the tally is shared.
        h.engine.react(name, viewer2, "love")
        // Clear.
        val cleared = h.engine.unreact(name, viewer)
        assertNull(cleared["emote"])
        assertEquals(1L, h.reactionsOf(cleared)["total"])

        // The record's cache agrees.
        val doc = h.dao.findByName(name)!!
        assertEquals(0L, doc.reactionLike)
        assertEquals(0L, doc.reactionLaugh)
        assertEquals(1L, doc.reactionLove)
        assertNotNull(doc.lastReactedAt)

        // The snapshot entry mirrors the cache (never a stale count).
        assertEquals(1L, h.registered(name).reactionLove)

        // The public card carries the same two keys.
        val card = h.engine.publicCard(name, viewer)!!
        assertEquals(1L, h.reactionsOf(card)["total"])
        assertNull(card["mineEmote"]) // cleared
    }

    @Test
    fun `the recast is idempotent and the clear of nothing is a no-op`() {
        val h = Harness()
        val name = h.seed("Idempotent", visibility = Slop.VISIBILITY_PUBLIC)

        h.engine.react(name, viewer, "laugh")
        val recast = h.engine.react(name, viewer, "laugh")
        assertEquals("laugh", recast["emote"])
        assertEquals(1L, h.reactionsOf(recast)["total"]) // NOT two

        h.engine.unreact(name, viewer)
        val again = h.engine.unreact(name, viewer)
        assertEquals(0L, h.reactionsOf(again)["total"]) // the second clear is a no-op

        val other = h.seed("Unrelated", visibility = Slop.VISIBILITY_PUBLIC)
        assertTrue(h.reactionsOf(h.engine.unreact(other, viewer)).containsKey("total"))
    }

    @Test
    fun `the visibility gate - public and unlisted serve any signed-in user, everything else is the owner's own surface`() {
        val h = Harness()

        // PUBLIC and UNLISTED: any signed-in user.
        val pub = h.seed("Public", visibility = Slop.VISIBILITY_PUBLIC)
        assertEquals("like", h.engine.react(pub, viewer, "like")["emote"])
        val unlisted = h.seed("Unlisted", visibility = Slop.VISIBILITY_UNLISTED)
        assertEquals("love", h.engine.react(unlisted, viewer, "love")["emote"])

        // PRIVATE: the owner and a superuser, never another viewer.
        val priv = h.seed("Private")
        assertEquals("not reactable", h.engine.react(priv, viewer, "like")["error"])
        assertEquals("like", h.engine.react(priv, owner, "like")["emote"])
        assertEquals("love", h.engine.react(priv, superuser, "love")["emote"])

        // The owner's own rejected/pending/suspended/hidden records stay reactable
        // to the owner (the dashboard keeps showing them); never to a viewer.
        val rejected = h.seed("Rejected", visibility = Slop.VISIBILITY_PUBLIC)
        h.dao.update(rejected, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        assertEquals("not reactable", h.engine.react(rejected, viewer, "like")["error"])
        assertEquals("like", h.engine.react(rejected, owner, "like")["emote"])

        val pending = h.seed("Pending", approved = false, visibility = Slop.VISIBILITY_PUBLIC)
        assertEquals("not reactable", h.engine.react(pending, viewer, "like")["error"])

        val suspended = h.seed("Suspended", visibility = Slop.VISIBILITY_PUBLIC)
        h.dao.update(suspended, SlopPatch(suspended = true))
        assertEquals("not reactable", h.engine.react(suspended, viewer, "like")["error"])

        // Hidden reads as absent off the owner's surface (the soft-delete ruling).
        val hidden = h.seed("Hidden", visibility = Slop.VISIBILITY_PUBLIC)
        h.dao.update(hidden, SlopPatch(hidden = true))
        assertEquals("no such slop", h.engine.react(hidden, viewer, "like")["error"])
        assertEquals("like", h.engine.react(hidden, owner, "like")["emote"])

        // Unknown slop and unknown emote.
        assertEquals("no such slop", h.engine.react("no-such-slop.js", viewer, "like")["error"])
        assertEquals("unknown emote", h.engine.react(pub, viewer, "hate")["error"])
    }

    @Test
    fun `the write cap answers slow down after a hundred writes in a minute`() {
        val h = Harness()
        val name = h.seed("Capped", visibility = Slop.VISIBILITY_PUBLIC)

        // A hundred writes land (alternating so each is a real write) — the
        // designer's revised ceiling (2026-12-10: a human under Twitch-only
        // login is never throttled; a script always is).
        for (i in 1..100) {
            val emote = if (i % 2 == 0) "like" else "love"
            assertNull(h.engine.react(name, viewer, emote)["error"])
        }
        // The hundred-and-first is over the cap.
        assertEquals("slow down", h.engine.react(name, viewer, "laugh")["error"])
        // The cap is per user — someone else is unaffected.
        assertNull(h.engine.react(name, viewer2, "laugh")["error"])
    }

    @Test
    fun `mine emote rides the gallery, the share page and the tally read`() {
        val h = Harness()
        val name = h.seed("Mineable", visibility = Slop.VISIBILITY_PUBLIC)
        h.engine.react(name, viewer, "laugh")

        // The gallery page — one mineFor lookup for the whole page.
        val gallery = h.engine.publicGallery(sort = "liked", viewer = viewer)
        val item = h.galleryItems(gallery).first { it["name"] == name }
        assertEquals("laugh", item["mineEmote"])
        assertEquals(1L, h.reactionsOf(item)["laugh"])

        // Anonymous sees the tally, no mineEmote.
        val anon = h.galleryItems(h.engine.publicGallery(sort = "liked", viewer = null)).first { it["name"] == name }
        assertEquals(1L, h.reactionsOf(anon)["total"])
        assertNull(anon["mineEmote"])

        // The share payload of an UNLISTED slop — resolved by the record's ID
        // (the permalink ruling, 2026-12-10: nothing is minted anymore).
        val unlisted = h.seed("Shareable", visibility = Slop.VISIBILITY_UNLISTED)
        h.engine.react(unlisted, viewer, "love")
        val unlistedId = h.dao.findByName(unlisted)!!.id.toHexString()
        val share = h.engine.sharePayload(unlistedId, viewer)!!
        assertEquals("love", share["mineEmote"])
        assertNull(h.engine.sharePayload(unlistedId, null)!!["mineEmote"])

        // The open tally read.
        val tally = h.engine.reactionsOf(unlisted, viewer)
        assertEquals("love", tally["mineEmote"])
        assertEquals(1L, h.reactionsOf(tally)["total"])
        assertEquals("not reactable", h.engine.reactionsOf(h.seed("Secluded"), viewer)["error"])
    }

    @Test
    fun `sort=liked orders by total, then newest published, then name`() {
        val h = Harness()
        val low = h.seed("ALow", visibility = Slop.VISIBILITY_PUBLIC)
        val high = h.seed("BHigh", visibility = Slop.VISIBILITY_PUBLIC)
        val mid = h.seed("CMid", visibility = Slop.VISIBILITY_PUBLIC)

        h.engine.react(high, viewer, "love")
        h.engine.react(high, viewer2, "like")
        h.engine.react(mid, viewer, "like")

        val names = h.galleryItems(h.engine.publicGallery(sort = "liked")).map { it["name"] }
        assertEquals(listOf(high, mid, low), names)

        // The default sort stays Current popular (qualified plays, 7-day).
        val defaultNames = h.galleryItems(h.engine.publicGallery(sort = null)).map { it["name"] }.toSet()
        assertEquals(setOf(low, high, mid), defaultNames)
    }

    @Test
    fun `the recount repairs a corrupted cache`() {
        val h = Harness()
        val name = h.seed("Repairable", visibility = Slop.VISIBILITY_PUBLIC)
        val slopId = h.dao.findByName(name)!!.id.toHexString()

        // The simulated crash: the reaction documents landed, the cache missed.
        h.reactions.cast(slopId, name, "u-x", "x", SlopReaction.EMOTE_LAUGH)
        h.reactions.cast(slopId, name, "u-y", "y", SlopReaction.EMOTE_LOVE)
        assertEquals(0L, h.dao.findByName(name)!!.reactionLaugh)

        val result = h.engine.recountReactions(name)
        assertEquals(true, result["ok"])
        assertEquals(2L, h.reactionsOf(result)["total"])
        assertEquals(1L, h.reactionsOf(result)["laugh"])
        assertEquals(1L, h.reactionsOf(result)["love"])

        // The cache AND the live registry entry both carry the repair.
        assertEquals(1L, h.dao.findByName(name)!!.reactionLaugh)
        assertEquals(1L, h.registered(name).reactionLaugh)

        assertEquals(false, h.engine.recountReactions("no-such-slop.js")["ok"])
    }

    @Test
    fun `a snapshot with a viewer serves copies carrying mineEmote - the cached entries are never mutated`() {
        val h = Harness()
        val name = h.seed("Snapshotable", visibility = Slop.VISIBILITY_PUBLIC)
        h.engine.react(name, viewer, "laugh")

        // The viewer's snapshot: every entry is a COPY carrying that viewer's emote.
        @Suppress("UNCHECKED_CAST")
        val withViewer = h.engine.snapshotMap(viewer)["registered"] as List<dev.slopbot.element.engine.RegistryEntry>
        assertEquals("laugh", withViewer.first { it.name == name }.mineEmote)

        // The cached entry is untouched (null mineEmote, never mutated per-requester).
        assertNull(h.registered(name).mineEmote)

        // The anonymous snapshot serves the cached entries themselves.
        @Suppress("UNCHECKED_CAST")
        val anon = h.engine.snapshotMap()["registered"] as List<dev.slopbot.element.engine.RegistryEntry>
        assertNull(anon.first { it.name == name }.mineEmote)
    }
}
