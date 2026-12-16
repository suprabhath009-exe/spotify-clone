package com.spotifyclone.app

import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private var equalizer: Equalizer? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val queueLock = Any()
    private val isAdvancing = AtomicBoolean(false)

    private val nativeQueue = mutableListOf<JSONObject>()
    @Volatile private var nativeQueueIndex: Int = -1
    @Volatile private var currentTrackJson: JSONObject? = null
    @Volatile private var repeatMode: String = "off"
    @Volatile private var autoplayEnabled: Boolean = true
    @Volatile private var audioQuality: String = "high"
    @Volatile private var sleepOnTrackEnd: Boolean = false
    @Volatile private var lastHasLoaded: Boolean = false
    @Volatile private var lastIsPlaying: Boolean = false
    @Volatile private var lastIsBuffering: Boolean = false
    @Volatile private var lastPosMs: Long = 0L
    @Volatile private var lastDurMs: Long = 0L
    private var retryCountForCurrent: Int = 0

    companion object {
        var instance: PlaybackService? = null
            private set
        var onTrackEndedCallback: (() -> Unit)? = null
        var onAutoAdvancedCallback: ((String, String, Int) -> Unit)? = null
        var onStateChangedCallback: ((Boolean, Boolean, Long, Long) -> Unit)? = null
        var onExternalNextPrevCallback: ((String) -> Unit)? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val app = application as SpotifyApp

        val httpFactory = OkHttpDataSource.Factory(app.ytEngine.httpClient)
        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)
        val cacheFactory = CacheDataSource.Factory()
            .setCache(app.mediaCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 500, 1_500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    handleTrackEnded()
                }
                notifyUi()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                notifyUi()
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlayerError()
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                initEqualizer(audioSessionId)
            }
        })

        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(pendingIntent)
            .setCallback(object : MediaSession.Callback {
                override fun onPlayerCommandRequest(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    playerCommand: Int
                ): Int {
                    if (playerCommand == Player.COMMAND_SEEK_TO_NEXT || playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
                        advanceToNextNatively(isAutoEnd = false)
                    } else if (playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
                        if (currentPositionMs() > 3000L) {
                            seekToMs(0L)
                        } else {
                            stepPrevNatively()
                        }
                    }
                    return super.onPlayerCommandRequest(session, controller, playerCommand)
                }
            })
            .build()
    }

    private fun handleTrackEnded() {
        if (sleepOnTrackEnd) {
            sleepOnTrackEnd = false
            onTrackEndedCallback?.invoke()
            notifyUi()
            return
        }
        if (repeatMode == "one" && currentTrackJson != null) {
            player.seekTo(0L)
            player.play()
            notifyUi()
            return
        }
        advanceToNextNatively(isAutoEnd = true)
    }

    private fun handlePlayerError() {
        val track = currentTrackJson ?: return
        val vid = track.optString("video_id")
        if (vid.isEmpty()) return
        val app = application as SpotifyApp
        if (retryCountForCurrent < 1) {
            retryCountForCurrent += 1
            bgExecutor.execute {
                app.ytEngine.invalidateStream(vid)
                val url = "http://127.0.0.1:${app.serverPort}/api/stream/$vid?quality=$audioQuality"
                mainHandler.post {
                    if (currentTrackJson?.optString("video_id") == vid) {
                        playStreamInternal(track, url, resetRetry = false)
                    }
                }
            }
        } else if (autoplayEnabled) {
            advanceToNextNatively(isAutoEnd = false)
        }
    }

    fun advanceToNextNatively(isAutoEnd: Boolean) {
        if (!isAdvancing.compareAndSet(false, true)) return
        val app = application as SpotifyApp
        val finishedTrack = currentTrackJson
        val finishedVid = finishedTrack?.optString("video_id").orEmpty()

        bgExecutor.execute {
            try {
                if (finishedTrack != null && finishedVid.isNotEmpty()) {
                    val sig = if (isAutoEnd) "complete" else "skip"
                    runCatching { app.db.recordLearningSignal(finishedTrack, sig, "") }
                }

                var nextTrack: JSONObject? = null
                var newIndex = -1
                var queueSnapshot = "[]"

                synchronized(queueLock) {
                    if (nativeQueueIndex + 1 < nativeQueue.size) {
                        nativeQueueIndex += 1
                        newIndex = nativeQueueIndex
                        nextTrack = nativeQueue[nativeQueueIndex]
                    } else if (repeatMode == "all" && nativeQueue.isNotEmpty()) {
                        nativeQueueIndex = 0
                        newIndex = 0
                        nextTrack = nativeQueue[0]
                    }
                }

                if (nextTrack == null && autoplayEnabled && finishedVid.isNotEmpty()) {
                    val smart = runCatching { app.ytEngine.getSmartNextTracks(finishedVid, app.db, 20) }
                        .getOrDefault(JSONArray())
                    synchronized(queueLock) {
                        val seen = nativeQueue.map { it.optString("video_id") }.toMutableSet()
                        if (finishedVid.isNotEmpty()) seen.add(finishedVid)
                        val added = mutableListOf<JSONObject>()
                        for (i in 0 until smart.length()) {
                            val cand = smart.optJSONObject(i) ?: continue
                            val cvid = cand.optString("video_id")
                            if (cvid.isNotEmpty() && !seen.contains(cvid)) {
                                seen.add(cvid)
                                added.add(cand)
                            }
                        }
                        if (added.isNotEmpty()) {
                            val startIdx = nativeQueue.size
                            nativeQueue.addAll(added)
                            nativeQueueIndex = startIdx
                            newIndex = startIdx
                            nextTrack = nativeQueue[startIdx]
                        }
                    }
                }

                val chosen = nextTrack
                if (chosen == null) {
                    mainHandler.post {
                        onTrackEndedCallback?.invoke()
                        notifyUi()
                    }
                    return@execute
                }

                val nextVid = chosen.optString("video_id")
                runCatching { app.db.recordPlay(chosen, "radio", finishedVid) }
                runCatching { app.db.recordLearningSignal(chosen, "play", finishedVid) }
                runCatching { app.ytEngine.extractStreamInfo(nextVid, audioQuality, false) }

                // Pre-warm the track after next in background
                val afterNext = synchronized(queueLock) {
                    queueSnapshot = JSONArray(nativeQueue).toString()
                    nativeQueue.getOrNull(newIndex + 1)?.optString("video_id").orEmpty()
                }
                if (afterNext.isNotEmpty()) {
                    runCatching { app.ytEngine.extractStreamInfo(afterNext, audioQuality, false) }
                }

                val streamUrl = "http://127.0.0.1:${app.serverPort}/api/stream/$nextVid?quality=$audioQuality"
                mainHandler.post {
                    playStreamInternal(chosen, streamUrl, resetRetry = true)
                    onAutoAdvancedCallback?.invoke(chosen.toString(), queueSnapshot, newIndex)
                }
            } finally {
                isAdvancing.set(false)
            }
        }
    }

    private fun stepPrevNatively() {
        val app = application as SpotifyApp
        var prevTrack: JSONObject? = null
        var newIndex = -1
        var queueSnapshot = "[]"
        synchronized(queueLock) {
            if (nativeQueueIndex > 0) {
                nativeQueueIndex -= 1
                newIndex = nativeQueueIndex
                prevTrack = nativeQueue[nativeQueueIndex]
                queueSnapshot = JSONArray(nativeQueue).toString()
            }
        }
        val chosen = prevTrack
        if (chosen == null) {
            seekToMs(0L)
            return
        }
        val vid = chosen.optString("video_id")
        val streamUrl = "http://127.0.0.1:${app.serverPort}/api/stream/$vid?quality=$audioQuality"
        playStreamInternal(chosen, streamUrl, resetRetry = true)
        onAutoAdvancedCallback?.invoke(chosen.toString(), queueSnapshot, newIndex)
    }

    private fun initEqualizer(sessionId: Int) {
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        runCatching {
            equalizer?.release()
            equalizer = Equalizer(0, sessionId)
        }
    }

    fun applyEqualizer(enabled: Boolean, bandsDb: List<Double>) {
        val eq = equalizer ?: return
        runCatching {
            eq.enabled = enabled
            if (!enabled) return
            val numBands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val minMb = range[0].toInt()
            val maxMb = range[1].toInt()
            for (b in 0 until numBands) {
                val srcIdx = ((b.toFloat() / numBands) * bandsDb.size).toInt().coerceIn(0, bandsDb.size - 1)
                val mb = (bandsDb[srcIdx] * 100.0).toInt().coerceIn(minMb, maxMb)
                eq.setBandLevel(b.toShort(), mb.toShort())
            }
        }
    }

    fun playStream(trackJson: JSONObject, streamUrl: String) {
        playStreamInternal(trackJson, streamUrl, resetRetry = true)
    }

    private fun playStreamInternal(trackJson: JSONObject, streamUrl: String, resetRetry: Boolean) {
        val videoId = trackJson.optString("video_id")
        val title = trackJson.optString("title", "Unknown Track")
        val artist = trackJson.optString("artist", "Unknown Artist")
        val album = trackJson.optString("album")
        val thumbUrl = YouTubeEngine.upgradeThumbUrl(trackJson.optString("thumbnail"))

        currentTrackJson = JSONObject(trackJson.toString()).apply {
            if (thumbUrl.isNotEmpty()) put("thumbnail", thumbUrl)
        }
        if (resetRetry) retryCountForCurrent = 0

        synchronized(queueLock) {
            val idx = nativeQueue.indexOfFirst { it.optString("video_id") == videoId }
            if (idx >= 0) nativeQueueIndex = idx
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setArtworkUri(if (thumbUrl.isNotEmpty()) Uri.parse(thumbUrl) else null)
            .build()

        val mediaItem = MediaItem.Builder()
            .setMediaId(videoId)
            .setUri(streamUrl)
            .setMediaMetadata(metadata)
            .build()

        player.setMediaItem(mediaItem)
        player.prepare()
        player.play()
        lastHasLoaded = true
        notifyUi()
        persistPlaybackSnapshot(0.0)
    }

    private fun persistPlaybackSnapshot(posSecOverride: Double? = null) {
        val tr = currentTrackJson ?: return
        val posSec = posSecOverride ?: (lastPosMs / 1000.0)
        val durSec = if (lastDurMs > 0) lastDurMs / 1000.0 else tr.optDouble("duration_sec", 0.0)
        val app = application as SpotifyApp
        bgExecutor.execute {
            runCatching { app.db.savePlaybackState(tr, posSec, durSec, null) }
        }
    }

    fun syncQueue(queueJson: String, currentIndex: Int, repeat: String, autoplay: Boolean, quality: String) {
        val arr = runCatching { JSONArray(queueJson) }.getOrDefault(JSONArray())
        synchronized(queueLock) {
            nativeQueue.clear()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { nativeQueue.add(it) }
            }
            nativeQueueIndex = currentIndex.coerceIn(-1, nativeQueue.size - 1)
            repeatMode = repeat
            autoplayEnabled = autoplay
            audioQuality = quality.ifEmpty { "high" }
        }
    }

    fun setPlaybackModes(repeat: String, autoplay: Boolean, quality: String) {
        repeatMode = repeat
        autoplayEnabled = autoplay
        audioQuality = quality.ifEmpty { "high" }
    }

    fun setSleepOnTrackEnd(enabled: Boolean) {
        sleepOnTrackEnd = enabled
    }

    fun getPlaybackSnapshot(): JSONObject {
        val track = currentTrackJson
        val hasLoaded = lastHasLoaded && track != null
        return JSONObject().apply {
            put("hasLoaded", hasLoaded)
            put("videoId", track?.optString("video_id").orEmpty())
            put("isPlaying", lastIsPlaying)
            put("isBuffering", lastIsBuffering)
            put("posSec", lastPosMs / 1000.0)
            put("durSec", lastDurMs / 1000.0)
            if (track != null) put("track", track)
            put("queueIndex", nativeQueueIndex)
        }
    }

    fun togglePlayPause() {
        if (player.isPlaying) {
            player.pause()
            notifyUi()
            persistPlaybackSnapshot()
        } else {
            if (player.playbackState == Player.STATE_ENDED) {
                player.seekTo(0L)
            }
            player.play()
            notifyUi()
        }
    }

    fun pausePlayback() {
        if (player.isPlaying) {
            player.pause()
            notifyUi()
            persistPlaybackSnapshot()
        }
    }

    fun seekToMs(posMs: Long) {
        player.seekTo(posMs.coerceAtLeast(0L))
        notifyUi()
    }

    fun setVolume(vol: Float) {
        player.volume = vol.coerceIn(0f, 1f)
    }

    fun setSpeed(speed: Float) {
        player.setPlaybackSpeed(speed.coerceIn(0.5f, 2.0f))
    }

    fun currentPositionMs(): Long = player.currentPosition.coerceAtLeast(0L)
    fun durationMs(): Long = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
    fun isPlaying(): Boolean = player.isPlaying
    fun isBuffering(): Boolean = player.playbackState == Player.STATE_BUFFERING

    private fun notifyUi() {
        val playing = player.isPlaying
        val buffering = player.playbackState == Player.STATE_BUFFERING
        val pos = currentPositionMs()
        val dur = durationMs()
        lastHasLoaded = currentTrackJson != null && player.mediaItemCount > 0 && player.playbackState != Player.STATE_IDLE
        lastIsPlaying = playing
        lastIsBuffering = buffering
        lastPosMs = pos
        lastDurMs = dur
        onStateChangedCallback?.invoke(playing, buffering, pos, dur)
    }

    fun stopPlaybackAndService() {
        isAdvancing.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        runCatching {
            val tr = currentTrackJson
            if (tr != null) {
                val posSec = currentPositionMs() / 1000.0
                val durSec = durationMs() / 1000.0
                (application as SpotifyApp).db.savePlaybackState(tr, posSec, durSec, null)
            }
        }
        lastHasLoaded = false
        lastIsPlaying = false
        lastIsBuffering = false
        runCatching {
            player.playWhenReady = false
            player.pause()
            player.stop()
            player.clearMediaItems()
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopPlaybackAndService()
        super.onTaskRemoved(rootIntent)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        isAdvancing.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { bgExecutor.shutdownNow() }
        runCatching { equalizer?.release() }
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        instance = null
        super.onDestroy()
    }
}
