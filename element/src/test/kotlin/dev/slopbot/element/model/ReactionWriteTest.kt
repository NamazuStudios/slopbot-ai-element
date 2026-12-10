package dev.slopbot.element.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reaction write's arithmetic (the slop-reactions design, GREENLIT
 * 2026-12-10): the emote parse at the route boundary, the delta derived from
 * the cast's returned previous emote, and the tally's derived total and
 * leading-emote rule. The database-side semantics (findAndModify upsert,
 * unique index, atomic $inc) are exercised by [dev.slopbot.element.dao.ReactionDaoRoundTripIT]
 * against a real MongoDB.
 */
class ReactionWriteTest {

    @Test
    fun `the emote parse is case-insensitive and rejects everything else`() {
        assertEquals(SlopReaction.EMOTE_LIKE, SlopReaction.parse("like"))
        assertEquals(SlopReaction.EMOTE_LIKE, SlopReaction.parse(" LIKE "))
        assertEquals(SlopReaction.EMOTE_LAUGH, SlopReaction.parse("Laugh"))
        assertEquals(SlopReaction.EMOTE_LOVE, SlopReaction.parse("LOVE"))
        assertNull(SlopReaction.parse("hate"))
        assertNull(SlopReaction.parse(""))
        assertNull(SlopReaction.parse(null))
    }

    @Test
    fun `the wire form is lowercase`() {
        assertEquals("laugh", SlopReaction.wire(SlopReaction.EMOTE_LAUGH))
        assertNull(SlopReaction.wire(null))
    }

    @Test
    fun `a new cast increments exactly one emote`() {
        val delta = ReactionDelta.of(SlopReaction.EMOTE_LAUGH)
        assertFalse(delta.none)
        assertEquals(0, delta.like)
        assertEquals(1, delta.laugh)
        assertEquals(0, delta.love)
    }

    @Test
    fun `a switch moves one count from the old emote to the new`() {
        val delta = ReactionDelta.switch(SlopReaction.EMOTE_LIKE, SlopReaction.EMOTE_LOVE)
        assertEquals(-1, delta.like)
        assertEquals(0, delta.laugh)
        assertEquals(1, delta.love)
    }

    @Test
    fun `a clear removes exactly the removed emote`() {
        val delta = ReactionDelta.ofRemoval(SlopReaction.EMOTE_LOVE)
        assertEquals(-1, delta.love)
        assertEquals(0, delta.like)
        assertEquals(0, delta.laugh)
    }

    @Test
    fun `the idempotent re-cast is a no-op transition`() {
        // previous == new emote → nothing moves; the dao write is skipped.
        val delta = ReactionDelta.switch(SlopReaction.EMOTE_LAUGH, SlopReaction.EMOTE_LAUGH)
        assertTrue(delta.none)
        assertTrue(ReactionDelta(0, 0, 0).none)
    }

    @Test
    fun `the tally total is derived and the leading emote breaks ties like then laugh then love`() {
        val tally = ReactionTally(like = 2, laugh = 5, love = 5)
        assertEquals(12, tally.total)
        // laugh and love tie at 5 — laugh wins (Like → Laugh → Love order).
        assertEquals(SlopReaction.EMOTE_LAUGH, tally.leading())
        assertEquals(5, tally.countOf(SlopReaction.EMOTE_LAUGH))
        assertEquals(SlopReaction.EMOTE_LIKE, ReactionTally(like = 1).leading())
        assertEquals(SlopReaction.EMOTE_LOVE, ReactionTally(love = 1).leading())
        assertEquals(SlopReaction.EMOTE_LIKE, ReactionTally().leading())
    }
}
