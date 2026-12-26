package dev.jdtech.jellyfin.player.local.engine

import android.content.Context
import android.net.Uri
import androidx.media3.common.MimeTypes
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.local.domain.SafeSubtitleCues
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.json.JSONObject
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import kotlinx.coroutines.*

/** Experimental offline EN->TR. Original plain SRT is never overwritten. */
internal object NativeSentencePiece {
    init { System.loadLibrary("erkvision_sentencepiece_test") }
    external fun encode(path: String,text: ByteArray): Array<ByteArray>
    external fun decode(path: String,pieces: Array<ByteArray>): ByteArray
}

internal object LocalSrtTranslation {
    private const val ASSET="erkvision/translation"
    private const val MAX_SRT=2*1024*1024
    private const val MAX_CUES=2000
    private val fingerprints=mapOf(
        "model.tflite" to "6bab379f1f20f8ba927a1494603dcaca25e1882d5f83c2efecfb71060d7ac723",
        "source.spm" to "fe55e84b94d17b424eafba19d1e4815a90b23cd52138b9cdb1072d1b65c9795c",
        "vocab.json" to "5ad08bcc77230030648df7079b1523db693030fb9a206d83effbc66f2944f268",
        "config.json" to "480c811721f0a0dca0aa632ceb566570f06c46d15ad9bbdfcbec58af4734aef0",
    )

    fun available(context: Context): Boolean = try {
        // First preview is limited to tested 64-bit JNI builds.
        android.os.Process.is64Bit() && context.assets.list(ASSET)?.toSet()?.containsAll(fingerprints.keys)==true
    } catch(_:Exception) {false}

    private fun bounded(file: File,limit: Int): ByteArray {
        require(file.length() in 1L..limit.toLong())
        return file.inputStream().use { input ->
            val out=java.io.ByteArrayOutputStream()
            val chunk=ByteArray(8192)
            while(true) {
                val n=input.read(chunk)
                if(n==-1) break
                require(n>0 && out.size()+n<=limit)
                out.write(chunk,0,n)
            }
            out.toByteArray()
        }
    }

    private fun copyAsset(context: Context,name: String,folder: File): File {
        val file=File(folder,name)
        val max=if(name=="model.tflite") 20144264 else 4*1024*1024
        val digest=MessageDigest.getInstance("SHA-256")
        context.assets.open("$ASSET/$name").use {input ->
            file.outputStream().use {output ->
                val chunk=ByteArray(65536)
                var size=0
                while(true) {
                    val n=input.read(chunk)
                    if(n==-1) break
                    require(n>0 && size+n<=max)
                    size+=n
                    digest.update(chunk,0,n)
                    output.write(chunk,0,n)
                }
                require(size>0)
            }
        }
        require(digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}==fingerprints.getValue(name))
        return file
    }

    suspend fun translate(context: Context,source: ExternalSubtitle,root: File,
        progress: (Int,Int)->Unit): ExternalSubtitle? = withContext(Dispatchers.IO) {
        if(!available(context)||source.uri.scheme!="file"||source.mimeType!=MimeTypes.APPLICATION_SUBRIP)
            return@withContext null
        val work=File(root,"translation-work")
        val output=File(root,"erkvision-translated-tr.srt")
        val pending=File(root,"erkvision-translated-tr.pending")
        var ownsWork=false
        var ownsPending=false
        try {
            val allowed=File(context.cacheDir,"erkvision-local-subtitles").canonicalFile
            val session=root.canonicalFile
            val original=File(requireNotNull(source.uri.path)).canonicalFile
            require(session.parentFile==allowed && original.parentFile==session && original.isFile &&
                original!=output.canonicalFile && !work.exists() && !output.exists() && !pending.exists())
            val originalBytes=bounded(original,MAX_SRT)
            val cues=SafeSubtitleCues.parse(originalBytes.decodeToString(throwOnInvalidSequence=true))
            require(cues.size in 1..MAX_CUES)
            // mkdir is the exclusive admission for cooperating jobs in this session.
            ownsWork=work.mkdir()
            require(ownsWork)
            // A previous owner may have published between our first check and mkdir.
            require(!output.exists() && !pending.exists())
            currentCoroutineContext().ensureActive()
            withTimeoutOrNull(20*60*1000L) {
                val model=copyAsset(context,"model.tflite",work)
                val spm=copyAsset(context,"source.spm",work)
                val vocab=JSONObject(copyAsset(context,"vocab.json",work).readText())
                val cfg=JSONObject(copyAsset(context,"config.json",work).readText())
                val enc=vocab.keys().asSequence().associateWith{vocab.getInt(it)}
                val dec=enc.entries.associate{it.value to it.key}
                require(enc.size==dec.size && enc.size in 1..250000)
                val eos=cfg.getInt("eos_token_id")
                val bos=cfg.getInt("decoder_start_token_id")
                val unk=enc.getValue("<unk>")
                val pad=cfg.getInt("pad_token_id")
                val translated=ArrayList<SafeSubtitleCues.Translation>(cues.size)
                Interpreter(model,Interpreter.Options().setNumThreads(1)).use { interpreter ->
                    val sessionEngine=Greedy(interpreter,eos,bos,unk,pad,dec.keys)
                    progress(0,cues.size)
                    for(cue in cues) {
                        currentCoroutineContext().ensureActive()
                        val ids=NativeSentencePiece.encode(spm.absolutePath,cue.text.encodeToByteArray())
                            .map{requireNotNull(enc[it.decodeToString(throwOnInvalidSequence=true)])}+eos
                        val tokens=sessionEngine.translate(ids.toIntArray())
                        val pieces=tokens.dropLast(1).map{dec.getValue(it).encodeToByteArray()}.toTypedArray()
                        val text=NativeSentencePiece.decode(spm.absolutePath,pieces)
                            .decodeToString(throwOnInvalidSequence=true).trim()
                        translated+=SafeSubtitleCues.Translation(cue.id,text)
                        progress(translated.size,cues.size)
                    }
                }
                val result=SafeSubtitleCues.translate(cues,translated)
                val bytes=SafeSubtitleCues.render(result).encodeToByteArray()
                require(bytes.size in 1..MAX_SRT && bounded(original,MAX_SRT).contentEquals(originalBytes))
                currentCoroutineContext().ensureActive()
                ownsPending=pending.createNewFile()
                require(ownsPending)
                pending.writeBytes(bytes)
                currentCoroutineContext().ensureActive()
                require(!output.exists() && pending.renameTo(output))
                ownsPending=false
                ExternalSubtitle("Türkçe","tr",Uri.fromFile(output),MimeTypes.APPLICATION_SUBRIP)
            }
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) {null}
        catch(_:LinkageError) {null}
        finally {
            if(ownsPending)pending.delete()
            if(ownsWork)work.deleteRecursively()
        }
    }

    /** Reuse all large buffers for the entire bounded translation job. */
    private class Greedy(private val i: Interpreter,private val eos:Int,private val bos:Int,
        private val unk:Int,private val pad:Int,private val vocab:Set<Int>) {
        private fun input(s:String,n:String)=i.getInputTensorFromSignature(n,s)
        private fun output(s:String,n:String)=i.getOutputTensorFromSignature(n,s)
        private fun buffer(t:Tensor):ByteBuffer {
            require(t.numBytes() in 1..64*1024*1024)
            return ByteBuffer.allocateDirect(t.numBytes()).order(ByteOrder.nativeOrder())
        }
        private val seq=input("encode","input_ids").numElements()
        private val keys=i.getSignatureInputs("prefill").filter{it.contains("kv_cache")}
        init {
            require(i.signatureKeys.toSet().containsAll(setOf("encode","prefill","decode")))
            require(seq in 1..1024 && keys.isNotEmpty() && i.getSignatureInputs("decode").toSet().containsAll(keys))
            require(keys.sumOf{input("prefill",it).numBytes().toLong()}<=128L*1024*1024)
        }
        private val encInputs=i.getSignatureInputs("encode").associateWith{buffer(input("encode",it))}
        private val hidden=buffer(output("encode","output_0"))
        private val mask=FloatArray(seq)
        private val positions=IntArray(seq){it}
        private val padded=IntArray(seq)
        private val sets=listOf(keys.associateWith{buffer(input("prefill",it))},keys.associateWith{buffer(output("prefill",it))})
        private val sigs=listOf("prefill","decode")
        private val small=sigs.associateWith{s->listOf("decoder_input_ids","decoder_input_pos","pad_mask").associateWith{buffer(input(s,it))}}
        private val logits=sigs.associateWith{buffer(output(it,"logits"))}
        private val tokenArray=IntArray(1)
        private fun ints(t:Tensor,b:ByteBuffer,v:IntArray):ByteBuffer {
            require(t.dataType()==DataType.INT32 && v.size==t.numElements())
            b.rewind();b.asIntBuffer().put(v);return b
        }
        private fun floats(t:Tensor,b:ByteBuffer,v:FloatArray):ByteBuffer {
            require(t.dataType()==DataType.FLOAT32 && v.size==t.numElements())
            b.rewind();b.asFloatBuffer().put(v);return b
        }
        private fun zero(b:ByteBuffer) {
            b.rewind()
            val longs=b.asLongBuffer()
            while(longs.hasRemaining()) longs.put(0L)
            for(n in b.capacity()/8*8 until b.capacity()) b.put(n,0)
            b.rewind()
        }
        suspend fun translate(source:IntArray):List<Int> {
            require(source.size in 1..minOf(seq,128)&&source.last()==eos&&unk !in source)
            padded.fill(0);source.copyInto(padded)
            mask.fill(-1e9f);mask.fill(0f,0,source.size)
            i.runSignature(mapOf(
                "input_ids" to ints(input("encode","input_ids"),encInputs.getValue("input_ids"),padded),
                "input_pos" to ints(input("encode","input_pos"),encInputs.getValue("input_pos"),positions),
                "pad_mask" to floats(input("encode","pad_mask"),encInputs.getValue("pad_mask"),mask)),
                mutableMapOf<String,Any>("output_0" to hidden.apply{rewind()}),"encode")
            sets.forEach{it.values.forEach(::zero)}
            var token=bos
            val generated=mutableListOf<Int>()
            for(step in 0 until 64) {
                currentCoroutineContext().ensureActive()
                val s=if(step==0)"prefill" else "decode"
                val bufs=small.getValue(s)
                tokenArray[0]=token
                val tokenBuffer=ints(input(s,"decoder_input_ids"),bufs.getValue("decoder_input_ids"),tokenArray)
                tokenArray[0]=step
                val positionBuffer=ints(input(s,"decoder_input_pos"),bufs.getValue("decoder_input_pos"),tokenArray)
                val ins=mutableMapOf<String,Any>("decoder_input_ids" to tokenBuffer,"decoder_input_pos" to positionBuffer,
                    "encoder_hidden_states" to hidden.apply{rewind()},
                    "pad_mask" to floats(input(s,"pad_mask"),bufs.getValue("pad_mask"),mask))
                val outs=mutableMapOf<String,Any>()
                for(k in keys) {
                    val from=sets[step%2].getValue(k);val to=sets[1-step%2].getValue(k)
                    require(from.capacity()==input(s,k).numBytes()&&to.capacity()==output(s,k).numBytes())
                    ins[k]=from.apply{rewind()};outs[k]=to.apply{rewind()}
                }
                val scores=logits.getValue(s)
                require(output(s,"logits").dataType()==DataType.FLOAT32)
                outs["logits"]=scores.apply{rewind()}
                i.runSignature(ins,outs,s)
                val values=scores.apply{rewind()}.asFloatBuffer()
                var best=Float.NEGATIVE_INFINITY;var index=-1
                for(n in 0 until values.remaining()) {
                    val v=values.get(n);require(v.isFinite())
                    if(v>best){best=v;index=n}
                }
                require(index in vocab && index!=unk && (index==eos || index!=pad))
                token=index;generated+=token
                if(token==eos){require(generated.size>1);return generated}
            }
            error("Translation has no bounded EOS")
        }
    }
}
