package music.tune.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AsisThemeCatalogTest {

    private val expected = listOf(
        "standard", "eclipse", "winter", "orbit", "akane",
        "sakura", "aquarium", "freeze", "kokou", "knights",
    )

    @Test
    fun `catalog order`() {
        assertEquals(expected, AsisThemes.all.map { it.id })
    }

    @Test
    fun `removed ids fall back to standard`() {
        assertSame(AsisThemes.all.first(), AsisThemes.find("aero"))
        assertSame(AsisThemes.all.first(), AsisThemes.find("lantern"))
    }

    @Test
    fun `selection is stable for every saved id`() {
        expected.forEach { id ->
            assertEquals(id, AsisThemes.find(id).id)
        }
    }

    @Test
    fun `eclipse keeps standard accent`() {
        val standard = AsisThemes.find(AsisThemes.STANDARD)
        assertEquals(standard.accent, AsisThemes.find("eclipse").accent)
    }
}
