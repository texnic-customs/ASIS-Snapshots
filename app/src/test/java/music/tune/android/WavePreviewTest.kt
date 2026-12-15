package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class WavePreviewTest {
    @Test fun previewAvoidsLongIntrosAndClipsAtEndOfShortRecordings() {
        assertEquals(PreviewSpan(60_000, 75_000), PreviewSpan.forDuration(180_000))
        assertEquals(PreviewSpan(0, 15_000), PreviewSpan.forDuration(0))
        assertEquals(PreviewSpan(0, 12_345), PreviewSpan.forDuration(12_345))
        assertEquals(PreviewSpan(2_000, 17_000), PreviewSpan.forDuration(17_000))
        for (duration in 1L..500_000L step 257) {
            val span = PreviewSpan.forDuration(duration)
            assertTrue(span.start >= 0 && span.end <= duration)
            assertEquals(minOf(duration,15_000L), span.end - span.start)
        }
    }
}
