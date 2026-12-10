package dev.slopbot.element.service

import dev.slopbot.element.dao.SlopAuditDao
import dev.slopbot.element.dao.SlopAuditor
import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.engine.InMemorySlopDao
import dev.slopbot.element.engine.InMemorySlopReactionDao
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopAudit
import dev.slopbot.element.model.SlopBinding
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Admin authority (the public-slops design, pass 5): SUPERUSER is comprehensive —
 * any slop's state, delete and restore (archived included), audited; the
 * share-page report files into the superuser queue.
 */
class AdminAuthorityTest {

    private class RecordingAuditDao : SlopAuditDao {
        val rows = mutableListOf<SlopAudit>()
        override fun record(audit: SlopAudit): SlopAudit { rows.add(audit); return audit }
        override fun list(limit: Int): List<SlopAudit> = rows.takeLast(limit)
    }

    private class Harness {
        val dao = InMemorySlopDao()
        val auditDao = RecordingAuditDao()
        val auditor = SlopAuditor(auditDao)
        val engine = SlopEngine(
            dao, InMemorySlopReactionDao(), SlopEngineTest.NoopAssetDao(), SlopEngineTest.RecordingHistoryDao(),
            SlopEvents(), SlopConfig(TestCommerce.configProvider()), TestCommerce.provider(), TestCommerce.scopes(), TestCommerce.userDao,
        )

        fun seed(title: String): String {
            val name = engine.createSlop(
                code = dev.slopbot.element.engine.validSlopSource(title = title, author = "author"),
                creator = dev.slopbot.element.model.Participant(id = "c", login = "chatter", displayName = "Chatter"),
                streamerLogin = "ownerchannel",
            )
            dao.update(name, SlopPatch(pending = false))
            engine.register(dao.findByName(name)!!)
            return name
        }
    }

    @Test
    fun `an admin deletes any slop — public or archived — and restores it unlisted`() {
        val h = Harness()
        val name = h.seed("Delete Me")
        h.engine.setVisibility(name, Slop.VISIBILITY_PUBLIC)
        h.dao.bindings.add(SlopBinding().apply { channel = "x"; slopId = h.dao.findByName(name)!!.id.toHexString(); slopName = name })
        // Admin delete: pulled from public, hidden, out of the registry.
        assertEquals(true, h.engine.adminDelete(name)["ok"])
        val doc = h.dao.findByName(name)!!
        assertTrue(doc.hidden)
        assertEquals(Slop.VISIBILITY_UNLISTED, doc.visibility)  // the two-state pull
        assertNull(h.engine.registryEntry(name))
        assertNull(h.engine.publicCard(name))
        assertNull(h.dao.findByName(name)!!.shareToken)
        // Deleting an already-deleted slop is idempotent, not an error.
        assertEquals(true, h.engine.adminDelete(name)["ok"])
        // Restore: back in the registry, PRIVATE — never silently re-published.
        assertEquals(true, h.engine.adminRestore(name)["ok"])
        val restored = h.dao.findByName(name)!!
        assertFalse(restored.hidden)
        assertEquals(Slop.VISIBILITY_UNLISTED, restored.visibility)  // the two-state ruling: no private to restore to
        assertEquals(Slop.VISIBILITY_UNLISTED, h.engine.registryEntry(name)!!.visibility)
        assertNull(h.engine.publicCard(name))
        assertEquals(false, h.engine.adminRestore("no-such")["ok"])
    }

    @Test
    fun `every admin action writes an audit row with actor and digest`() {
        val h = Harness()
        val name = h.seed("Audited")
        h.auditor.record(actor = "admin", actingAs = "ownerchannel", action = "admin-visibility", target = name, payload = mapOf("visibility" to "PUBLIC"))
        h.auditor.record(actor = "admin", actingAs = null, action = "admin-delete", target = name, payload = null)
        h.auditor.record(actor = "viewer1", actingAs = null, action = "report", target = name, payload = mapOf("reason" to "share-page report", "via" to "share-page"))
        val rows = h.auditDao.rows
        assertEquals(3, rows.size)
        assertEquals("admin-visibility", rows[0].action)
        assertEquals("ownerchannel", rows[0].actingAs)
        assertEquals(64, rows[0].payloadDigest!!.length) // sha-256 hex
        assertNull(rows[1].payloadDigest)
        // The superuser's report queue reads the report rows.
        val reports = h.auditDao.list().filter { it.action == "report" }
        assertEquals(1, reports.size)
        assertEquals("viewer1", reports.single().actor)
    }
}
