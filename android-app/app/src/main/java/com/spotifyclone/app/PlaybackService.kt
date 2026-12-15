package com.spotifyclone.app

import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import org.json.JSONObject

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer
    private var equalizer: Equalizer? = null

    companion object {
        var instance: PlaybackService? = null
            private set
        var onTrackEndedCallback: (() -> Unit)? = null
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

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheFactory))
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    onTrackEndedCallback?.invoke()
                }
                notifyUi()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                notifyUi()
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
                        onExternalNextPrevCallback?.invoke("next")
                    } else if (playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
                        onExternalNextPrevCallback?.invoke("prev")
                    }
                    return super.onPlayerCommandRequest(session, controller, playerCommand)
                }
            })
            .build()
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

    fun playStream(videoId: String, title: String, artist: String, album: String, thumbUrl: String, streamUrl: String) {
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
        notifyUi()
    }

    fun togglePlayPause() {
        if (player.isPlaying) player.pause() else player.play()
        notifyUi()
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
        onStateChangedCallback?.invoke(
            player.isPlaying,
            player.playbackState == Player.STATE_BUFFERING,
            currentPositionMs(),
            durationMs()
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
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
