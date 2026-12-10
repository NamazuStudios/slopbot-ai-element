package dev.slopbot.element.engine

import dev.slopbot.element.dao.SlopAssetDao
import dev.slopbot.element.dao.SlopHistoryDao
import dev.slopbot.element.model.Remark
import dev.slopbot.element.model.Slop
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.service.SlopEngine
import dev.slopbot.element.service.TestCommerce
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PromptForTest {

    private class NopAssetDao : SlopAssetDao {
        override fun list(tag: String?) = emptyList<dev.slopbot.element.model.SlopAsset>()
        override fun findByName(name: String) = null
        override fun findById(id: String) = null
        override fun put(asset: dev.slopbot.element.model.SlopAsset, bytes: ByteArray) = asset
        override fun replaceBytes(name: String, bytes: ByteArray) = null
        override fun readBytes(asset: dev.slopbot.element.model.SlopAsset): ByteArray? = null
        override fun setState(name: String, state: String) = null
        override fun delete(name: String) = false
    }
    private class NopHistoryDao : SlopHistoryDao {
        override fun record(modification: dev.slopbot.element.dao.SlopModification) = modification
        override fun list(name: String, limit: Int) = emptyList<dev.slopbot.element.dao.SlopModification>()
        override fun trim(name: String, cap: Int) {}
    }

    private fun engine() = SlopEngine(
        InMemorySlopDao(), InMemorySlopReactionDao(), NopAssetDao(), NopHistoryDao(), SlopEvents(),
        SlopConfig(TestCommerce.configProvider()),
        TestCommerce.provider(), TestCommerce.scopes(), TestCommerce.userDao,
    )

    private fun doc(name: String, vararg remarks: Remark): Slop {
        val d = Slop()
        d.name = name
        d.displayName = name
        d.moderation = Slop.MODERATION_APPROVED
        d.agentRemarks = remarks.toMutableList()
        return d
    }

    @Test
    fun `the brief remark shapes recover the prompt`() {
        val dao = InMemorySlopDao()
        val e = SlopEngine(
            dao, InMemorySlopReactionDao(), NopAssetDao(), NopHistoryDao(), SlopEvents(),
            SlopConfig(TestCommerce.configProvider()),
            TestCommerce.provider(), TestCommerce.scopes(), TestCommerce.userDao,
        )
        fun seeded(name: String, vararg remarks: Remark): Slop {
            val d = doc(name, *remarks)
            dao.put(d, "export const meta = { title: '$name' };", tags = emptyList(), streamerLogin = "savorysailor")
            e.register(d)
            return d
        }
        seeded("a.js", Remark(text = "took the reserved build slop-x (prompt: a capybara barista serves a flat white when someone subscribes; tier: anything).", kind = Remark.KIND_AGENT_BUILD))
        assertEquals("a capybara barista serves a flat white when someone subscribes", e.promptFor("a.js"))

        seeded("b.js", Remark(text = "Build prompt: 'elons cuck chair'.", kind = Remark.KIND_AGENT_BUILD))
        assertEquals("elons cuck chair", e.promptFor("b.js"))

        seeded("c.js", Remark(text = "Reserved build: read AGENTS.md and wrote this build directly; did not call builds.next.", kind = Remark.KIND_AGENT_BUILD))
        assertEquals(null, e.promptFor("c.js"))
    }
}
