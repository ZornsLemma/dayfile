package app.zornslemma.dayfile.data

import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

// Pins the fresh-registration schedule anchor (docs/BACKUP_V2_NOTES.md, "Schedule anchoring"):
// a registration aims at the next local 03:30, whose ~20 hours of headroom before the next
// midnight keeps the per-date backup filenames stable under WorkManager's run lateness. An
// enable landing exactly on the target anchors immediately; basic cases run on UTC so "local"
// is unambiguous, and the DST case pins that a spring-forward night changes nothing at 03:30.
class AutomatedBackupWorkerAnchorTest {

    private val utc = ZoneId.of("UTC")

    @Test
    fun `just before the target anchors the same morning`() {
        val now = ZonedDateTime.of(2026, 3, 1, 3, 29, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(60_000L, initialDelayMillisToNextAnchor(now, utc))
    }

    @Test
    fun `exactly at the target anchors immediately`() {
        val now = ZonedDateTime.of(2026, 3, 1, 3, 30, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(0L, initialDelayMillisToNextAnchor(now, utc))
    }

    @Test
    fun `just past the target anchors the next morning`() {
        val now = ZonedDateTime.of(2026, 3, 1, 3, 30, 0, 1_000_000, utc).toInstant().toEpochMilli()
        assertEquals(86_400_000L - 1, initialDelayMillisToNextAnchor(now, utc))
    }

    @Test
    fun `midday anchors the next morning`() {
        val now = ZonedDateTime.of(2026, 3, 1, 12, 0, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(
            Duration.ofHours(15).plusMinutes(30).toMillis(),
            initialDelayMillisToNextAnchor(now, utc),
        )
    }

    @Test
    fun `late evening anchors a few hours later`() {
        val now = ZonedDateTime.of(2026, 3, 1, 23, 0, 0, 0, utc).toInstant().toEpochMilli()
        assertEquals(
            Duration.ofHours(4).plusMinutes(30).toMillis(),
            initialDelayMillisToNextAnchor(now, utc),
        )
    }

    @Test
    fun `the anchor survives a spring-forward night`() {
        // America/New_York, 2026-03-08: local 02:00-03:00 does not exist (02:00 EST becomes
        // 03:00 EDT). 03:30 is on the far side of the gap, so the delay is the ordinary
        // elapsed difference across the transition.
        val newYork = ZoneId.of("America/New_York")
        val now = ZonedDateTime.of(2026, 3, 7, 22, 0, 0, 0, newYork).toInstant().toEpochMilli()
        assertEquals(
            Duration.ofHours(4).plusMinutes(30).toMillis(),
            initialDelayMillisToNextAnchor(now, newYork),
        )
    }
}
