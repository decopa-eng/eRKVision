package dev.jdtech.jellyfin.ce.presentation.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class TvSubtitlePickerAdmissionTest {
    @Test
    fun `working document picker takes precedence without probing alternative`() {
        assertEquals(TvSubtitlePickerRoute.OPEN_DOCUMENT, chooseTvSubtitlePicker(true) {
            error("Unnecessary alternative picker query")
        })
    }

    @Test
    fun `temporary content picker is used only when available and document picker is not`() {
        assertEquals(TvSubtitlePickerRoute.GET_CONTENT, chooseTvSubtitlePicker(false) { true })
        assertNull(chooseTvSubtitlePicker(false) { false })
    }

    @Test
    fun `non content or missing authority result is rejected and reservation released`() {
        val picker = TvSubtitlePickerAdmission()
        for (invalid in listOf("file:///sdcard/a.srt", "https://example.org/a.srt", "content:///a.srt", "content://", "content://?x=1")) {
            assertTrue(picker.begin("first", true))
            assertNull(picker.finish("first", invalid))
        }
        assertTrue(picker.begin("first", true))
        assertEquals(TvSubtitlePickerAdmission.Pick("content://documents/a.srt", true),
            picker.finish("first", "content://documents/a.srt"))
    }

    @Test
    fun `single pending request admits only the original playing item once`() {
        val picker = TvSubtitlePickerAdmission()
        assertFalse(picker.begin(null))
        assertFalse(picker.begin(""))
        assertTrue(picker.begin("first"))
        assertFalse(picker.begin("second"))
        assertEquals(TvSubtitlePickerAdmission.Pick("content://subtitle/1", false), picker.finish("first", "content://subtitle/1"))
        assertNull(picker.finish("first", "content://subtitle/1"))
    }

    @Test
    fun `cancel or changed playing item discards result and permits another request`() {
        val picker = TvSubtitlePickerAdmission()
        assertTrue(picker.begin("first"))
        assertNull(picker.finish("second", "content://subtitle/1"))
        assertTrue(picker.begin("second"))
        assertNull(picker.finish("second", null))
        assertTrue(picker.begin("second"))
        assertEquals(TvSubtitlePickerAdmission.Pick("content://subtitle/2", false), picker.finish("second", "content://subtitle/2"))
    }

    @Test
    fun `new screen does not accept a result from a previous screen`() {
        val old = TvSubtitlePickerAdmission()
        assertTrue(old.begin("first"))
        val recreated = TvSubtitlePickerAdmission()
        assertNull(recreated.finish("first", "content://subtitle/1"))
        assertTrue(recreated.begin("first"))
    }
    @Test
    fun `transition invalidates pending request even when the original item returns`() {
        val picker = TvSubtitlePickerAdmission()
        assertTrue(picker.begin("first"))
        picker.invalidate()
        picker.invalidate()
        assertFalse(picker.begin("first"))
        assertNull(picker.finish("first", "content://subtitle/stale"))
        assertTrue(picker.begin("first"))
        assertEquals(TvSubtitlePickerAdmission.Pick("content://subtitle/fresh", false), picker.finish("first", "content://subtitle/fresh"))
    }

    @Test
    fun `explicit encoding belongs to one admitted picker request`() {
        val picker = TvSubtitlePickerAdmission()
        assertTrue(picker.begin("first", true))
        assertFalse(picker.begin("first", false))
        assertEquals(TvSubtitlePickerAdmission.Pick("content://old", true), picker.finish("first", "content://old"))
        assertTrue(picker.begin("first", true))
        picker.invalidate()
        assertNull(picker.finish("first", "content://stale"))
        assertTrue(picker.begin("first", true))
        assertNull(picker.finish("first", null))
        assertTrue(picker.begin("first"))
        assertEquals(TvSubtitlePickerAdmission.Pick("content://normal", false), picker.finish("first", "content://normal"))
    }
}
