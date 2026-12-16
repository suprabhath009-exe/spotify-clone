package com.spotifyclone.app

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import fi.iki.elonen.NanoHTTPD
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class LocalApiServer(
    private val context: Context,
    private val db: SpotifyDbHelper,
    private val yt: YouTubeEngine,
    port: Int = 0
) : NanoHTTPD("127.0.0.1", port) {

    private val prefetchExecutor = Executors.newFixedThreadPool(3)
    private val inFlightPrefetch = ConcurrentHashMap.newKeySet<String>()
    private val imgCacheDir = File(context.cacheDir, "img_cache").apply { mkdirs() }

    private fun jsonResp(obj: Any, status: Response.Status = Response.Status.OK): Response {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())
    }

    private fun errorResp(msg: String, status: Response.Status = Response.Status.INTERNAL_ERROR): Response {
        return jsonResp(JSONObject().put("detail", msg), status)
    }

    private fun readBodyJson(session: IHTTPSession): JSONObject {
        val map = HashMap<String, String>()
        session.parseBody(map)
        val raw = map["postData"] ?: "{}"
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method
        val params = session.parms

        return try {
            if (uri.startsWith("/api/")) {
                handleApi(uri, method, params, session)
            } else {
                serveFrontendAsset(uri)
            }
        } catch (t: Throwable) {
            errorResp(t.message ?: "Server error")
        }
    }

    private fun serveFrontendAsset(uri: String): Response {
        val relPath = when {
            uri == "/" || uri.isEmpty() -> "frontend/index.html"
            uri.startsWith("/static/") -> "frontend/" + uri.removePrefix("/static/")
            else -> "frontend/" + uri.trimStart('/')
        }

        val mime = when {
            relPath.endsWith(".html") -> "text/html; charset=utf-8"
            relPath.endsWith(".css") -> "text/css; charset=utf-8"
            relPath.endsWith(".js") -> "application/javascript; charset=utf-8"
            relPath.endsWith(".json") -> "application/json; charset=utf-8"
            relPath.endsWith(".svg") -> "image/svg+xml"
            relPath.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }

        return try {
            val stream: InputStream = context.assets.open(relPath)
            newChunkedResponse(Response.Status.OK, mime, stream).apply {
                addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
            }
        } catch (_: Exception) {
            // SPA fallback
            val indexStream = context.assets.open("frontend/index.html")
            newChunkedResponse(Response.Status.OK, "text/html; charset=utf-8", indexStream).apply {
                addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
            }
        }
    }

    private fun handleApi(
        uri: String,
        method: Method,
        params: Map<String, String>,
        session: IHTTPSession
    ): Response {
        // Health
        if (uri == "/api/health") {
            return jsonResp(JSONObject().put("status", "ok"))
        }

        // Home, Search, Moods, Charts, Artist, Album, Playlist, Radio, Lyrics
        if (uri == "/api/home" && method == Method.GET) {
            val country = params["country"] ?: "IN"
            return jsonResp(yt.getHome(country, db))
        }
        if (uri == "/api/search/suggestions" && method == Method.GET) {
            val q = params["q"].orEmpty()
            return jsonResp(JSONObject().put("suggestions", yt.getSearchSuggestions(q)))
        }
        if (uri == "/api/search" && method == Method.GET) {
            val q = params["q"].orEmpty()
            val filter = params["filter"] ?: "all"
            val limit = (params["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 50)
            return jsonResp(yt.search(q, filter, limit))
        }
        if (uri == "/api/moods" && method == Method.GET) {
            return jsonResp(yt.getMoods())
        }
        if (uri == "/api/moods/playlists" && method == Method.GET) {
            val p = params["params"].orEmpty()
            return jsonResp(JSONObject().put("playlists", yt.getMoodPlaylists(p)))
        }
        if (uri == "/api/charts" && method == Method.GET) {
            val country = params["country"] ?: "IN"
            val langPriority = db.getProfile().optJSONObject("settings")?.optString("language_priority", "telugu_hindi") ?: "telugu_hindi"
            return jsonResp(yt.getCharts(country, langPriority))
        }
        if (uri.startsWith("/api/artist/") && method == Method.GET) {
            val id = uri.removePrefix("/api/artist/")
            return jsonResp(yt.getArtist(id))
        }
        if (uri.startsWith("/api/album/") && method == Method.GET) {
            val id = uri.removePrefix("/api/album/")
            return jsonResp(yt.getAlbum(id))
        }
        if (uri.startsWith("/api/yt-playlist/") && method == Method.GET) {
            val id = uri.removePrefix("/api/yt-playlist/")
            return jsonResp(yt.getYtPlaylist(id))
        }
        if (uri.startsWith("/api/radio/") && method == Method.GET) {
            val vid = uri.removePrefix("/api/radio/")
            val limit = (params["limit"]?.toIntOrNull() ?: 25).coerceIn(1, 50)
            return jsonResp(JSONObject().put("tracks", yt.getSmartNextTracks(vid, db, limit)))
        }
        if (uri.startsWith("/api/lyrics/") && method == Method.GET) {
            val vid = uri.removePrefix("/api/lyrics/")
            val title = params["title"].orEmpty()
            val artist = params["artist"].orEmpty()
            return jsonResp(yt.getLyrics(vid, title, artist))
        }

        // Prefetch & Learning
        if (uri.startsWith("/api/prefetch/") && method == Method.POST) {
            val vid = uri.removePrefix("/api/prefetch/")
            val quality = params["quality"] ?: "high"
            val key = "$vid:$quality"
            if (inFlightPrefetch.add(key)) {
                prefetchExecutor.submit {
                    try {
                        yt.extractStreamInfo(vid, quality, false)
                        prewarmMediaCache(vid, quality)
                    } catch (_: Throwable) {
                    } finally {
                        inFlightPrefetch.remove(key)
                    }
                }
            }
            return jsonResp(JSONObject().put("ok", true).put("video_id", vid))
        }
        if (uri == "/api/learn/signal" && method == Method.POST) {
            val body = readBodyJson(session)
            val track = body.optJSONObject("track") ?: JSONObject()
            val sig = body.optString("signal_type", "play")
            val prev = body.optString("prev_video_id")
            db.recordLearningSignal(track, sig, prev)
            return jsonResp(JSONObject().put("ok", true))
        }

        // Image proxy & disk cache (prevents 429 rate-limits and provides automatic fallbacks)
        if (uri == "/api/img" && method == Method.GET) {
            val rawUrl = params["u"].orEmpty()
            val vid = params["vid"].orEmpty()
            return handleImageProxy(rawUrl, vid)
        }

        // Stream proxy (supports offline downloads + HTTP 206 Range requests)
        if (uri.startsWith("/api/stream/") && method == Method.GET) {
            val vid = uri.removePrefix("/api/stream/")
            val quality = params["quality"] ?: "high"
            val videoMode = params["video"] == "true"
            return handleStreamProxy(vid, quality, videoMode, session)
        }

        // Library & Profile
        if (uri == "/api/library" && method == Method.GET) {
            return jsonResp(db.getLibrarySnapshot())
        }
        if (uri == "/api/profile" && method == Method.PUT) {
            val body = readBodyJson(session)
            return jsonResp(db.updateProfile(body))
        }

        // Playlists CRUD
        if (uri == "/api/playlists" && method == Method.GET) {
            return jsonResp(JSONObject().put("playlists", db.listPlaylists()))
        }
        if (uri == "/api/playlists" && method == Method.POST) {
            val body = readBodyJson(session)
            val pl = db.createPlaylist(body) ?: return errorResp("Failed to create playlist")
            return jsonResp(pl)
        }
        if (uri.startsWith("/api/playlists/")) {
            val rest = uri.removePrefix("/api/playlists/")
            val parts = rest.split("/")
            val pid = parts[0]
            if (parts.size == 1) {
                return when (method) {
                    Method.GET -> db.getPlaylist(pid)?.let { jsonResp(it) } ?: errorResp("Not found", Response.Status.NOT_FOUND)
                    Method.PATCH -> db.updatePlaylist(pid, readBodyJson(session))?.let { jsonResp(it) } ?: errorResp("Not found", Response.Status.NOT_FOUND)
                    Method.DELETE -> jsonResp(JSONObject().put("deleted", db.deletePlaylist(pid)))
                    else -> errorResp("Method not allowed", Response.Status.METHOD_NOT_ALLOWED)
                }
            }
            if (parts.size == 2 && parts[1] == "tracks" && method == Method.POST) {
                val track = readBodyJson(session)
                return db.addTrackToPlaylist(pid, track)?.let { jsonResp(it) } ?: errorResp("Not found", Response.Status.NOT_FOUND)
            }
            if (parts.size == 3 && parts[1] == "tracks" && method == Method.DELETE) {
                val eid = parts[2].toIntOrNull() ?: 0
                return db.removeTrackFromPlaylist(pid, eid)?.let { jsonResp(it) } ?: errorResp("Not found", Response.Status.NOT_FOUND)
            }
            if (parts.size == 2 && parts[1] == "reorder" && method == Method.PUT) {
                val body = readBodyJson(session)
                val ids = body.optJSONArray("entry_ids") ?: JSONArray()
                return db.reorderPlaylistTracks(pid, ids)?.let { jsonResp(it) } ?: errorResp("Not found", Response.Status.NOT_FOUND)
            }
            if (parts.size == 2 && parts[1] == "export" && method == Method.GET) {
                return db.getPlaylist(pid)?.let { jsonResp(it) } ?: errorResp("Not found", Response.Status.NOT_FOUND)
            }
        }

        // Likes, Albums, Artists, Saved Playlists
        if (uri == "/api/likes/toggle" && method == Method.POST) {
            return jsonResp(db.toggleLikeTrack(readBodyJson(session)))
        }
        if (uri == "/api/albums/toggle" && method == Method.POST) {
            return jsonResp(db.toggleSaveAlbum(readBodyJson(session)))
        }
        if (uri == "/api/artists/toggle" && method == Method.POST) {
            return jsonResp(db.toggleFollowArtist(readBodyJson(session)))
        }
        if (uri == "/api/saved-playlists/toggle" && method == Method.POST) {
            return jsonResp(db.toggleSavePlaylist(readBodyJson(session)))
        }

        // History & Stats
        if (uri == "/api/playback-state" && method == Method.POST) {
            val body = readBodyJson(session)
            val track = body.optJSONObject("track") ?: JSONObject()
            val pos = body.optDouble("currentTime", 0.0)
            val dur = body.optDouble("duration", 0.0)
            val ctx = body.optJSONObject("contextMeta")
            db.savePlaybackState(track, pos, dur, ctx)
            return jsonResp(JSONObject().put("ok", true))
        }
        if (uri == "/api/history" && method == Method.POST) {
            val body = readBodyJson(session)
            val track = body.optJSONObject("track") ?: JSONObject()
            db.recordPlay(track, body.optString("context_type"), body.optString("context_id"))
            return jsonResp(JSONObject().put("ok", true))
        }
        if (uri == "/api/history" && method == Method.GET) {
            val limit = params["limit"]?.toIntOrNull() ?: 30
            return jsonResp(JSONObject().put("recent", db.getRecentHistory(limit)))
        }
        if (uri == "/api/stats" && method == Method.GET) {
            return jsonResp(db.getListeningStats())
        }

        // Offline Downloads
        if (uri == "/api/downloads" && method == Method.POST) {
            val track = readBodyJson(session)
            val vid = track.optString("video_id")
            db.getDownload(vid)?.let { return jsonResp(it) }
            val (path, mime, size) = yt.downloadTrackAudio(vid, db.downloadsDir)
            val saved = db.saveDownload(track, path, mime, size) ?: return errorResp("Save failed")
            return jsonResp(saved)
        }
        if (uri.startsWith("/api/downloads/") && method == Method.DELETE) {
            val vid = uri.removePrefix("/api/downloads/")
            return jsonResp(JSONObject().put("deleted", db.deleteDownload(vid)))
        }

        return errorResp("Not found", Response.Status.NOT_FOUND)
    }

    private fun handleStreamProxy(
        videoId: String,
        quality: String,
        videoMode: Boolean,
        session: IHTTPSession
    ): Response {
        if (!videoMode) {
            val dl = db.getDownload(videoId)
            if (dl != null) {
                val file = File(dl.optString("file_path"))
                if (file.exists()) {
                    val mime = dl.optString("mime_type", "audio/mp4")
                    return serveFileWithRange(file, mime, session.headers["range"])
                }
            }
        }

        var resolved = yt.extractStreamInfo(videoId, quality, videoMode)
        val rangeHeader = session.headers["range"]

        fun openUpstream(url: String): okhttp3.Response {
            val reqB = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            if (!rangeHeader.isNullOrEmpty()) reqB.header("Range", rangeHeader)
            return yt.httpClient.newCall(reqB.build()).execute()
        }

        var upstream = openUpstream(resolved.streamUrl)
        if (upstream.code in listOf(403, 404, 410)) {
            upstream.close()
            yt.invalidateStream(videoId)
            resolved = yt.extractStreamInfo(videoId, quality, videoMode)
            upstream = openUpstream(resolved.streamUrl)
        }

        if (upstream.code >= 400) {
            val code = upstream.code
            upstream.close()
            return errorResp("Upstream HTTP $code", Response.Status.INTERNAL_ERROR)
        }

        val status = if (upstream.code == 206) Response.Status.PARTIAL_CONTENT else Response.Status.OK
        val contentType = upstream.header("Content-Type") ?: resolved.mimeType
        val contentLength = upstream.header("Content-Length")?.toLongOrNull() ?: -1L
        val rawStream = upstream.body?.byteStream()
        val stream: InputStream? = if (rawStream != null) {
            object : FilterInputStream(rawStream) {
                override fun close() {
                    runCatching { super.close() }
                    runCatching { upstream.close() }
                }
            }
        } else {
            upstream.close()
            null
        }

        val resp = if (contentLength > 0 && stream != null) {
            newFixedLengthResponse(status, contentType, stream, contentLength)
        } else {
            newChunkedResponse(status, contentType, stream)
        }
        resp.addHeader("Accept-Ranges", "bytes")
        upstream.header("Content-Range")?.let { resp.addHeader("Content-Range", it) }
        return resp
    }

    @OptIn(UnstableApi::class)
    private fun prewarmMediaCache(videoId: String, quality: String) {
        val app = context.applicationContext as? SpotifyApp ?: return
        if (db.getDownload(videoId) != null) return
        val localUrl = "http://127.0.0.1:${app.serverPort}/api/stream/$videoId?quality=$quality"
        val httpFactory = OkHttpDataSource.Factory(yt.httpClient)
        val upstreamFactory = DefaultDataSource.Factory(context, httpFactory)
        val cacheDs = CacheDataSource.Factory()
            .setCache(app.mediaCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSource()
        val spec = DataSpec.Builder()
            .setUri(Uri.parse(localUrl))
            .setPosition(0L)
            .setLength(262_144L)
            .build()
        val buf = ByteArray(16 * 1024)
        try {
            cacheDs.open(spec)
            while (true) {
                val read = cacheDs.read(buf, 0, buf.size)
                if (read == -1) break
            }
        } finally {
            runCatching { cacheDs.close() }
        }
    }

    private fun serveFileWithRange(file: File, mime: String, rangeHeader: String?): Response {
        val len = file.length()
        if (rangeHeader.isNullOrEmpty() || !rangeHeader.startsWith("bytes=")) {
            return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(file), len).apply {
                addHeader("Accept-Ranges", "bytes")
            }
        }
        val parts = rangeHeader.removePrefix("bytes=").split("-")
        val start = parts[0].toLongOrNull() ?: 0L
        val end = parts.getOrNull(1)?.toLongOrNull() ?: (len - 1)
        val clampedEnd = end.coerceAtMost(len - 1)
        val chunkLen = (clampedEnd - start + 1).coerceAtLeast(0L)
        val fis = FileInputStream(file)
        fis.skip(start)
        return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, fis, chunkLen).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Range", "bytes $start-$clampedEnd/$len")
        }
    }

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun handleImageProxy(rawUrl: String, videoId: String): Response {
        val candidates = mutableListOf<String>()
        if (rawUrl.startsWith("http")) {
            val u544 = YouTubeEngine.upgradeThumbUrl(rawUrl)
            if (u544.isNotEmpty()) candidates.add(u544)
            if (rawUrl != u544) candidates.add(rawUrl)
            if (rawUrl.contains("googleusercontent.com") || rawUrl.contains("ggpht.com")) {
                candidates.add(rawUrl.replace(Regex("=w\\d+-h\\d+"), "=w226-h226").replace(Regex("=s\\d+(?=[-&?]|$)"), "=s226"))
                candidates.add(rawUrl.replace(Regex("=w\\d+-h\\d+"), "=w120-h120").replace(Regex("=s\\d+(?=[-&?]|$)"), "=s120"))
            }
            if (rawUrl.contains("ytimg.com/vi/")) {
                candidates.add(rawUrl.replace(Regex("/(maxresdefault|sddefault)\\.(jpg|webp)", RegexOption.IGNORE_CASE), "/hqdefault.jpg"))
            }
        }
        if (videoId.isNotEmpty()) {
            candidates.add("https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
        }

        val uniqueCandidates = candidates.distinct()
        if (uniqueCandidates.isEmpty()) {
            return errorResp("No image URL", Response.Status.NOT_FOUND)
        }

        val cacheKey = sha256Hex(uniqueCandidates.first() + "|" + videoId)
        val cachedFile = File(imgCacheDir, cacheKey)
        if (cachedFile.exists() && cachedFile.length() > 100) {
            val bytes = cachedFile.readBytes()
            return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                addHeader("Cache-Control", "public, max-age=604800")
                addHeader("Access-Control-Allow-Origin", "*")
            }
        }

        for (cand in uniqueCandidates) {
            runCatching {
                val req = Request.Builder()
                    .url(cand)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                    .build()
                yt.httpClient.newCall(req).execute().use { resp ->
                    val ctype = resp.header("Content-Type").orEmpty()
                    if (resp.isSuccessful && ctype.startsWith("image/")) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.size > 100) {
                            runCatching { cachedFile.writeBytes(bytes) }
                            return newFixedLengthResponse(Response.Status.OK, ctype, ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
                                addHeader("Cache-Control", "public, max-age=604800")
                                addHeader("Access-Control-Allow-Origin", "*")
                            }
                        }
                    }
                }
            }
        }
        return errorResp("Image fetch failed", Response.Status.NOT_FOUND)
    }
}
