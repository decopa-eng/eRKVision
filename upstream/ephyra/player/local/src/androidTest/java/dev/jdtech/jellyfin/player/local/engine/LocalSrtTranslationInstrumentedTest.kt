package dev.jdtech.jellyfin.player.local.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.media3.common.MimeTypes
import android.net.Uri
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.local.domain.SafeSubtitleCues
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalSrtTranslationInstrumentedTest {
    @Test
    fun actualReusableEngineProducesSeparateTrackWithHostParity(): Unit = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val cases=JSONObject(instrumentation.context.assets.open("translation-fixture.json").bufferedReader().use{it.readText()}).getJSONArray("cases")
        val root=File(context.cacheDir,"erkvision-local-subtitles/ci-translation-${System.nanoTime()}")
        require(root.mkdirs())
        try {
            val cues=(0 until cases.length()).map{n->SafeSubtitleCues.Cue(n+1,1000L+n*4000,3500L+n*4000,cases.getJSONObject(n).getString("source"))}
            val text=SafeSubtitleCues.render(cues)
            val file=File(root,"original.srt").apply{writeText(text)}
            val progress=mutableListOf<Pair<Int,Int>>()
            val source=ExternalSubtitle("original","en",Uri.fromFile(file),MimeTypes.APPLICATION_SUBRIP)
            val result=requireNotNull(LocalSrtTranslation.translate(context,source,root){d,t->progress.add(d to t)})
            val translated=SafeSubtitleCues.parse(File(requireNotNull(result.uri.path)).readText())
            assertEquals(text,file.readText())
            assertEquals(cues.map{Triple(it.id,it.startMs,it.endMs)},translated.map{Triple(it.id,it.startMs,it.endMs)})
            assertEquals((0 until cases.length()).map{cases.getJSONObject(it).getString("translation")},translated.map{it.text})
            assertEquals((0..cases.length()).map{it to cases.length()},progress)
            assertEquals("tr",result.language)
            assertFalse(File(root,"translation-work").exists())
            assertFalse(File(root,"erkvision-translated-tr.pending").exists())
            android.util.Log.i("eRKVISION.Translation","PASS actual reusable translation preserves original and host parity")
        } finally {root.deleteRecursively()}
    }

    @Test
    fun rejectedTranslationPreservesUnownedFiles(): Unit = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("test requires qualified model assets",LocalSrtTranslation.available(context))
        val base=File(context.cacheDir,"erkvision-local-subtitles")
        val valid=File(base,"ci-rejected-${System.nanoTime()}")
        val invalid=File(context.cacheDir,"ci-outside-${System.nanoTime()}")
        require(valid.mkdirs() && invalid.mkdirs())
        try {
            for(root in listOf(valid,invalid)) {
                val original=File(root,"original.srt").apply{writeText("1\n00:00:01,000 --> 00:00:02,000\nHello.\n")}
                val work=File(root,"translation-work").apply{require(mkdir())}
                val marker=File(work,"owner-marker").apply{writeText("owned by another job")}
                val pending=File(root,"erkvision-translated-tr.pending").apply{writeText("existing pending")}
                val output=File(root,"erkvision-translated-tr.srt").apply{writeText("existing result")}
                val before=original.readBytes()
                val source=ExternalSubtitle("original","en",Uri.fromFile(original),MimeTypes.APPLICATION_SUBRIP)
                assertNull(LocalSrtTranslation.translate(context,source,root){_,_->fail("rejected job reported progress")})
                assertEquals("owned by another job",marker.readText())
                assertEquals("existing pending",pending.readText())
                assertEquals("existing result",output.readText())
                assertArrayEquals(before,original.readBytes())
                assertTrue(output.delete() && pending.delete())
                // A busy work directory alone must also survive rejected admission.
                assertNull(LocalSrtTranslation.translate(context,source,root){_,_->fail("busy job reported progress")})
                assertEquals("owned by another job",marker.readText())
                assertFalse(output.exists())
                assertFalse(pending.exists())
            }
            android.util.Log.i("eRKVISION.Translation","PASS rejected translation preserves foreign work and pending files")
        } finally {valid.deleteRecursively();invalid.deleteRecursively()}
    }


    @Test
    fun admittedCancellationCleansOnlyItsWorkspace(): Unit = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(LocalSrtTranslation.available(context))
        val root=File(context.cacheDir,"erkvision-local-subtitles/ci-cancel-${System.nanoTime()}")
        require(root.mkdirs())
        try {
            val original=File(root,"original.srt").apply{writeText("1\n00:00:01,000 --> 00:00:02,000\nHello.\n")}
            val other=File(root,"unrelated-marker").apply{writeText("keep")}
            val before=original.readBytes()
            val source=ExternalSubtitle("original","en",Uri.fromFile(original),MimeTypes.APPLICATION_SUBRIP)
            var reached=false
            try {
                LocalSrtTranslation.translate(context,source,root){done,total->
                    assertEquals(0,done)
                    assertEquals(1,total)
                    reached=true
                    throw kotlinx.coroutines.CancellationException("synthetic translation cancellation")
                }
                fail("cancellation was swallowed")
            } catch(e:kotlinx.coroutines.CancellationException) {
                assertEquals("synthetic translation cancellation",e.message)
            }
            assertTrue(reached)
            assertFalse(File(root,"translation-work").exists())
            assertFalse(File(root,"erkvision-translated-tr.pending").exists())
            assertFalse(File(root,"erkvision-translated-tr.srt").exists())
            assertArrayEquals(before,original.readBytes())
            assertEquals("keep",other.readText())
            android.util.Log.i("eRKVISION.Translation","PASS admitted cancellation cleans only its workspace")
        } finally {root.deleteRecursively()}
    }


    @Test
    fun cancellationPreservesPendingFileCreatedByAnotherActor(): Unit = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(LocalSrtTranslation.available(context))
        val root=File(context.cacheDir,"erkvision-local-subtitles/ci-foreign-pending-${System.nanoTime()}")
        require(root.mkdirs())
        try {
            val original=File(root,"original.srt").apply{writeText("1\n00:00:01,000 --> 00:00:02,000\nHello.\n")}
            val before=original.readBytes()
            val pending=File(root,"erkvision-translated-tr.pending")
            val source=ExternalSubtitle("original","en",Uri.fromFile(original),MimeTypes.APPLICATION_SUBRIP)
            var reached=false
            try {
                LocalSrtTranslation.translate(context,source,root){done,total->
                    assertEquals(0,done)
                    assertEquals(1,total)
                    require(pending.createNewFile())
                    pending.writeText("foreign pending")
                    reached=true
                    throw kotlinx.coroutines.CancellationException("synthetic pending collision cancellation")
                }
                fail("cancellation was swallowed")
            } catch(e:kotlinx.coroutines.CancellationException) {
                assertEquals("synthetic pending collision cancellation",e.message)
            }
            assertTrue(reached)
            assertEquals("foreign pending",pending.readText())
            assertFalse(File(root,"translation-work").exists())
            assertFalse(File(root,"erkvision-translated-tr.srt").exists())
            assertArrayEquals(before,original.readBytes())
            android.util.Log.i("eRKVISION.Translation","PASS cancellation preserves pending file created after admission")
        } finally {root.deleteRecursively()}
    }

}
