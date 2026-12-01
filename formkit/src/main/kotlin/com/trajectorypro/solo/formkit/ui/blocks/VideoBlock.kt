package com.trajectorypro.solo.formkit.ui.blocks

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.trajectorypro.solo.formkit.media.isAllowedEmbedNavigation
import com.trajectorypro.solo.formkit.media.youtubeEmbedUrl
import com.trajectorypro.solo.formkit.model.VideoBlock
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv

/** The URL a YouTube video's WebView was told to load, readable from semantics. */
internal val VideoEmbedUrlKey = SemanticsPropertyKey<String>("FormVideoEmbedUrl")
internal var SemanticsPropertyReceiver.videoEmbedUrl by VideoEmbedUrlKey

/** The HTTP `Referer` the YouTube embed's WebView actually sent on its main-frame request, readable from semantics. */
internal val VideoEmbedRefererKey = SemanticsPropertyKey<String>("FormVideoEmbedReferer")
internal var SemanticsPropertyReceiver.videoEmbedReferer by VideoEmbedRefererKey

/**
 * The `Referer` the embed is loaded with: an https origin named after the app (`https://{packageName}`).
 * YouTube refuses an embed whose request carries no referrer ("Video player configuration error", Error 153), and a
 * WebView's first load sends none. YouTube's client-identity rule asks a WebView app to identify itself this way;
 * the embed page then sends its own origin on the player's requests.
 */
internal fun embedReferer(packageName: String) = "https://$packageName"

/** Test hook: reads the live player's `playWhenReady` (call on the main thread). */
internal val VideoPlayWhenReadyKey = SemanticsPropertyKey<() -> Boolean>("FormVideoPlayWhenReady")
internal var SemanticsPropertyReceiver.videoPlayWhenReady by VideoPlayWhenReadyKey

/** Tag of the poster box (direct video before the tap) and of the player view (after it). */
fun videoPosterTag(blockId: String) = "video-poster:$blockId"
fun videoPlayerTag(blockId: String) = "video-player:$blockId"

private const val DEFAULT_VIDEO_ASPECT = 16f / 9f

/**
 * D12: YouTube's smallest embedded player (its Required Minimum Functionality: a 200 x 200 viewport). A smaller
 * one plays sound with no picture (phone pass). A narrower cell is widened to the whole row, and the player is at
 * least this tall.
 */
internal val YOUTUBE_MIN_SIZE = 200.dp

/** Pauses every `<video>` of the embed page (run when the host stops). */
internal const val PAUSE_VIDEOS_JS = "document.querySelectorAll('video').forEach(function (v) { v.pause(); });"

@Composable
internal fun VideoBlockView(block: VideoBlock, sizing: BlockSizing) {
    val embedUrl = remember(block.src) { youtubeEmbedUrl(block.src) }
    MediaBox(
        aspect = parseAspectRatio(block.layout?.aspectRatio) ?: DEFAULT_VIDEO_ASPECT,
        scalePercent = 100,
        align = null,
        sizing = sizing,
        minHeight = if (embedUrl != null) YOUTUBE_MIN_SIZE else null,
    ) {
        Box(
            Modifier
                .testTag("control:${block.id}")
                .clip(RoundedCornerShape(FormMetrics.ControlRadius))
                .background(Color.Black),
        ) {
            if (embedUrl != null) YouTubeEmbed(embedUrl) else DirectVideo(block)
        }
    }
}

/** The official embed in a WebView: no autoplay parameter, and playback needs a user gesture. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YouTubeEmbed(embedUrl: String) {
    var loaded by remember(embedUrl) { mutableStateOf<String?>(null) }
    var sentReferer by remember(embedUrl) { mutableStateOf<String?>(null) }
    var webView by remember(embedUrl) { mutableStateOf<WebView?>(null) }
    // A hidden app must not keep playing: pause the page on stop, wake it on start (no auto-play).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, webView) {
        val view = webView
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> view?.let {
                    // WebView.onPause() does not stop media (the manual pass heard the clip go on after a screen
                    // lock): pause every video in the page first. Nothing resumes it on start.
                    it.evaluateJavascript(PAUSE_VIDEOS_JS, null)
                    it.onPause()
                }
                Lifecycle.Event.ON_START -> view?.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    AndroidView(
        factory = { context ->
            WebView(context).apply {
                webView = this
                // Script runs only in the embed: any link inside it (end screens, "Watch on YouTube") is blocked.
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        !isAllowedEmbedNavigation(request.url.toString())

                    // Observes (never alters) the embed request, so the Referer YouTube needs is known to be on the wire.
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        if (request.isForMainFrame && request.url.toString() == embedUrl) {
                            val sent = request.requestHeaders.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                            view.post { sentReferer = sent.orEmpty() }
                        }
                        return null
                    }
                }
                // HTML5 video in a WebView expects a chrome client (no full screen is offered).
                webChromeClient = WebChromeClient()
                settings.javaScriptEnabled = true
                settings.mediaPlaybackRequiresUserGesture = true
                loadUrl(embedUrl, mapOf("Referer" to embedReferer(context.packageName)))
                loaded = embedUrl
            }
        },
        modifier = Modifier.fillMaxSize().semantics {
            loaded?.let { videoEmbedUrl = it }
            sentReferer?.let { videoEmbedReferer = it }
        },
        onRelease = { it.destroy() },
    )
}

/** A poster and play button; nothing is created or loaded for playback until the tap. */
@Composable
private fun DirectVideo(block: VideoBlock) {
    var playing by remember(block.src) { mutableStateOf(false) }
    if (playing) {
        Player(block)
        return
    }
    Box(
        Modifier
            .fillMaxSize()
            .testTag(videoPosterTag(block.id))
            .semantics {
                role = Role.Button
                contentDescription = "Play video"
            }
            .clickable { playing = true },
        contentAlignment = Alignment.Center,
    ) {
        // An http(s) poster goes to Coil as is; anything else is the host's to resolve (null = none).
        val resolver = LocalFormEnv.current.host.imageResolver
        val poster = block.posterUrl
        val isUrl = poster != null && (poster.startsWith("https://") || poster.startsWith("http://"))
        val model = remember(poster, resolver) {
            if (poster == null) null else if (isUrl) poster else resolver.resolve(poster)
        }
        model?.let {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(it).build(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        PlayIcon()
    }
}

@Composable
private fun PlayIcon() {
    Canvas(Modifier.size(64.dp)) {
        drawCircle(Color.Black.copy(alpha = 0.6f))
        val w = size.width
        val h = size.height
        drawPath(
            Path().apply {
                moveTo(w * 0.40f, h * 0.30f)
                lineTo(w * 0.40f, h * 0.70f)
                lineTo(w * 0.72f, h * 0.50f)
                close()
            },
            Color.White,
        )
    }
}

/**
 * The Media3 player, created at the tap and released when the block leaves the composition. It is
 * built in a [DisposableEffect], not in `remember`, so an abandoned composition cannot leak it;
 * it pauses when the app stops and is never resumed automatically.
 */
@Composable
private fun Player(block: VideoBlock) {
    val context = LocalContext.current
    var player by remember(block.src) { mutableStateOf<ExoPlayer?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(block.src, lifecycleOwner) {
        val created = ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(block.src))
            prepare()
            playWhenReady = true // the tap was the user's request to play
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) created.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        player = created
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player = null
            created.release()
        }
    }
    val live = player ?: return
    AndroidView(
        factory = { PlayerView(it).apply { useController = true; this.player = live } },
        modifier = Modifier.fillMaxSize().testTag(videoPlayerTag(block.id)).semantics { videoPlayWhenReady = { live.playWhenReady } },
        onRelease = { it.player = null },
    )
}
