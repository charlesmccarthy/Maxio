package com.nuvio.tv.ui.components

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import kotlinx.coroutines.delay
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView

/** Prefix of a trailer "link" that names a YouTube video to play in YouTube's own player. */
const val YOUTUBE_EMBED_PREFIX = "ytembed:"

fun youtubeEmbedVideoId(trailerUrl: String?): String? =
    trailerUrl?.takeIf { it.startsWith(YOUTUBE_EMBED_PREFIX) }?.removePrefix(YOUTUBE_EMBED_PREFIX)?.takeIf { it.isNotBlank() }

private const val TAG = "YouTubeEmbedTrailer"
private const val YT_STATE_ENDED = 0
private const val YT_STATE_PLAYING = 1
// Shown as soon as the video plays. YouTube's title strip is visible for the first few
// seconds; hiding it would mean holding the picture back for about 2.5 s.
private const val REVEAL_DELAY_MS = 0L
private const val START_TIMEOUT_MS = 15_000L
// How long a released trailer stays paused, ready to be carried on by the next screen.
private const val CONTINUE_WINDOW_MS = 4_000L
private const val CONTINUE_REVEAL_MS = 250L

/**
 * The one embedded YouTube player the app keeps. Opening and closing web views makes
 * Android start a new browser process each time, which takes many seconds on TV hardware,
 * so a single web view lives for the whole session and is moved to whichever screen is
 * showing a trailer.
 */
private object YouTubeEmbedHost {
    interface Listener {
        fun onPlaying()
        fun onEnded()
        /** YouTube refused to play this video in an embedded player. */
        fun onFailed()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var pageLoaded = false
    private var owner: Any? = null
    private var listener: Listener? = null
    private var currentVideoId: String? = null

    // The video the web player still holds. When a screen lets go of the player it is only
    // paused at first, so the next screen can carry on with the same trailer from the same
    // moment (a card's trailer continuing on the details page) instead of starting over.
    private var loadedVideoId: String? = null
    private val finishStop = Runnable {
        loadedVideoId = null
        webView?.let { view ->
            view.evaluateJavascript("stopTrailer();", null)
            view.onPause()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun play(
        container: FrameLayout,
        newOwner: Any,
        videoId: String,
        startSeconds: Int,
        muted: Boolean,
        newListener: Listener
    ) {
        val safeId = videoId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        mainHandler.removeCallbacks(finishStop)
        val continuing = pageLoaded && loadedVideoId == safeId
        loadedVideoId = safeId
        owner = newOwner
        listener = newListener
        currentVideoId = safeId

        val view = webView ?: WebView(container.context.applicationContext).apply {
            setBackgroundColor(Color.BLACK)
            // The page behind keeps the remote; this view must never take focus.
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge, "MaxioTrailer")
            webView = this
        }

        (view.parent as? ViewGroup)?.takeIf { it !== container }?.removeView(view)
        if (view.parent == null) {
            container.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        view.onResume()

        if (!pageLoaded) {
            pageLoaded = true
            // The player needs a real https origin to identify the embedding app.
            view.loadDataWithBaseURL(
                "https://${container.context.packageName}",
                embedHtml(safeId, muted, startSeconds),
                "text/html",
                "utf-8",
                null
            )
        } else if (continuing) {
            com.nuvio.tv.data.trailer.TrailerDiagnostics.report(safeId, "YouTube player continuing where it left off")
            view.evaluateJavascript("resumeTrailer(${if (muted) 1 else 0});", null)
            // Already playing, so the player sends no new "playing" event of its own.
            mainHandler.postDelayed({ if (listener === newListener) newListener.onPlaying() }, CONTINUE_REVEAL_MS)
        } else {
            view.evaluateJavascript("loadTrailer('$safeId', $startSeconds, ${if (muted) 1 else 0});", null)
        }
    }

    /** Stops the video and lets go of the player, if [oldOwner] still has it. */
    fun release(oldOwner: Any) {
        if (owner !== oldOwner) return
        owner = null
        listener = null
        currentVideoId = null
        webView?.let { view ->
            view.evaluateJavascript("pauseTrailer();", null)
            (view.parent as? ViewGroup)?.removeView(view)
        }
        mainHandler.removeCallbacks(finishStop)
        mainHandler.postDelayed(finishStop, CONTINUE_WINDOW_MS)
    }

    private object Bridge {
        @JavascriptInterface
        fun onState(state: Int, videoId: String?) {
            mainHandler.post {
                // A late event from the previous trailer must not affect the current one.
                if (videoId != null && videoId != currentVideoId) return@post
                when (state) {
                    YT_STATE_PLAYING -> listener?.onPlaying()
                    YT_STATE_ENDED -> listener?.onEnded()
                }
            }
        }

        @JavascriptInterface
        fun onError(code: Int) {
            // 101/150: the uploader does not allow playback outside YouTube.
            Log.w(TAG, "Embedded player error $code for a trailer")
            com.nuvio.tv.data.trailer.TrailerDiagnostics.report(
                currentVideoId,
                "YouTube player ERROR $code" + when (code) {
                    2 -> " (bad video id)"
                    5 -> " (cannot play in this player)"
                    100 -> " (video removed or private)"
                    101, 150 -> " (owner does not allow embedding)"
                    153 -> " (player not identified to YouTube)"
                    else -> ""
                }
            )
            mainHandler.post { listener?.onFailed() }
        }
    }
}

/**
 * Plays a trailer in YouTube's official embedded player. Used when YouTube refuses to hand
 * out a direct video link: its own player still works. It stays hidden until the video is
 * really playing, never takes key focus, and reports the end of the video like the direct
 * player does.
 */
@Composable
fun YouTubeEmbedTrailer(
    videoId: String,
    isPlaying: Boolean,
    onEnded: () -> Unit,
    onFirstFrameRendered: () -> Unit,
    muted: Boolean,
    startSeconds: Int,
    zoom: Float,
    modifier: Modifier,
    enter: EnterTransition,
    exit: ExitTransition
) {
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
    var revealed by remember { mutableStateOf(false) }
    val alpha by animateFloatAsState(
        targetValue = if (isPlaying && revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 400),
        label = "youtubeEmbedAlpha"
    )

    AnimatedVisibility(visible = isPlaying, enter = enter, exit = exit) {
        val owner = remember { Any() }
        val mainHandler = remember { Handler(Looper.getMainLooper()) }
        var container by remember { mutableStateOf<FrameLayout?>(null) }

        LaunchedEffect(videoId, container) {
            val target = container ?: return@LaunchedEffect
            mainHandler.removeCallbacksAndMessages(null)
            // Hide whatever was showing until the new trailer is actually playing.
            revealed = false
            var started = false
            com.nuvio.tv.data.trailer.TrailerDiagnostics.report(videoId, "YouTube player loading")
            YouTubeEmbedHost.play(
                container = target,
                newOwner = owner,
                videoId = videoId,
                startSeconds = startSeconds,
                muted = muted,
                newListener = object : YouTubeEmbedHost.Listener {
                    override fun onPlaying() {
                        if (!started) com.nuvio.tv.data.trailer.TrailerDiagnostics.report(videoId, "YouTube player playing")
                        started = true
                        if (!revealed) {
                            mainHandler.postDelayed({
                                revealed = true
                                currentOnFirstFrame()
                            }, REVEAL_DELAY_MS)
                        }
                    }

                    override fun onEnded() = currentOnEnded()

                    // Hand the screen back to the artwork rather than leave it black.
                    override fun onFailed() = currentOnEnded()
                }
            )
            // A player that never starts must not leave the page waiting on a black screen.
            delay(START_TIMEOUT_MS)
            if (!started) {
                Log.w(TAG, "Embedded player did not start in time; giving up on this trailer")
                com.nuvio.tv.data.trailer.TrailerDiagnostics.report(
                    videoId, "YouTube player FAILED: did not start in ${START_TIMEOUT_MS / 1000}s. Trailer dropped"
                )
                currentOnEnded()
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                mainHandler.removeCallbacksAndMessages(null)
                YouTubeEmbedHost.release(owner)
            }
        }

        AndroidView(
            factory = { context -> FrameLayout(context).also { container = it } },
            modifier = modifier
                .clipToBounds()
                .graphicsLayer {
                    this.alpha = alpha
                    scaleX = zoom
                    scaleY = zoom
                }
        )
    }
}

private fun embedHtml(videoId: String, muted: Boolean, startSeconds: Int): String {
    val mute = if (muted) 1 else 0
    return """
        <!DOCTYPE html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#p{width:100%;height:100%}</style>
        </head>
        <body>
        <div id="p"></div>
        <script src="https://www.youtube.com/iframe_api"></script>
        <script>
        var player = null, ready = false, pending = null;
        function currentId() {
          try { return player.getVideoData().video_id; } catch (err) { return null; }
        }
        function loadTrailer(id, start, mute) {
          if (!ready) { pending = [id, start, mute]; return; }
          if (mute) { player.mute(); } else { player.unMute(); }
          player.loadVideoById({ videoId: id, startSeconds: start });
        }
        function pauseTrailer() {
          pending = null;
          try { player.pauseVideo(); } catch (err) {}
        }
        function resumeTrailer(mute) {
          try {
            if (mute) { player.mute(); } else { player.unMute(); }
            player.playVideo();
          } catch (err) {}
        }
        function stopTrailer() {
          pending = null;
          try { player.stopVideo(); } catch (err) {}
        }
        function onYouTubeIframeAPIReady() {
          player = new YT.Player('p', {
            width: '100%', height: '100%', videoId: '$videoId',
            playerVars: { autoplay: 1, controls: 0, disablekb: 1, fs: 0, iv_load_policy: 3,
                          modestbranding: 1, playsinline: 1, rel: 0, start: $startSeconds, mute: $mute },
            events: {
              onReady: function(e) {
                if ($mute) { e.target.mute(); }
                // Captions are not wanted over a background trailer.
                try { e.target.unloadModule('captions'); e.target.unloadModule('cc'); } catch (err) {}
                ready = true;
                if (pending) { var p = pending; pending = null; loadTrailer(p[0], p[1], p[2]); }
                else { e.target.playVideo(); }
              },
              onStateChange: function(e) {
                // Captions come back with every new video, so they are switched off each
                // time one starts playing.
                if (e.data === 1) {
                  try { player.unloadModule('captions'); player.unloadModule('cc'); } catch (err) {}
                  try { player.setOption('captions', 'track', {}); } catch (err) {}
                }
                MaxioTrailer.onState(e.data, currentId());
              },
              onError: function(e) { MaxioTrailer.onError(e.data); }
            }
          });
        }
        </script>
        </body>
        </html>
    """.trimIndent()
}
