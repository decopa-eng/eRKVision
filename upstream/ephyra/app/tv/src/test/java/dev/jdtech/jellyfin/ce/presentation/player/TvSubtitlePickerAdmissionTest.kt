package dev.jdtech.jellyfin.ce.presentation.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class TvSubtitlePickerAdmissionTest {
    private val googlePhoto = TvSubtitleHandler("com.google.android.photopicker", "com.android.photopicker.PhotopickerGetContentActivity")
    private val mediaPhoto = TvSubtitleHandler("com.google.android.providers.media.module", "com.android.providers.media.photopicker.PhotoPickerGetContentActivity")
    private val files = TvSubtitleHandler("example.files", "example.files.Picker")
    private val other = TvSubtitleHandler("example.other", "example.other.Picker")
    private val documentsStub = TvSubtitleHandler("com.android.tv.frameworkpackagestubs", "com.android.tv.frameworkpackagestubs.Stubs\$DocumentsStub")
    private val mediaStub = TvSubtitleHandler("com.android.tv.frameworkpackagestubs", ".Stubs\$MediaStub")

    @Test
    fun `observed five TV candidates admit only the real document handler`() {
        val candidates = listOf(googlePhoto, mediaPhoto, documentsStub, files, mediaStub)
        assertEquals(files, chooseTvSubtitleHandler(googlePhoto, candidates))
        assertEquals(files, chooseTvSubtitleHandler(documentsStub, candidates))
        assertEquals(files, chooseTvSubtitleHandler(mediaStub, candidates))
        assertNull(chooseTvSubtitleHandler(mediaStub, candidates.filterNot { it == files }))
        assertNull(chooseTvSubtitleHandler(documentsStub, listOf(documentsStub)))
        assertNull(chooseTvSubtitleHandler(mediaStub, listOf(mediaStub)))
        // Match exact component identity, not an arbitrary class-name suffix.
        val real = TvSubtitleHandler("example.files", "example.files.Stubs\$MediaStub")
        assertEquals(real, chooseTvSubtitleHandler(real, listOf(mediaStub, real)))
    }

    @Test
    fun `both observed photo handlers are excluded in favor of a queried file handler`() {
        val candidates = listOf(googlePhoto, mediaPhoto, files)
        assertEquals(files, chooseTvSubtitleHandler(googlePhoto, candidates))
        assertEquals(files, chooseTvSubtitleHandler(mediaPhoto, candidates))
    }

    @Test
    fun `eligible preferred component wins but unqueried preference is never launched`() {
        assertEquals(other, chooseTvSubtitleHandler(other, listOf(files, other)))
        assertEquals(files, chooseTvSubtitleHandler(other, listOf(googlePhoto, files)))
        assertEquals(files, chooseTvSubtitleHandler(null, listOf(files, other)))
    }

    @Test
    fun `photo only or empty candidate lists do not launch a picker`() {
        assertNull(chooseTvSubtitleHandler(googlePhoto, listOf(googlePhoto, mediaPhoto)))
        assertNull(chooseTvSubtitleHandler(files, emptyList()))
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
