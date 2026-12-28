package dev.jdtech.jellyfin.ce.presentation.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class TvSubtitlePickerAdmissionTest {
    @Test
    fun `single pending request admits only the original playing item once`() {
        val picker = TvSubtitlePickerAdmission()
        assertFalse(picker.begin(null))
        assertFalse(picker.begin(""))
        assertTrue(picker.begin("first"))
        assertFalse(picker.begin("second"))
        assertEquals("content://subtitle/1", picker.finish("first", "content://subtitle/1"))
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
        assertEquals("content://subtitle/2", picker.finish("second", "content://subtitle/2"))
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
        assertEquals("content://subtitle/fresh", picker.finish("first", "content://subtitle/fresh"))
    }
}
