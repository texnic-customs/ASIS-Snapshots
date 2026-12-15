package music.tune.android

import org.junit.Assert.*
import org.junit.Test

class PlayerCreditsTest {
    private fun artist(name: String, id: String) = Card(Kind.ARTIST, id, name)

    @Test fun shortLongBlankAndNewTrackHaveIndependentCredits() {
        val guests = (1..20).map { artist("Гость $it", it.toString()) }
        val owners = listOf(
            listOf(artist("A", "7")),
            listOf(artist("NEWLIGHTCHILD", "10213190")),
            guests,
            emptyList(),
            listOf(artist("  ", "19")),
            listOf(artist("Perry Wave", "8"))
        ).map(PlayerCredits::from)
        assertEquals("NEWLIGHTCHILD", owners[1].names)
        assertTrue(owners[2].names.endsWith("Гость 20"))
        assertEquals(guests, owners[2].destinations)
        assertTrue(owners[3].names.isEmpty())
        assertTrue(owners[4].destinations.isEmpty())
        assertEquals("Perry Wave", owners[5].names)
        assertEquals("8", owners[5].destinations.single().id)
    }

    @Test fun onlyTappableArtistsBecomeNavigationDestinations() {
        val missing = PlayerCredits.from(listOf(artist("Певец", "")))
        assertEquals("Певец", missing.names)
        assertTrue(missing.destinations.isEmpty())
        val multiple = PlayerCredits.from(listOf(
            artist("  First ", "5"), artist("Guest", ""), artist(" ", "7"), artist("Last", "91")
        ))
        assertEquals("First, Guest, Last", multiple.names)
        assertEquals(listOf("5", "91"), multiple.destinations.map { it.id })
    }

    @Test fun seekThumbAndPressedHaloStayInsideBothEdges() {
        // 810-pixel cover display with 44 px of padding at both sides.
        for ((width, inset) in listOf(722 to 24, 292 to 11, 560 to 22, 978 to 33)) {
            for (rtl in listOf(true, false)) {
                val first = seekCenter(width, inset, 0, 1000, rtl)
                val last = seekCenter(width, inset, 1000, 1000, rtl)
                assertEquals((if (rtl) width - inset else inset).toFloat(), first, .01f)
                assertEquals(width.toFloat(), first + last, .01f)
                assertEquals(width / 2f, seekCenter(width, inset, 500, 1000, rtl), .01f)
                for (tick in -10..1010) {
                    val x = seekCenter(width, inset, tick, 1000, rtl)
                    assertTrue(x >= inset && x <= width - inset)
                }
            }
        }
    }

    @Test fun seekCenterClampsDuringResizeAndUnknownDuration() {
        assertEquals(0f, seekCenter(0, 24, 800, 1000, false), .01f)
        assertEquals(9f, seekCenter(18, 24, 0, 1000, false), .01f)
        assertEquals(24f, seekCenter(722, 24, 0, 0, false), .01f)
    }
}
