package dev.slopbot.element.service

import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.engine.InMemorySlopDao
import dev.slopbot.element.engine.InMemorySlopReactionDao
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.model.ReactionActor
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopBinding
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Publishing, share links, and the public gallery (the public-slops design,
 * pass 2): the publish gates, the total unpublish (bindings cleared) versus the
 * platform pull (bindings kept, inert), the share link's resolution and
 * rotation, the gallery's sorts/filters/pagination, and the no-leak rule for
 * public payloads.
 */
class PublicGalleryTest {

    private class Harness {
        val dao = InMemorySlopDao()
        val events = SlopEvents()
        val config = SlopConfig(TestCommerce.configProvider())
        val engine = SlopEngine(
            dao, InMemorySlopReactionDao(), SlopEngineTest.NoopAssetDao(), SlopEngineTest.RecordingHistoryDao(),
            events, config, TestCommerce.provider(), TestCommerce.scopes(), TestCommerce.userDao,
        )

        var n = 0

        /** An APPROVED slop owned by `savorysailor`, authored by `author-<i>`. */
        fun seed(title: String, approved: Boolean = true, streamer: String = "savorysailor", nsfw: Boolean = false, tags: List<String> = emptyList()): String {
            val name = engine.createSlop(
                code = dev.slopbot.element.engine.validSlopSource(title = title, author = "author${++n}"),
                creator = dev.slopbot.element.model.Participant(id = "c$n", login = "chatter$n", displayName = "Chatter $n"),
                streamerLogin = streamer,
            )
            if (approved) dao.update(name, SlopPatch(pending = false))
            dao.update(name, SlopPatch(nsfw = nsfw, tags = tags.ifEmpty { null }))
            engine.register(dao.findByName(name)!!)
            return name
        }

        fun names(result: Map<String, Any?>): List<String> = (result["items"] as List<*>).map { (it as Map<*, *>)["name"].toString() }
    }

    @Test
    fun `publishing requires APPROVED`() {
        val h = Harness()
        val pending = h.seed("Pending", approved = false)
        assertEquals(false, h.engine.setVisibility(pending, "PUBLIC")["ok"])
        val approved = h.seed("Approved")
        val result = h.engine.setVisibility(approved, "PUBLIC")
        assertEquals(true, result["ok"])
        assertEquals(Slop.VISIBILITY_PUBLIC, h.dao.findByName(approved)!!.visibility)
        assertNotNull(h.dao.findByName(approved)!!.publishedAt)
        assertNull(h.dao.findByName(approved)!!.shareToken) // PUBLIC uses the canonical name link
        assertEquals(Slop.VISIBILITY_PUBLIC, h.engine.registryEntry(approved)!!.visibility)
        // A REJECTED slop cannot publish (the record-level suspend is retired —
        // the 2026-12-11 ruling: the per-channel Enabled toggle is the on/off,
        // and the superuser deletes).
        val rejected = h.seed("Rejected")
        h.dao.update(rejected, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        assertEquals(false, h.engine.setVisibility(rejected, "PUBLIC")["ok"])
        assertEquals("unknown visibility", h.engine.setVisibility(h.seed("X"), "WHATEVER")["error"])
        assertEquals("unknown visibility", h.engine.setVisibility(h.seed("Y"), "PRIVATE")["error"])  // retired (2026-12-10)
    }

    @Test
    fun `unlisted publishes without minting - the record's id is the permalink`() {
        val h = Harness()
        val name = h.seed("Hidden Gem")
        val result = h.engine.setVisibility(name, "UNLISTED")
        assertEquals(true, result["ok"])
        // Nothing is minted anymore — the id IS the share link.
        assertNull(h.dao.findByName(name)!!.shareToken)
        val id = h.dao.findByName(name)!!.id.toHexString()
        assertEquals("/share.html?s=$id", h.engine.shareLink(name)["shareUrl"])
        assertNotNull(h.engine.sharePayload(id))
        // With no PRIVATE state (2026-12-10), the permalink resolves from
        // creation; a REJECTED verdict is what gates the share page now.
        h.dao.update(name, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        assertNull(h.engine.sharePayload(id))
    }

    @Test
    fun `public to unlisted PRESERVES bindings and bookmarks — a verdict makes them inert by moderation`() {
        val h = Harness()
        val name = h.seed("Shared")
        h.engine.setVisibility(name, "PUBLIC")
        val doc = h.dao.findByName(name)!!
        h.dao.bindings.add(SlopBinding().apply { channel = "other"; slopId = doc.id.toHexString(); slopName = name })
        h.dao.bindings.add(SlopBinding().apply { channel = "third"; slopId = doc.id.toHexString(); slopName = name; bookmarked = true })
        // Owner unlists: PRESERVED (confirmed 2026-12-10 — the permalink still
        // resolves, so only list membership changes; nothing is withdrawn).
        val result = h.engine.setVisibility(name, "UNLISTED")
        assertEquals(true, result["ok"])
        assertEquals(2, h.dao.bindings.size)          // both survive
        // (The raw-dao bindings bypass the engine's count refresh; the
        // preservation is what this test asserts, not the live count.))
        // A platform verdict (reject) makes them inert — the moderation gates
        // the share page and the dispatch, not a visibility flip.
        h.engine.rejectPending(name, "not great")
        // (the bindings stay SAVED — a verdict makes them inert, it never deletes)
        assertEquals(2, h.dao.bindings.size)           // saved, never cleared by a verdict
    }

    @Test
    fun `the share link resolves the id permalink, canonical names, and legacy tokens - rotation is retired`() {
        val h = Harness()
        val unlisted = h.seed("Unlisted")
        h.engine.setVisibility(unlisted, "UNLISTED")
        val id = h.dao.findByName(unlisted)!!.id.toHexString()
        val public = h.seed("Public")
        h.engine.setVisibility(public, "PUBLIC")
        // Canonical name resolves only a PUBLIC slop.
        assertNotNull(h.engine.sharePayload(public))
        assertNull(h.engine.sharePayload(unlisted)) // unlisted is not discoverable by name
        // The id permalink resolves any non-private, non-hidden slop.
        assertNotNull(h.engine.sharePayload(id))
        assertNotNull(h.engine.sharePayload(h.dao.findByName(public)!!.id.toHexString()))
        assertNull(h.engine.sharePayload("63524f0b0000000000000000")) // a well-formed id that matches nothing
        assertNull(h.engine.sharePayload("no-such-name-token-or-id"))
        // A LEGACY token (the pre-revision shape) keeps resolving while visible —
        // a link that worked yesterday must never die.
        h.dao.update(unlisted, SlopPatch(shareToken = "legacytok1234567"))
        assertNotNull(h.engine.sharePayload("legacytok1234567"))
        // MODERATION gates every form of the link (the two-state ruling: no
        // private state) — a REJECTED verdict 404s the share page.
        h.dao.update(unlisted, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        assertNull(h.engine.sharePayload("legacytok1234567"))
        assertNull(h.engine.sharePayload(id))
        // And reinstating re-arms both forms of the permalink (unlisted).
        h.dao.update(unlisted, SlopPatch(moderation = Slop.MODERATION_APPROVED))
        h.engine.register(h.dao.findByName(unlisted)!!)
        assertNotNull(h.engine.sharePayload("legacytok1234567"))
        assertNotNull(h.engine.sharePayload(id))
    }

    @Test
    fun `the gallery ranks by the three windows and sorts by new and name`() {
        val h = Harness()
        val a = h.seed("Alpha")
        val b = h.seed("Beta")
        val c = h.seed("Gamma")
        listOf(a, b, c).forEach { h.engine.setVisibility(it, "PUBLIC") }
        fun counters(name: String, all: Long, d7: Long, d30: Long) {
            val d = h.dao.findByName(name)!!
            d.qualifiedPlays = all; d.qualifiedPlays7d = d7; d.qualifiedPlays30d = d30
        }
        counters(a, all = 100, d7 = 1, d30 = 2)   // the all-time classic
        counters(b, all = 50, d7 = 40, d30 = 45)  // hot this week
        counters(c, all = 80, d7 = 5, d30 = 70)   // hot this month
        // Deterministic publish order (the seeds land within the same millisecond).
        h.dao.findByName(a)!!.publishedAt = 100L
        h.dao.findByName(b)!!.publishedAt = 200L
        h.dao.findByName(c)!!.publishedAt = 300L
        // And distinct created timestamps (the seeds tie to the millisecond).
        h.dao.findByName(a)!!.timestamp = 1000L
        h.dao.findByName(b)!!.timestamp = 2000L
        h.dao.findByName(c)!!.timestamp = 3000L
        assertEquals(listOf(b, c, a), h.names(h.engine.publicGallery()))                       // popular7, the default
        assertEquals(listOf(b, c, a), h.names(h.engine.publicGallery(sort = "popular7")))
        assertEquals(listOf(c, b, a), h.names(h.engine.publicGallery(sort = "popular30")))
        assertEquals(listOf(a, c, b), h.names(h.engine.publicGallery(sort = "allTime")))
        assertEquals(listOf(a, c, b), h.names(h.engine.publicGallery(sort = "views")))         // views = the qualified tally
        assertEquals(listOf(c, b, a), h.names(h.engine.publicGallery(sort = "created")))       // created date, newest first
        assertEquals(listOf(a, b, c), h.names(h.engine.publicGallery(sort = "created", dir = "asc"))) // the arrow flips it
        assertEquals(listOf(a, b, c), h.names(h.engine.publicGallery(sort = "title")))          // title, A→Z
        assertEquals(listOf(c, b, a), h.names(h.engine.publicGallery(sort = "title", dir = "desc"))) // the arrow flips it
        assertEquals(listOf(a, c, b), h.names(h.engine.publicGallery(sort = "popular7", dir = "asc"))) // counts flip too
        // The legacy aliases keep their behavior.
        assertEquals(listOf(c, b, a), h.names(h.engine.publicGallery(sort = "new")))           // created desc
        assertEquals(listOf(a, b, c), h.names(h.engine.publicGallery(sort = "az")))            // title asc
    }

    @Test
    fun `the gallery filters by search, tags, moderation level and the NSFW toggle`() {
        val h = Harness()
        val cat = h.seed("Cat Piano", tags = listOf("music", "cats"))
        val dog = h.seed("Dog Trumpet", tags = listOf("music"))
        val rude = h.seed("Rude Noises", nsfw = true)
        listOf(cat, dog, rude).forEach { h.engine.setVisibility(it, "PUBLIC") }
        // NSFW is hidden by default and shown on request.
        assertEquals(2, (h.engine.publicGallery()["items"] as List<*>).size)
        assertEquals(3, (h.engine.publicGallery(nsfw = true)["items"] as List<*>).size)
        // Search covers title, author, and tags.
        assertEquals(listOf(cat), h.names(h.engine.publicGallery(q = "piano")))
        assertEquals(listOf(dog), h.names(h.engine.publicGallery(q = "dog")))
        assertEquals(2, (h.engine.publicGallery(q = "music")["items"] as List<*>).size)
        assertTrue(h.names(h.engine.publicGallery(q = "author2")).containsAll(listOf(dog))) // the meta author
        // Tag filter.
        assertEquals(listOf(cat), h.names(h.engine.publicGallery(tags = listOf("cats"))))
        // Moderation level (the seeded sources carry the default tier).
        val level = h.dao.findByName(cat)!!.metadata.moderationLevel
        assertEquals(2, (h.engine.publicGallery(moderationLevel = level)["items"] as List<*>).size)
        assertEquals(0, (h.engine.publicGallery(moderationLevel = "no-such-tier")["items"] as List<*>).size)
        // Private slops never appear.
        val priv = h.seed("Secret")
        assertEquals(0, (h.engine.publicGallery(q = "secret")["items"] as List<*>).size)
    }

    @Test
    fun `the gallery paginates with a stable cursor`() {
        val h = Harness()
        val names = (1..5).map { h.seed("Page $it") }
        names.forEach { h.engine.setVisibility(it, "PUBLIC") }
        val first = h.engine.publicGallery(sort = "az", limit = 2)
        assertEquals(2, (first["items"] as List<*>).size)
        assertEquals(2, first["nextCursor"])
        val second = h.engine.publicGallery(sort = "az", limit = 2, cursor = 2)
        assertEquals(2, (second["items"] as List<*>).size)
        assertEquals(4, second["nextCursor"])
        val third = h.engine.publicGallery(sort = "az", limit = 2, cursor = 4)
        assertEquals(1, (third["items"] as List<*>).size)
        assertNull(third["nextCursor"])
        assertEquals(5, first["total"])
    }

    @Test
    fun `the available and bookmarked scopes degrade to empty until bindings land`() {
        val h = Harness()
        val name = h.seed("Scope")
        h.engine.setVisibility(name, "PUBLIC")
        assertEquals(0, (h.engine.publicGallery(scope = "available")["items"] as List<*>).size)
        assertEquals(0, (h.engine.publicGallery(scope = "bookmarked")["items"] as List<*>).size)
        assertEquals(1, (h.engine.publicGallery(scope = "all")["items"] as List<*>).size)
    }

    @Test
    fun `public payloads never carry the source, a share token, or a trigger key`() {
        val h = Harness()
        val name = h.seed("No Leaks")
        h.dao.setTriggerKey(name, "trigger-secret")
        h.engine.setVisibility(name, "PUBLIC")
        val publicKeys = h.engine.publicCard(name)!!.keys
        assertFalse(publicKeys.any { it.contains("source", ignoreCase = true) })
        assertFalse(publicKeys.any { it.contains("token", ignoreCase = true) })
        assertFalse(publicKeys.any { it.contains("key", ignoreCase = true) })
        // A PUBLIC card exposes no token because there is none; the UNLISTED
        // share payload resolves by the record's ID (the permalink ruling,
        // 2026-12-10 — nothing is minted) and must not carry a token either.
        h.engine.setVisibility(name, "UNLISTED")
        val id = h.dao.findByName(name)!!.id.toHexString()
        assertNull(h.dao.findByName(name)!!.shareToken)
        val shareKeys = h.engine.sharePayload(id)!!.keys
        assertFalse(shareKeys.contains("shareToken"))
        assertTrue(shareKeys.contains("shareUrl")) // the link itself, never the credential
        assertEquals("/share.html?s=$id", h.engine.sharePayload(id)!!["shareUrl"])
        // The public card route answers 404 (null) for an unlisted slop.
        assertNull(h.engine.publicCard(name))
    }

    @Test
    fun `the deleted view - own hidden slops for the owner, all for a superuser, none for anyone else`() {
        val h = Harness()
        val pub = h.seed("Published")
        h.engine.setVisibility(pub, "PUBLIC")
        val mine = h.seed("MineHidden")
        h.engine.setVisibility(mine, "PUBLIC")
        h.dao.update(mine, SlopPatch(hidden = true))
        val theirs = h.seed("TheirsHidden", streamer = "someoneelse")
        h.engine.setVisibility(theirs, "PUBLIC")
        h.dao.update(theirs, SlopPatch(hidden = true))
        val unlisted = h.seed("UnlistedOne")
        h.engine.setVisibility(unlisted, "UNLISTED")

        // The default feed: the public slops only — hidden and unlisted stay out.
        assertEquals(listOf(pub), h.names(h.engine.publicGallery()))
        // The flag without a signed-in viewer is inert: anonymous sees nothing extra.
        assertEquals(listOf(pub), h.names(h.engine.publicGallery(includeDeleted = true)))

        // The owner's own deleted records merge back in (the 2026-12-11 ruling).
        val owner = ReactionActor(id = "u1", login = "savorysailor")
        assertEquals(setOf(pub, mine), h.names(h.engine.publicGallery(viewer = owner, includeDeleted = true)).toSet())
        // Another signed-in user never sees anyone else's hidden slops.
        val other = ReactionActor(id = "u2", login = "notsavory")
        assertEquals(listOf(pub), h.names(h.engine.publicGallery(viewer = other, includeDeleted = true)))
        // A SUPERUSER sees EVERY hidden slop (recoverable) — and can bring the
        // unlisted ones into the list too (the 2026-12-11 remark).
        val su = ReactionActor(id = "u3", login = "root", superuser = true)
        assertEquals(setOf(pub, mine, theirs), h.names(h.engine.publicGallery(viewer = su, includeDeleted = true)).toSet())
        assertEquals(setOf(pub, mine, theirs, unlisted), h.names(h.engine.publicGallery(viewer = su, includeDeleted = true, includeUnlisted = true)).toSet())
        // includeUnlisted is superuser-only: a normal viewer's list is unchanged.
        assertEquals(listOf(pub), h.names(h.engine.publicGallery(viewer = other, includeUnlisted = true)))
    }

    @Test
    fun `the consolidated views - the engine's library joins every feed, own rides the registry`() {
        val h = Harness()
        val pub = h.seed("Published")
        h.engine.setVisibility(pub, "PUBLIC")
        val pending = h.seed("PendingOwn", approved = false)
        val rejected = h.seed("RejectedOwn")
        h.dao.update(rejected, SlopPatch(moderation = Slop.MODERATION_REJECTED))
        val nsfwOwn = h.seed("NsfwOwn", nsfw = true)
        h.engine.setVisibility(nsfwOwn, "PUBLIC")
        val otherLogin = h.seed("SeededElsewhere", streamer = "someoneelse")
        h.engine.setVisibility(otherLogin, "PUBLIC")
        val otherLoginNsfw = h.seed("SeededNsfwElsewhere", streamer = "someoneelse", nsfw = true)
        h.engine.setVisibility(otherLoginNsfw, "PUBLIC")

        // Anonymous: no library merge — the plain public feed, NSFW gated,
        // own=false on every card.
        assertEquals(setOf(pub, otherLogin), h.names(h.engine.publicGallery()).toSet())
        val anon = h.engine.publicGallery()
        fun anonCardOf(n: String): Map<*, *> =
            (anon["items"] as List<*>).first { (it as Map<*, *>)["name"] == n } as Map<*, *>
        assertEquals(false, anonCardOf(pub)["own"])

        val me = "savorysailor"
        // All (the default scope): THE ENGINE'S LIBRARY — every non-hidden
        // local record whatever login seeded it, pending/rejected included —
        // joins the publics once each. This is the registry membership the
        // old My Slops rendered (2026-12-11: the login-keyed merge emptied
        // the page of seeded records; the registry is the library).
        val library = setOf(pub, otherLogin, otherLoginNsfw, pending, rejected, nsfwOwn)
        assertEquals(library, h.names(h.engine.publicGallery(channel = me)).toSet())
        // My Slops: the same library — this engine's records are the
        // operator's surface; there is no cross-tenant feed to exclude.
        assertEquals(library, h.names(h.engine.publicGallery(channel = me, scope = "mine")).toSet())
        // The NSFW gate exempts the library (glassed client-side, exactly as
        // the old registry view showed them).
        assertTrue(h.names(h.engine.publicGallery(channel = me)).contains(otherLoginNsfw))
        assertTrue(h.names(h.engine.publicGallery(channel = me)).contains(nsfwOwn))
        // `own` + the moderation state ride every library card for the
        // unified renderer — including records seeded under other logins.
        val all = h.engine.publicGallery(channel = me)
        fun cardOf(n: String): Map<*, *> =
            (all["items"] as List<*>).first { (it as Map<*, *>)["name"] == n } as Map<*, *>
        assertEquals(true, cardOf(pending)["own"])
        assertEquals(Slop.MODERATION_PENDING, cardOf(pending)["moderation"])
        assertEquals(true, cardOf(rejected)["own"])
        assertEquals(Slop.MODERATION_REJECTED, cardOf(rejected)["moderation"])
        assertEquals(true, cardOf(otherLogin)["own"])
        assertEquals(Slop.MODERATION_APPROVED, cardOf(otherLogin)["moderation"])
    }
}
