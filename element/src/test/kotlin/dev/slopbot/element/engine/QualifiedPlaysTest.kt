package dev.slopbot.element.engine

import dev.slopbot.element.model.SlopPlay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The qualified-play matrix (the public-slops design, Acceptance item 1): every
 * play path's credited/uncredited outcome, with the recorded reason — pure,
 * no engine or store.
 */
class QualifiedPlaysTest {

    private fun credit(
        actor: String? = "viewer",
        streamer: String? = "savorysailor",
        broadcaster: Boolean = false,
        synthetic: Boolean = false,
        live: Boolean = true,
        deduped: Boolean = false,
    ) = QualifiedPlays.evaluate(actor, streamer, broadcaster, synthetic, live, deduped)

    @Test
    fun `a chat users live presented play credits`() {
        val d = credit()
        assertTrue(d.qualified)
        assertNull(d.reason)
    }

    @Test
    fun `mods count — they are chat users`() {
        assertTrue(QualifiedPlays.evaluate("amod", "savorysailor", broadcaster = false, synthetic = false, live = true, deduped = false).qualified)
    }

    @Test
    fun `the streamer of the playing channel never counts — by login`() {
        assertEquals(SlopPlay.REASON_STREAMER, credit(actor = "savorysailor").reason)
        // case-insensitive: the same login in another case
        assertEquals(SlopPlay.REASON_STREAMER, credit(actor = "SavorySailor").reason)
    }

    @Test
    fun `the broadcaster flag never counts`() {
        assertEquals(SlopPlay.REASON_STREAMER, credit(broadcaster = true).reason)
    }

    @Test
    fun `a manual play with no actor never credits`() {
        assertEquals(SlopPlay.REASON_MANUAL, credit(actor = null).reason)
        assertEquals(SlopPlay.REASON_MANUAL, credit(actor = "  ").reason)
    }

    @Test
    fun `a synthetic dispatch or trigger test never credits`() {
        assertEquals(SlopPlay.REASON_SYNTHETIC, credit(synthetic = true).reason)
    }

    @Test
    fun `an offline play never credits`() {
        assertEquals(SlopPlay.REASON_OFFLINE, credit(live = false).reason)
    }

    @Test
    fun `a repeat inside the window never re-credits`() {
        assertEquals(SlopPlay.REASON_DEDUPED, credit(deduped = true).reason)
    }

    @Test
    fun `the rules run in a fixed order — one reason per play`() {
        // A synthetic streamer play offline is unattributable first (no actor → manual),
        // then synthetic outranks streamer, which outranks offline, which outranks dedupe.
        assertEquals(SlopPlay.REASON_MANUAL, credit(actor = null, synthetic = true, live = false, deduped = true).reason)
        assertEquals(SlopPlay.REASON_SYNTHETIC, credit(actor = "savorysailor", broadcaster = true, synthetic = true, live = false, deduped = true).reason)
        assertEquals(SlopPlay.REASON_STREAMER, credit(actor = "savorysailor", live = false, deduped = true).reason)
        assertEquals(SlopPlay.REASON_OFFLINE, credit(live = false, deduped = true).reason)
    }

    @Test
    fun `the window is the designers ten minutes`() {
        assertEquals(10 * 60 * 1000L, QualifiedPlays.DEFAULT_WINDOW_MS)
    }

    @Test
    fun `the rollup day is a UTC calendar date`() {
        // 2026-12-10T00:30Z is the 10th; 2026-12-10T23:30Z is still the 10th.
        assertEquals("2026-12-10", QualifiedPlays.dayOf(java.time.Instant.parse("2026-12-10T00:30:00Z").toEpochMilli()))
        assertEquals("2026-12-10", QualifiedPlays.dayOf(java.time.Instant.parse("2026-12-10T23:30:00Z").toEpochMilli()))
    }

    @Test
    fun `a missing channel still credits a chat user`() {
        // No channel context (a legacy record without a streamer participant):
        // the actor check has nothing to compare against, so a live chat play credits.
        assertTrue(credit(streamer = null).qualified)
        assertFalse(credit(streamer = null, live = false).qualified)
    }
}
