package com.spotifyclone.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())
    private var controllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null

    private val progressTicker = object : Runnable {
        override fun run() {
            val svc = PlaybackService.instance
            if (svc != null && svc.isPlaying()) {
                val posSec = svc.currentPositionMs() / 1000.0
                val durSec = svc.durationMs() / 1000.0
                evalJs("window.__onAndroidTime && window.__onAndroidTime($posSec, $durSec)")
            }
            mainHandler.postDelayed(this, 500)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val serviceIntent = Intent(this, PlaybackService::class.java)
        startService(serviceIntent)

        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({}, MoreExecutors.directExecutor())

        PlaybackService.onTrackEndedCallback = {
            mainHandler.post { evalJs("window.__onAndroidTrackEnded && window.__onAndroidTrackEnded()") }
        }
        PlaybackService.onAutoAdvancedCallback = { trackJson, queueJson, newIndex ->
            val tQuoted = JSONObject.quote(trackJson)
            val qQuoted = JSONObject.quote(queueJson)
            mainHandler.post {
                evalJs("window.__onAndroidAutoAdvanced && window.__onAndroidAutoAdvanced($tQuoted, $qQuoted, $newIndex)")
            }
        }
        PlaybackService.onStateChangedCallback = { isPlaying, isBuffering, posMs, durMs ->
            mainHandler.post {
                evalJs("window.__onAndroidPlayback && window.__onAndroidPlayback($isPlaying, $isBuffering, ${posMs / 1000.0}, ${durMs / 1000.0})")
            }
        }
        PlaybackService.onExternalNextPrevCallback = { dir ->
            mainHandler.post { evalJs("window.__onAndroidCommand && window.__onAndroidCommand('$dir')") }
        }

        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            clearCache(true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.textZoom = 100
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.allowFileAccess = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {}
            addJavascriptInterface(AndroidPlayerBridge(), "AndroidPlayer")
        }
        setContentView(webView)

        val app = application as SpotifyApp
        webView.loadUrl("http://127.0.0.1:${app.serverPort}/?v=103")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("window.__onAndroidBack ? window.__onAndroidBack() : false") { res ->
                    if (res != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        mainHandler.post(progressTicker)
    }

    private fun evalJs(script: String, callback: ((String) -> Unit)? = null) {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(script) { value -> callback?.invoke(value ?: "") }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(progressTicker)
        PlaybackService.onTrackEndedCallback = null
        PlaybackService.onAutoAdvancedCallback = null
        PlaybackService.onStateChangedCallback = null
        PlaybackService.onExternalNextPrevCallback = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        if (isFinishing && !isChangingConfigurations) {
            PlaybackService.instance?.stopPlaybackAndService()
        }
        super.onDestroy()
    }

    inner class AndroidPlayerBridge {
        @JavascriptInterface
        fun playTrack(trackJson: String, streamUrl: String) {
            val app = application as SpotifyApp
            val fullUrl = if (streamUrl.startsWith("http")) streamUrl else "http://127.0.0.1:${app.serverPort}$streamUrl"
            val obj = JSONObject(trackJson)
            mainHandler.post {
                PlaybackService.instance?.playStream(obj, fullUrl)
            }
        }

        @JavascriptInterface
        fun syncQueue(queueJson: String, currentIndex: Int, repeatMode: String, autoplay: Boolean, quality: String) {
            PlaybackService.instance?.syncQueue(queueJson, currentIndex, repeatMode, autoplay, quality)
        }

        @JavascriptInterface
        fun setPlaybackModes(repeatMode: String, autoplay: Boolean, quality: String) {
            PlaybackService.instance?.setPlaybackModes(repeatMode, autoplay, quality)
        }

        @JavascriptInterface
        fun setSleepOnTrackEnd(enabled: Boolean) {
            PlaybackService.instance?.setSleepOnTrackEnd(enabled)
        }

        @JavascriptInterface
        fun getPlaybackState(): String {
            return PlaybackService.instance?.getPlaybackSnapshot()?.toString() ?: "{}"
        }

        @JavascriptInterface
        fun togglePlayPause() {
            mainHandler.post { PlaybackService.instance?.togglePlayPause() }
        }

        @JavascriptInterface
        fun pausePlayback() {
            mainHandler.post { PlaybackService.instance?.pausePlayback() }
        }

        @JavascriptInterface
        fun seekTo(seconds: Double) {
            mainHandler.post { PlaybackService.instance?.seekToMs((seconds * 1000.0).toLong()) }
        }

        @JavascriptInterface
        fun setVolume(volume: Double) {
            mainHandler.post { PlaybackService.instance?.setVolume(volume.toFloat()) }
        }

        @JavascriptInterface
        fun setSpeed(speed: Double) {
            mainHandler.post { PlaybackService.instance?.setSpeed(speed.toFloat()) }
        }

        @JavascriptInterface
        fun applyEqualizer(enabled: Boolean, bandsJson: String) {
            val arr = runCatching { JSONArray(bandsJson) }.getOrDefault(JSONArray())
            val list = List(arr.length()) { arr.optDouble(it, 0.0) }
            mainHandler.post { PlaybackService.instance?.applyEqualizer(enabled, list) }
        }
    }
}
