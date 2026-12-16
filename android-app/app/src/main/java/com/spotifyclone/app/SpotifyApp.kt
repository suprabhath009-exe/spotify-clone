package com.spotifyclone.app

import android.app.Application
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

class SpotifyApp : Application() {

    lateinit var db: SpotifyDbHelper
        private set
    lateinit var ytEngine: YouTubeEngine
        private set
    lateinit var localServer: LocalApiServer
        private set
    lateinit var mediaCache: SimpleCache
        private set

    var serverPort: Int = 0
        private set

    override fun onCreate() {
        super.onCreate()
        db = SpotifyDbHelper(this)
        ytEngine = YouTubeEngine()

        // 512 MB LRU Disk Media Cache for zero-delay replay & pre-buffering
        val cacheDir = File(cacheDir, "exoplayer_media_cache")
        val evictor = LeastRecentlyUsedCacheEvictor(512L * 1024L * 1024L)
        val dbProvider = StandaloneDatabaseProvider(this)
        mediaCache = SimpleCache(cacheDir, evictor, dbProvider)

        val server = try {
            LocalApiServer(this, db, ytEngine, 47831).also { it.start(5000, false) }
        } catch (_: Throwable) {
            LocalApiServer(this, db, ytEngine, 0).also { it.start(5000, false) }
        }
        localServer = server
        serverPort = localServer.listeningPort
    }

    override fun onTerminate() {
        runCatching { localServer.stop() }
        runCatching { mediaCache.release() }
        super.onTerminate()
    }
}
