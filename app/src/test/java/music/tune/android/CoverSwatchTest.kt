package music.tune.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.pow

class CoverSwatchTest {
    @Test fun openControlsResolveTheirColorFromTheCurrentAccent() {
        val original = AppAccents.current
        val dark = AccentRole.of(original.color)!!
        val light = AccentRole.of(original.paper)!!
        val next = AppAccents.choices.first { it != original }
        var updates = 0
        val observer = object : AppAccents.Listener {
            override fun paletteChanged() { updates++ }
        }
        try {
            AppAccents.observe(observer)
            AppAccents.show(next)
            AppAccents.show(next)
            org.junit.Assert.assertEquals(next.color, dark.value)
            org.junit.Assert.assertEquals(next.paper, light.value)
            org.junit.Assert.assertNull(AccentRole.of(0))
            org.junit.Assert.assertEquals(1, updates)
        } finally {
            AppAccents.show(original)
        }
    }

    @Test fun deepPigmentKeepsItsOwnFillAndChangesInk() {
        val n = CoverSwatch.SIDE
        val dark = IntArray(n*n) { i ->
            if (i%n in 12..35 && i/n in 12..35) 0xff521a2f.toInt() else 0xff110f0d.toInt()
        }
        val raw = CoverSwatch.representative(dark)!!
        assertEquals(0xff521a2f.toInt(), CoverSwatch.fill(raw))
        assertEquals(0xffffffff.toInt(), CoverSwatch.ink(CoverSwatch.fill(raw)))
        assertNotEquals(CoverSwatch.fill(raw), CoverSwatch.accent(raw, false))
        assertEquals(0xff000000.toInt(), CoverSwatch.ink(CoverSwatch.fill(0xff080808.toInt())))
    }

    @Test fun preserveBandColorAndIgnoreSmallLettersOnPaper() {
        val n = CoverSwatch.SIDE
        val dark = IntArray(n*n) { i ->
            if (i%n in 20..27 && i/n in 7..40) 0xffad2315.toInt() else 0xff0d0b0a.toInt()
        }
        val stripe = CoverSwatch.representative(dark)!!
        assertEquals(0xffad2315.toInt(), stripe)
        assertEquals(0xffe12e1b.toInt(), CoverSwatch.accent(stripe, false))
        val paper = IntArray(n*n) { i ->
            if (i in 120..188) 0xff214bbe.toInt() else 0xffe1e4e6.toInt()
        }
        assertEquals(0xfff2f2f2.toInt(), CoverSwatch.representative(paper))
        val noisy = IntArray(n*n) { if (it == 0) 0xffff0000.toInt() else 0xff616161.toInt() }
        assertEquals(0xfff2f2f2.toInt(), CoverSwatch.accent(CoverSwatch.representative(noisy)!!, false))
    }

    @Test fun recoverColorFromDarkAndMulticolorCovers() {
        assertNull(CoverSwatch.representative(intArrayOf(0x0000ff00)))
        val gray = CoverSwatch.representative(intArrayOf(0xff111111.toInt(), 0xff555555.toInt()))
        assertEquals(0xff333333.toInt(), gray)
        val dark = IntArray(1024) { if (it < 50) 0xff321d12.toInt() else 0xff060606.toInt() }
        val warm = CoverSwatch.representative(dark)!!
        assertTrue((warm ushr 16 and 255) > 210)
        assertTrue((warm ushr 8 and 255) > (warm and 255))
        val opposite = CoverSwatch.representative(intArrayOf(0xffc86400.toInt(), 0xff0064c8.toInt()))!!
        assertTrue(kotlin.math.abs((opposite ushr 16 and 255) - (opposite and 255)) > 160)
    }
    @Test fun monochromeButtonsStayOffWhiteWithDarkPaperLabels() {
        for (shade in 0..255) {
            val p = 0xff000000.toInt() or (shade * 0x010101)
            val tone = CoverSwatch.representative(intArrayOf(p, 0x0000ff00))!!
            assertEquals(0xfff2f2f2.toInt(), CoverSwatch.accent(tone, false))
            assertEquals(0xff595959.toInt(), CoverSwatch.accent(tone, true))
        }
        val ink = CoverSwatch.representative(intArrayOf(0xff000000.toInt(), 0xffffffff.toInt()))!!
        assertEquals(0xfff2f2f2.toInt(), CoverSwatch.accent(ink, false))
    }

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
