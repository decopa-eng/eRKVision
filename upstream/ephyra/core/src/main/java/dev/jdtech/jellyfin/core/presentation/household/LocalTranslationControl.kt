package dev.jdtech.jellyfin.core.presentation.household

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.core.R
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

typealias TranslateLocalSubtitle = suspend (ExternalSubtitle,File,(Int,Int)->Unit)->ExternalSubtitle?

/** Explicit EN->TR consent. Add a separate track only after a complete successful result.
 * Leave playback paused after reloading. Original remains available in native track menu.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun LocalTranslationControl(player:Player,uri:Uri,source:ExternalSubtitle,root:File,
    translate:TranslateLocalSubtitle,canAccess:suspend()->Boolean) {
    if(source.mimeType!=MimeTypes.APPLICATION_SUBRIP)return
    val scope=rememberCoroutineScope()
    var open by remember(player,uri,source,root){mutableStateOf(false)}
    var busy by remember(player,uri,source,root){mutableStateOf(false)}
    var failed by remember(player,uri,source,root){mutableStateOf(false)}
    var result by remember(player,uri,source,root){mutableStateOf<ExternalSubtitle?>(null)}
    var capturedItem by remember(player,uri,source,root){mutableStateOf<MediaItem?>(null)}
    var added by remember(player,uri,source,root){mutableStateOf(false)}
    var job by remember(player,uri,source,root){mutableStateOf<Job?>(null)}
    val done=remember(player,uri,source,root){AtomicInteger(0)}
    val total=remember(player,uri,source,root){AtomicInteger(0)}
    var progress by remember(player,uri,source,root){mutableStateOf(0 to 0)}
    LaunchedEffect(player,uri,source,root,busy) {
        while(busy){progress=done.get() to total.get();delay(250)}
    }
    DisposableEffect(player,uri,source,root) {
        onDispose {job?.cancel()}
    }
    TextButton(onClick={open=true}){Text(stringResource(R.string.erk_translate_open))}
    if(!open)return
    AlertDialog(onDismissRequest={if(!busy)open=false},
        title={Text(stringResource(R.string.erk_translate_open))},
        text={Column {
            Text(stringResource(R.string.erk_translate_scope))
            if(busy)Text(stringResource(R.string.erk_translate_progress,progress.first,progress.second))
            if(failed)Text(stringResource(R.string.erk_translate_failed))
            if(added)Text(stringResource(R.string.erk_translate_added))
            if(!added && result!=null)TextButton(enabled=!busy,onClick={
                val translated=result ?: return@TextButton
                busy=true
                job=scope.launch {
                    try {
                        if(canAccess()) {
                            val item=requireNotNull(player.currentMediaItem)
                            require(localTranslationTargetMatches(capturedItem,item,uri,source))
                            val original=item.localConfiguration?.subtitleConfigurations.orEmpty()
                            val extra=MediaItem.SubtitleConfiguration.Builder(translated.uri)
                                .setMimeType(translated.mimeType).setId("erkvision-translated-tr")
                                .setLanguage("tr").setLabel("Türkçe (yerel AI)").build()
                            val replacement=item.buildUpon().setSubtitleConfigurations(original+extra).build()
                            val pos=player.currentPosition
                            player.pause()
                            player.setMediaItem(replacement,pos)
                            player.prepare()
                            added=true
                        }else failed=true
                    }catch(e:CancellationException){throw e}
                    catch(_:Exception){failed=true}
                    finally{busy=false}
                }
            }){Text(stringResource(R.string.erk_translate_add))}
            if(!added && result==null)TextButton(enabled=!busy,onClick={
                busy=true;failed=false;done.set(0);total.set(0)
                job=scope.launch {
                    try {
                        val item=requireNotNull(player.currentMediaItem)
                        require(canAccess() && localTranslationTargetMatches(item,player.currentMediaItem,uri,source))
                        player.pause()
                        val translated=translate(source,root){d,t->done.set(d);total.set(t)}
                        result=translated?.takeIf {
                            localTranslationTargetMatches(item,player.currentMediaItem,uri,source)
                        }
                        capturedItem=if(result!=null)item else null
                        failed=result==null
                    }catch(e:CancellationException){throw e}
                    catch(_:Exception){failed=true}
                    finally{busy=false}
                }
            }){Text(stringResource(R.string.erk_translate_start))}
            if(busy)TextButton(onClick={job?.cancel()}){Text(stringResource(R.string.erk_translate_cancel))}
        }},
        confirmButton={TextButton(enabled=!busy,onClick={open=false}){Text(stringResource(R.string.erk_tracks_done))}})
}

/** A translation result belongs to the captured local item and its original SRT, not a later selection. */
@OptIn(UnstableApi::class)
internal fun localTranslationTargetMatches(captured:MediaItem?,current:MediaItem?,uri:Uri,
    source:ExternalSubtitle):Boolean {
    if(captured==null || current==null || captured!=current)return false
    val config=current.localConfiguration?:return false
    if(config.uri!=uri || source.mimeType!=MimeTypes.APPLICATION_SUBRIP)return false
    val originals=config.subtitleConfigurations.filter{it.id=="erkvision-local-sidecar"}
    return originals.singleOrNull()?.let{it.uri==source.uri && it.mimeType==source.mimeType}==true &&
        config.subtitleConfigurations.none{it.id=="erkvision-translated-tr"}
}
