package dev.jdtech.jellyfin.core.presentation.household

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import kotlinx.coroutines.CancellationException
import org.junit.Test

class LocalAudioChoiceTest {
    @Test fun defaultNeverRequestsProcessing() {
        for (available in listOf(false,true)) for (subtitle in listOf(false,true)) {
            assertNull(localAudioChoiceForResult(null, available, subtitle))
        }
    }

    @Test fun explicitChoicesRequireAvailableStandaloneVideoRoute() {
        for (choice in LocalAudioChoice.entries) {
            assertEquals(choice, localAudioChoiceForResult(choice.name,true,false))
            assertThrows(IllegalArgumentException::class.java) { localAudioChoiceForResult(choice.name,false,false) }
            assertThrows(IllegalArgumentException::class.java) { localAudioChoiceForResult(choice.name,true,true) }
        }
    }

    @Test fun unknownRestoredChoiceIsRejectedNotSilentlyApplied() {
        for (name in listOf("", "OFF", "PRESERVE_OUTPUT", "night", "unknown")) {
            assertThrows(IllegalArgumentException::class.java) { localAudioChoiceForResult(name,true,false) }
        }
    }

    @Test fun overlappingPickerAndAuthorizationCannotReplacePendingIntent() {
        for (video in listOf(null,"p")) for (subtitle in listOf(null,"p"))
            for (checking in listOf(false,true)) {
                assertEquals(video == null && subtitle == null && !checking,
                    localPickerMayStart(video,subtitle,checking))
            }
    }

    @Test fun audioResultRequiresCurrentAccessibleProfileAndLocalRoute() {
        for (active in listOf(null,"p","other")) for (accessible in listOf(false,true))
            for (current in listOf(false,true)) {
                assertEquals(active == "p" && accessible && current,
                    localAudioResultAllowed("p",active,accessible,current))
            }
    }

    @Test fun previewRequiresRealVideoHandlerAndZipOnlyRequiresSecondHandler() {
        val handlers = listOf(
            Triple(null, null, false),
            Triple("com.android.tv.frameworkpackagestubs", ".Stubs\$DocumentsStub", false),
            Triple("com.android.documentsui", ".files.FilesActivity", true),
            Triple("example.vendor", ".Picker", true),
        )
        for ((vp, vc, videoAvailable) in handlers) for ((zp, zc, zipAvailable) in handlers)
            for (zip in listOf(false,true)) {
                assertEquals(videoAvailable && (!zip || zipAvailable),
                    localPreviewDocumentHandlersAvailable(vp,vc,zip,zp,zc))
            }
    }

    @Test fun processingObservationDoesNotConfuseRequestWithActualSamples() {
        for (value in listOf(null,false,true)) {
            assertEquals(LocalAudioObservation.NOT_REQUESTED, localAudioObservation(null,value))
        }
        for (choice in LocalAudioChoice.entries) {
            assertEquals(LocalAudioObservation.UNAVAILABLE, localAudioObservation(choice,null))
            assertEquals(LocalAudioObservation.NOT_OBSERVED, localAudioObservation(choice,false))
            assertEquals(LocalAudioObservation.OBSERVED, localAudioObservation(choice,true))
            assertEquals(LocalAudioObservation.NOT_OBSERVED, localAudioObservation(choice,false))
        }
    }

    @Test fun diagnosticDoesNotInvokeUnrequestedObservation() {
        var calls = 0
        assertEquals(LocalAudioObservation.NOT_REQUESTED,
            readLocalAudioObservation(null) { calls++; true })
        assertEquals(0, calls)
        for (choice in LocalAudioChoice.entries) {
            assertEquals(LocalAudioObservation.UNAVAILABLE, readLocalAudioObservation(choice, null))
            assertEquals(LocalAudioObservation.NOT_OBSERVED, readLocalAudioObservation(choice) { false })
            assertEquals(LocalAudioObservation.OBSERVED, readLocalAudioObservation(choice) { true })
        }
    }

    @Test fun failedDiagnosticIsUnavailableAndRecoveryIsNotSuppressed() {
        for (choice in LocalAudioChoice.entries) {
            assertEquals(LocalAudioObservation.UNAVAILABLE,
                readLocalAudioObservation(choice) { throw IllegalStateException("Released session") })
            assertEquals(LocalAudioObservation.OBSERVED, readLocalAudioObservation(choice) { true })
            assertEquals(LocalAudioObservation.UNAVAILABLE,
                readLocalAudioObservation(choice) { throw UnsupportedOperationException() })
            assertEquals(LocalAudioObservation.NOT_OBSERVED, readLocalAudioObservation(choice) { false })
        }
    }

    @Test fun diagnosticPreservesCancellationAndFatalErrors() {
        val cancelled = CancellationException("Cancelled")
        val fatal = AssertionError("Fatal")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            readLocalAudioObservation(LocalAudioChoice.NIGHT) { throw cancelled }
        })
        assertSame(fatal, assertThrows(AssertionError::class.java) {
            readLocalAudioObservation(LocalAudioChoice.NIGHT) { throw fatal }
        })
    }
}
