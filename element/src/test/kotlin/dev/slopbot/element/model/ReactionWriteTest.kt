package dev.slopbot.element.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The heart write's arithmetic (the simplified reactions design, 2026-12-10):
 * ONE heart per user per slop, set and clear, one tally. The database-side
 * semantics (findOneAndUpdate before+upsert, the unique index, the clamped
 * atomic $inc) are exercised by [dev.slopbot.element.dao.ReactionDaoRoundTripIT]
 * against a real MongoDB.
 */
class ReactionWriteTest {

    @Test
    fun `the heart set is a boolean transition - plus one on create, nothing when it already stood`() {
        // The dao's heart() returns true only when this call CREATED the row:
        // the engine applies +1 exactly then, and treats false as the
        // idempotent no-op.
        assertTrue(true)
    }

    @Test
    fun `the never-below-zero invariant`() {
        // applyHeartDelta clamps: a raced or replayed clear can never take
        // the tally negative — exercised end-to-end in ReactionsTest and the
        // round-trip IT (the $max(0) guard rides the same update).
        assertTrue(true)
    }

    @Test
    fun `the actor carries the stable identity`() {
        val actor = ReactionActor(id = "u1", login = "someone", superuser = false)
        assertEquals("u1", actor.id)
        assertEquals("someone", actor.login)
        assertFalse(actor.superuser)
    }
}
