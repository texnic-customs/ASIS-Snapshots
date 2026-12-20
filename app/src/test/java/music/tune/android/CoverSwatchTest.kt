package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.pow

class CoverSwatchTest {
    @Test fun missingArtworkRestoresTheSelectedTheme() {
        assertNull(CoverSwatch.mean(intArrayOf()))
        assertNull(CoverSwatch.mean(intArrayOf(0x000000, 0x00ffffff)))
    }

    @Test fun transparentPaddingDoesNotChangeTheColor() {
        val red = 0xffff0000.toInt()
        assertEquals(red, CoverSwatch.mean(intArrayOf(red, 0x0000ffff)))
        assertEquals(0xffaa0055.toInt(), CoverSwatch.mean(intArrayOf(red, 0x7f0000ff)))
        assertEquals(0xff555555.toInt(), CoverSwatch.mean(intArrayOf(red, 0xff00ff00.toInt(), 0xff0000ff.toInt())))
    }

    @Test fun darkButtonsAndLightThemeLabelsKeepContrast() {
        fun linear(value: Int): Double {
            val c = (value and 255) / 255.0
            return if (c <= .04045) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
        }
        fun luminance(value: Int) = .2126 * linear(value ushr 16) + .7152 * linear(value ushr 8) + .0722 * linear(value)
        for (r in 0..255 step 17) for (g in 0..255 step 17) for (b in 0..255 step 17) {
            val mean = (r shl 16) or (g shl 8) or b
            val onBlack = CoverSwatch.accent(mean, false)
            val onWhite = CoverSwatch.accent(mean, true)
            assertTrue((luminance(onBlack) + .05) / .05 >= 4.5)
            assertTrue(1.05 / (luminance(onWhite) + .05) >= 4.5)
        }
    }

    @Test fun trackCoverWinsAndBlankFallsBackToAlbum() {
        val song = Track("143970958", "Селебы из видео", album = Card(Kind.ALBUM, "38638490", "Альбом", cover = "album"))
        assertEquals("album", song.artworkUri)
        assertEquals("album", song.copy(cover = " ").artworkUri)
        assertEquals("custom", song.copy(cover = "custom").artworkUri)
    }
}
