package dev.jdtech.jellyfin.player.local.engine.mpv

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class MpvLanguageOptionsTest {
    @Test
    fun `regional Turkish and English preferences use language not territory`() {
        for (turkish in listOf("tr", "tur", "tr-TR", "tr_TR")) {
            assertEquals(
                mapOf("alang" to "eng", "slang" to "tur"),
                mpvLanguageOptions(listOf("en-US"), listOf(turkish)),
            )
        }
    }

    @Test
    fun `language lists retain order and remove equivalent codes`() {
        assertEquals(
            mapOf("alang" to "nld,eng", "slang" to "tur,fra"),
            mpvLanguageOptions(listOf("dut", "nl-NL", "en"), listOf("tr-TR", "tur", "fre", "fr")),
        )
    }

    @Test
    fun `unset and undetermined languages do not override engine defaults`() {
        assertEquals(emptyMap(), mpvLanguageOptions(emptyList(), listOf("", "und", " und ")))
        assertEquals(mapOf("slang" to "tur"), mpvLanguageOptions(listOf("und"), listOf("tr")))
    }
}
