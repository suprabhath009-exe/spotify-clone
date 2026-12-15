package com.spotifyclone.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class YouTubeEngine {

    data class ResolvedStream(
        val videoId: String,
        val streamUrl: String,
        val mimeType: String,
        val ext: String,
        val bitrate: Int,
        val expiresAtMs: Long
    )

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val streamCache = ConcurrentHashMap<String, ResolvedStream>()
    private val apiCache = ConcurrentHashMap<String, Pair<Long, String>>()

    init {
        NewPipe.init(NewPipeDownloader(httpClient))
    }

    private fun cacheGet(key: String, maxAgeMs: Long = 300_000): String? {
        val entry = apiCache[key] ?: return null
        if (System.currentTimeMillis() - entry.first > maxAgeMs) {
            apiCache.remove(key)
            return null
        }
        return entry.second
    }

    private fun cacheSet(key: String, value: String): String {
        apiCache[key] = System.currentTimeMillis() to value
        return value
    }

    fun extractStreamInfo(videoId: String, quality: String = "high", videoMode: Boolean = false): ResolvedStream {
        val cacheKey = "$videoId:$quality:${if (videoMode) "vid" else "aud"}"
        val cached = streamCache[cacheKey]
        if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
            return cached
        }

        val url = "https://www.youtube.com/watch?v=$videoId"
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)

        if (videoMode) {
            val vidStream = info.videoStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && !it.content.isNullOrEmpty() }
                .maxByOrNull { it.height }
                ?: throw IllegalStateException("No playable video stream for $videoId")
            val mime = vidStream.format?.mimeType ?: "video/mp4"
            val ext = vidStream.format?.suffix ?: "mp4"
            return ResolvedStream(
                videoId = videoId,
                streamUrl = vidStream.content,
                mimeType = mime,
                ext = ext,
                bitrate = 0,
                expiresAtMs = System.currentTimeMillis() + 40 * 60_000L
            ).also { streamCache[cacheKey] = it }
        }

        val progressiveAudio: List<AudioStream> = info.audioStreams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && !it.content.isNullOrEmpty()
        }
        val candidates = progressiveAudio.ifEmpty { info.audioStreams.filter { !it.content.isNullOrEmpty() } }
        if (candidates.isEmpty()) throw IllegalStateException("No audio stream found for $videoId")

        val chosen = when (quality) {
            "low" -> candidates.minByOrNull { it.averageBitrate }
            "medium" -> candidates.filter { it.averageBitrate <= 135 }.maxByOrNull { it.averageBitrate }
                ?: candidates.minByOrNull { it.averageBitrate }
            else -> candidates.sortedWith(
                compareByDescending<AudioStream> { (it.format?.suffix == "m4a") }
                    .thenByDescending { it.averageBitrate }
            ).firstOrNull()
        } ?: candidates.first()

        val ext = chosen.format?.suffix ?: "m4a"
        val mime = chosen.format?.mimeType ?: if (ext == "webm") "audio/webm" else "audio/mp4"

        return ResolvedStream(
            videoId = videoId,
            streamUrl = chosen.content,
            mimeType = mime,
            ext = ext,
            bitrate = chosen.averageBitrate,
            expiresAtMs = System.currentTimeMillis() + 40 * 60_000L
        ).also { streamCache[cacheKey] = it }
    }

    fun invalidateStream(videoId: String) {
        streamCache.keys.filter { it.startsWith("$videoId:") }.forEach { streamCache.remove(it) }
    }

    fun downloadTrackAudio(videoId: String, downloadsDir: File): Triple<String, String, Long> {
        val resolved = extractStreamInfo(videoId, "high", false)
        val outFile = File(downloadsDir, "$videoId.${resolved.ext}")
        val chunkSize = 512 * 1024L
        var offset = 0L
        FileOutputStream(outFile).use { fos ->
            var done = false
            while (!done) {
                val end = offset + chunkSize - 1
                val req = Request.Builder()
                    .url(resolved.streamUrl)
                    .header("Range", "bytes=$offset-$end")
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.code !in listOf(200, 206)) {
                        throw IllegalStateException("HTTP ${resp.code} downloading audio")
                    }
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    if (bytes.isEmpty()) {
                        done = true
                    } else {
                        fos.write(bytes)
                        offset += bytes.size
                        if (resp.code == 200 || bytes.size < chunkSize) {
                            done = true
                        }
                    }
                }
            }
        }
        return Triple(outFile.absolutePath, resolved.mimeType, outFile.length())
    }

    // -------------------- InnerTube WEB_REMIX Helpers --------------------

    private fun innertubePost(endpoint: String, body: JSONObject, country: String = "US"): JSONObject {
        val ctx = JSONObject().apply {
            put("client", JSONObject().apply {
                put("clientName", "WEB_REMIX")
                put("clientVersion", "1.20241120.01.00")
                put("hl", "en")
                put("gl", if (country == "ZZ") "US" else country)
            })
        }
        val payload = JSONObject(body.toString()).put("context", ctx)
        val req = Request.Builder()
            .url("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .header("Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val str = resp.body?.string() ?: "{}"
            return JSONObject(str)
        }
    }

    private fun runsText(obj: JSONObject?): String {
        val runs = obj?.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString()
    }

    private fun bestThumb(obj: JSONObject?, fallbackVid: String = ""): String {
        val arr = obj?.optJSONArray("thumbnails")
            ?: obj?.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        if (arr != null && arr.length() > 0) {
            var bestUrl = ""
            var bestArea = -1
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val area = t.optInt("width", 0) * t.optInt("height", 0)
                val u = t.optString("url")
                if (u.isNotEmpty() && area >= bestArea) {
                    bestArea = area
                    bestUrl = u
                }
            }
            if (bestUrl.isNotEmpty()) return bestUrl
        }
        return if (fallbackVid.isNotEmpty()) "https://i.ytimg.com/vi/$fallbackVid/hqdefault.jpg" else ""
    }

    private fun parseDurationSec(dur: String): Int {
        val parts = dur.trim().split(":").mapNotNull { it.toIntOrNull() }
        var sec = 0
        for (p in parts) sec = sec * 60 + p
        return sec
    }

    private fun formatDuration(sec: Long): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun extractVideoIdFromUrl(url: String): String {
        val idx = url.indexOf("v=")
        if (idx >= 0) {
            return url.substring(idx + 2).substringBefore("&")
        }
        return url.substringAfterLast("/").substringBefore("?")
    }

    private fun parseResponsiveListItem(item: JSONObject, defaultAlbum: String = "", defaultAlbumId: String = "", defaultThumb: String = ""): JSONObject? {
        val renderer = item.optJSONObject("musicResponsiveListItemRenderer") ?: return null
        val vid = renderer.optJSONObject("playlistItemData")?.optString("videoId")?.takeIf { it.isNotEmpty() }
            ?: renderer.optJSONObject("overlay")?.optJSONObject("musicItemThumbnailOverlayRenderer")
                ?.optJSONObject("content")?.optJSONObject("musicPlayButtonRenderer")
                ?.optJSONObject("playNavigationEndpoint")?.optJSONObject("watchEndpoint")?.optString("videoId")
                ?.takeIf { it.isNotEmpty() }
            ?: return null

        val cols = renderer.optJSONArray("flexColumns") ?: JSONArray()
        val title = runsText(cols.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
            .ifEmpty { "Unknown Track" }

        var artist = "Unknown Artist"
        var artistId = ""
        var album = defaultAlbum
        var albumId = defaultAlbumId
        var duration = ""

        val subRuns = cols.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")?.optJSONArray("runs")
        if (subRuns != null) {
            val artistNames = mutableListOf<String>()
            for (i in 0 until subRuns.length()) {
                val r = subRuns.optJSONObject(i) ?: continue
                val txt = r.optString("text").trim()
                val browseId = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
                if (browseId.startsWith("UC") || browseId.startsWith("FEmusic")) {
                    artistNames.add(txt)
                    if (artistId.isEmpty()) artistId = browseId
                } else if (browseId.startsWith("MPRE")) {
                    album = txt
                    albumId = browseId
                } else if (Regex("^\\d+:\\d{2}(:\\d{2})?$").matches(txt)) {
                    duration = txt
                }
            }
            if (artistNames.isNotEmpty()) {
                artist = artistNames.joinToString(", ")
            } else {
                val rawSub = runsText(cols.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
                val firstPart = rawSub.split("•").firstOrNull()?.trim().orEmpty()
                if (firstPart.isNotEmpty()) artist = firstPart
            }
        }

        val fixedCols = renderer.optJSONArray("fixedColumns")
        if (duration.isEmpty() && fixedCols != null && fixedCols.length() > 0) {
            duration = runsText(fixedCols.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")?.optJSONObject("text"))
        }

        val thumb = bestThumb(renderer.optJSONObject("thumbnail"), vid).ifEmpty { defaultThumb }
        return JSONObject().apply {
            put("video_id", vid)
            put("title", title)
            put("artist", artist)
            put("artist_id", artistId)
            put("album", album)
            put("album_id", albumId)
            put("duration", duration)
            put("duration_sec", parseDurationSec(duration))
            put("thumbnail", thumb)
            put("is_explicit", false)
        }
    }

    private fun parseTwoRowItem(item: JSONObject): JSONObject? {
        val r = item.optJSONObject("musicTwoRowItemRenderer") ?: return null
        val title = runsText(r.optJSONObject("title"))
        val subtitle = runsText(r.optJSONObject("subtitle"))
        val thumb = bestThumb(r.optJSONObject("thumbnailRenderer"))
        val nav = r.optJSONObject("navigationEndpoint")
        val browse = nav?.optJSONObject("browseEndpoint")
        val browseId = browse?.optString("browseId").orEmpty()
        val pageType = browse?.optJSONObject("browseEndpointContextSupportedConfigs")
            ?.optJSONObject("browseEndpointContextMusicConfig")?.optString("pageType").orEmpty()
        val watchVid = nav?.optJSONObject("watchEndpoint")?.optString("videoId").orEmpty()

        return when {
            watchVid.isNotEmpty() -> JSONObject().apply {
                put("video_id", watchVid)
                put("title", title)
                put("artist", subtitle.split("•").firstOrNull()?.trim().orEmpty().ifEmpty { "YouTube Music" })
                put("artist_id", "")
                put("album", "")
                put("album_id", "")
                put("duration", "")
                put("duration_sec", 0)
                put("thumbnail", thumb.ifEmpty { "https://i.ytimg.com/vi/$watchVid/hqdefault.jpg" })
            }
            pageType.contains("ARTIST") || browseId.startsWith("UC") -> JSONObject().apply {
                put("kind", "artist")
                put("artist_id", browseId)
                put("name", title)
                put("subscribers", subtitle)
                put("thumbnail", thumb)
            }
            pageType.contains("ALBUM") || browseId.startsWith("MPRE") -> JSONObject().apply {
                put("kind", "album")
                put("album_id", browseId)
                put("title", title)
                put("artist", subtitle)
                put("artist_id", "")
                put("year", "")
                put("thumbnail", thumb)
            }
            browseId.isNotEmpty() -> JSONObject().apply {
                put("kind", "playlist")
                put("browse_id", browseId.removePrefix("VL"))
                put("title", title)
                put("author", subtitle.ifEmpty { "YouTube Music" })
                put("thumbnail", thumb)
            }
            else -> null
        }
    }

    // Recursively walk InnerTube JSON to collect all twoRow / list items cleanly
    private fun collectBrowseItems(node: Any?, outTracks: JSONArray, outCards: JSONArray) {
        when (node) {
            is JSONObject -> {
                if (node.has("musicResponsiveListItemRenderer")) {
                    parseResponsiveListItem(node)?.let { outTracks.put(it) }
                    return
                }
                if (node.has("musicTwoRowItemRenderer")) {
                    parseTwoRowItem(node)?.let { item ->
                        if (item.has("video_id")) outTracks.put(item) else outCards.put(item)
                    }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectBrowseItems(node.opt(keys.next()), outTracks, outCards)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectBrowseItems(node.opt(i), outTracks, outCards)
                }
            }
        }
    }

    // -------------------- Search via NewPipeExtractor --------------------

    fun getSearchSuggestions(query: String): JSONArray {
        if (query.isBlank()) return JSONArray()
        val arr = JSONArray()
        runCatching {
            val res = innertubePost("music/get_search_suggestions", JSONObject().put("input", query))
            val contents = res.optJSONArray("contents") ?: return@runCatching
            for (i in 0 until contents.length()) {
                val items = contents.optJSONObject(i)?.optJSONObject("searchSuggestionsSectionRenderer")?.optJSONArray("contents") ?: continue
                for (j in 0 until items.length()) {
                    val text = runsText(items.optJSONObject(j)?.optJSONObject("searchSuggestionRenderer")?.optJSONObject("suggestion"))
                    if (text.isNotEmpty()) arr.put(text)
                }
            }
        }
        return arr
    }

    fun search(query: String, filter: String = "all", limit: Int = 20): JSONObject {
        val q = query.trim()
        if (q.isEmpty()) {
            return JSONObject().apply {
                put("songs", JSONArray())
                put("videos", JSONArray())
                put("albums", JSONArray())
                put("artists", JSONArray())
                put("playlists", JSONArray())
                put("top_result", JSONObject.NULL)
            }
        }
        val cacheKey = "search:$filter:$limit:${q.lowercase()}"
        cacheGet(cacheKey, 180_000)?.let { return JSONObject(it) }

        val songs = JSONArray()
        val videos = JSONArray()
        val albums = JSONArray()
        val artists = JSONArray()
        val playlists = JSONArray()

        fun runExtractor(contentFilter: String, target: JSONArray, maxItems: Int) {
            runCatching {
                val extractor = ServiceList.YouTube.getSearchExtractor(q, listOf(contentFilter), "")
                extractor.fetchPage()
                for (item in extractor.initialPage.items.take(maxItems)) {
                    when (item) {
                        is StreamInfoItem -> {
                            val vid = extractVideoIdFromUrl(item.url)
                            val dur = item.duration
                            target.put(JSONObject().apply {
                                put("video_id", vid)
                                put("title", item.name)
                                put("artist", item.uploaderName ?: "YouTube")
                                put("artist_id", item.uploaderUrl?.substringAfterLast("/") ?: "")
                                put("album", "")
                                put("album_id", "")
                                put("duration", formatDuration(dur))
                                put("duration_sec", dur.toInt().coerceAtLeast(0))
                                put("thumbnail", item.thumbnails.maxByOrNull { it.width * it.height }?.url ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg")
                                put("is_explicit", false)
                            })
                        }
                        is ChannelInfoItem -> {
                            val cid = item.url.substringAfterLast("/").substringBefore("?")
                            target.put(JSONObject().apply {
                                put("kind", "artist")
                                put("artist_id", cid)
                                put("name", item.name)
                                put("subscribers", if (item.subscriberCount > 0) "${item.subscriberCount}" else "")
                                put("thumbnail", item.thumbnails.maxByOrNull { it.width * it.height }?.url ?: "")
                            })
                        }
                        is PlaylistInfoItem -> {
                            val pid = item.url.substringAfter("list=").substringBefore("&")
                            if (pid.startsWith("MPRE") || contentFilter == YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS) {
                                target.put(JSONObject().apply {
                                    put("kind", "album")
                                    put("album_id", pid)
                                    put("title", item.name)
                                    put("artist", item.uploaderName ?: "")
                                    put("artist_id", "")
                                    put("year", "")
                                    put("thumbnail", item.thumbnails.maxByOrNull { it.width * it.height }?.url ?: "")
                                })
                            } else {
                                target.put(JSONObject().apply {
                                    put("kind", "playlist")
                                    put("browse_id", pid)
                                    put("title", item.name)
                                    put("author", item.uploaderName ?: "YouTube Music")
                                    put("thumbnail", item.thumbnails.maxByOrNull { it.width * it.height }?.url ?: "")
                                })
                            }
                        }
                    }
                }
            }
        }

        when (filter) {
            "songs" -> runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS, songs, limit)
            "videos" -> runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_VIDEOS, videos, limit)
            "youtube" -> runExtractor(YoutubeSearchQueryHandlerFactory.VIDEOS, songs, limit)
            "artists" -> runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_ARTISTS, artists, limit)
            "albums" -> runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS, albums, limit)
            "playlists" -> runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS, playlists, limit)
            else -> {
                runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS, songs, 12)
                runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_ARTISTS, artists, 6)
                runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS, albums, 6)
                runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS, playlists, 6)
                if (songs.length() == 0) {
                    runExtractor(YoutubeSearchQueryHandlerFactory.ALL, songs, 12)
                }
            }
        }

        val topResult: Any = if (songs.length() > 0) {
            JSONObject(songs.getJSONObject(0).toString()).put("kind", "song")
        } else if (artists.length() > 0) {
            artists.getJSONObject(0)
        } else {
            JSONObject.NULL
        }

        val out = JSONObject().apply {
            put("songs", songs)
            put("videos", videos)
            put("albums", albums)
            put("artists", artists)
            put("playlists", playlists)
            put("top_result", topResult)
        }
        cacheSet(cacheKey, out.toString())
        return out
    }

    // -------------------- Home, Charts, Moods, Artist, Album, Playlist --------------------

    fun getCharts(country: String = "US"): JSONObject {
        val cacheKey = "charts:$country"
        cacheGet(cacheKey, 900_000)?.let { return JSONObject(it) }

        val resp = innertubePost("browse", JSONObject().put("browseId", "FEmusic_charts"), country)
        val tracks = JSONArray()
        val cards = JSONArray()
        collectBrowseItems(resp, tracks, cards)

        val artists = JSONArray()
        val playlists = JSONArray()
        for (i in 0 until cards.length()) {
            val c = cards.getJSONObject(i)
            when (c.optString("kind")) {
                "artist" -> artists.put(c)
                "playlist" -> playlists.put(c)
            }
        }

        // If charts returned chart playlists instead of tracks, load tracks from top playlist
        if (tracks.length() == 0 && playlists.length() > 0) {
            val topPlId = playlists.getJSONObject(0).optString("browse_id")
            if (topPlId.isNotEmpty()) {
                runCatching {
                    val pl = getYtPlaylist(topPlId)
                    val plTracks = pl.optJSONArray("tracks") ?: JSONArray()
                    for (i in 0 until minOf(plTracks.length(), 25)) {
                        tracks.put(plTracks.getJSONObject(i))
                    }
                }
            }
        }

        val out = JSONObject().apply {
            put("country", country)
            put("countries", JSONArray(listOf("US", "GB", "IN", "CA", "AU", "JP", "KR", "DE", "FR", "BR", "ZZ")))
            put("tracks", tracks)
            put("artists", artists)
            put("playlists", playlists)
        }
        cacheSet(cacheKey, out.toString())
        return out
    }

    fun getMoods(): JSONObject {
        cacheGet("moods", 3600_000)?.let { return JSONObject(it) }
        val resp = innertubePost("browse", JSONObject().put("browseId", "FEmusic_moods_and_genres"))
        val moods = JSONArray()
        val genres = JSONArray()

        fun walkButtons(node: Any?, isGenreSection: Boolean) {
            when (node) {
                is JSONObject -> {
                    if (node.has("musicNavigationButtonRenderer")) {
                        val btn = node.getJSONObject("musicNavigationButtonRenderer")
                        val title = runsText(btn.optJSONObject("buttonText"))
                        val params = btn.optJSONObject("clickCommand")?.optJSONObject("browseEndpoint")?.optString("params").orEmpty()
                        if (title.isNotEmpty() && params.isNotEmpty()) {
                            val item = JSONObject().put("title", title).put("params", params)
                            if (isGenreSection) genres.put(item) else moods.put(item)
                        }
                        return
                    }
                    val header = runsText(node.optJSONObject("header")?.optJSONObject("gridHeaderRenderer")?.optJSONObject("title"))
                    val nextGenre = isGenreSection || header.contains("Genre", ignoreCase = true)
                    val keys = node.keys()
                    while (keys.hasNext()) walkButtons(node.opt(keys.next()), nextGenre)
                }
                is JSONArray -> for (i in 0 until node.length()) walkButtons(node.opt(i), isGenreSection)
            }
        }

        walkButtons(resp, false)
        val out = JSONObject().apply {
            put("Moods & moments", moods)
            put("Genres", genres)
        }
        cacheSet("moods", out.toString())
        return out
    }

    fun getMoodPlaylists(params: String): JSONArray {
        val cacheKey = "mood_pl:$params"
        cacheGet(cacheKey, 1800_000)?.let { return JSONArray(it) }
        val resp = innertubePost(
            "browse",
            JSONObject().put("browseId", "FEmusic_moods_and_genres_category").put("params", params)
        )
        val tracks = JSONArray()
        val cards = JSONArray()
        collectBrowseItems(resp, tracks, cards)
        cacheSet(cacheKey, cards.toString())
        return cards
    }

    fun getArtist(artistId: String): JSONObject {
        val cacheKey = "artist:$artistId"
        cacheGet(cacheKey, 600_000)?.let { return JSONObject(it) }
        val resp = innertubePost("browse", JSONObject().put("browseId", artistId))
        val header = resp.optJSONObject("header")?.optJSONObject("musicImmersiveHeaderRenderer")
            ?: resp.optJSONObject("header")?.optJSONObject("musicVisualHeaderRenderer")
        val name = runsText(header?.optJSONObject("title")).ifEmpty { "Artist" }
        val desc = runsText(header?.optJSONObject("description"))
        val subs = runsText(header?.optJSONObject("subscriptionButton")?.optJSONObject("subscribeButtonRenderer")?.optJSONObject("longSubscriberCountText"))
        val listeners = runsText(header?.optJSONObject("monthlyListenerCount"))
        val thumb = bestThumb(header?.optJSONObject("thumbnail"))

        val tracks = JSONArray()
        val cards = JSONArray()
        collectBrowseItems(resp.optJSONObject("contents"), tracks, cards)

        val albums = JSONArray()
        val singles = JSONArray()
        val related = JSONArray()
        for (i in 0 until cards.length()) {
            val c = cards.getJSONObject(i)
            when (c.optString("kind")) {
                "artist" -> related.put(c)
                "album" -> if (c.optString("artist").contains("Single", true)) singles.put(c) else albums.put(c)
            }
        }

        val out = JSONObject().apply {
            put("artist_id", artistId)
            put("name", name)
            put("description", desc)
            put("subscribers", subs)
            put("monthly_listeners", listeners)
            put("thumbnail", thumb)
            put("top_songs", tracks)
            put("albums", albums)
            put("singles", singles)
            put("videos", JSONArray())
            put("related_artists", related)
        }
        cacheSet(cacheKey, out.toString())
        return out
    }

    fun getAlbum(albumId: String): JSONObject {
        val cacheKey = "album:$albumId"
        cacheGet(cacheKey, 900_000)?.let { return JSONObject(it) }
        val resp = innertubePost("browse", JSONObject().put("browseId", albumId))
        val tracks = JSONArray()
        val cards = JSONArray()
        collectBrowseItems(resp, tracks, cards)

        val detailHeader = resp.optJSONObject("contents")?.optJSONObject("twoColumnBrowseResultsRenderer")
            ?.optJSONArray("tabs")?.optJSONObject(0)?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents")?.optJSONObject(0)
            ?.optJSONObject("musicResponsiveHeaderRenderer")

        val title = runsText(detailHeader?.optJSONObject("title")).ifEmpty { "Album" }
        val subtitle = runsText(detailHeader?.optJSONObject("subtitle"))
        val thumb = bestThumb(detailHeader?.optJSONObject("thumbnail"))
        val artist = runsText(detailHeader?.optJSONObject("straplineTextOne")).ifEmpty {
            if (tracks.length() > 0) tracks.getJSONObject(0).optString("artist") else "Artist"
        }
        for (i in 0 until tracks.length()) {
            val tr = tracks.getJSONObject(i)
            if (tr.optString("album").isEmpty()) tr.put("album", title)
            if (tr.optString("album_id").isEmpty()) tr.put("album_id", albumId)
            if (tr.optString("thumbnail").isEmpty()) tr.put("thumbnail", thumb)
        }

        val relatedAlbums = JSONArray()
        for (i in 0 until cards.length()) {
            val c = cards.getJSONObject(i)
            if (c.optString("kind") == "album") relatedAlbums.put(c)
        }

        val out = JSONObject().apply {
            put("album_id", albumId)
            put("title", title)
            put("type", "Album")
            put("artist", artist)
            put("artist_id", "")
            put("year", Regex("\\b(19|20)\\d{2}\\b").find(subtitle)?.value ?: "")
            put("description", runsText(detailHeader?.optJSONObject("description")))
            put("track_count", tracks.length())
            put("duration", "")
            put("thumbnail", thumb)
            put("tracks", tracks)
            put("related_albums", relatedAlbums)
        }
        cacheSet(cacheKey, out.toString())
        return out
    }

    fun getYtPlaylist(browseId: String): JSONObject {
        val clean = browseId.removePrefix("VL")
        val cacheKey = "ytpl:$clean"
        cacheGet(cacheKey, 600_000)?.let { return JSONObject(it) }
        val resp = innertubePost("browse", JSONObject().put("browseId", "VL$clean"))
        val tracks = JSONArray()
        val cards = JSONArray()
        collectBrowseItems(resp, tracks, cards)

        val detailHeader = resp.optJSONObject("contents")?.optJSONObject("twoColumnBrowseResultsRenderer")
            ?.optJSONArray("tabs")?.optJSONObject(0)?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents")?.optJSONObject(0)
            ?.optJSONObject("musicResponsiveHeaderRenderer")

        val title = runsText(detailHeader?.optJSONObject("title")).ifEmpty { "Playlist" }
        val thumb = bestThumb(detailHeader?.optJSONObject("thumbnail")).ifEmpty {
            if (tracks.length() > 0) tracks.getJSONObject(0).optString("thumbnail") else ""
        }
        val author = runsText(detailHeader?.optJSONObject("straplineTextOne")).ifEmpty { "YouTube Music" }

        val out = JSONObject().apply {
            put("browse_id", clean)
            put("title", title)
            put("description", runsText(detailHeader?.optJSONObject("description")))
            put("author", author)
            put("track_count", tracks.length())
            put("duration", "")
            put("thumbnail", thumb)
            put("tracks", tracks)
            put("related_playlists", cards)
        }
        cacheSet(cacheKey, out.toString())
        return out
    }

    // -------------------- Watch Radio + Smart Learning Next-Song Algorithm --------------------

    fun getWatchRadio(videoId: String, limit: Int = 25): List<JSONObject> {
        val cacheKey = "watch:$videoId"
        cacheGet(cacheKey, 300_000)?.let { cached ->
            val arr = JSONArray(cached)
            return List(arr.length()) { arr.getJSONObject(it) }
        }
        val list = mutableListOf<JSONObject>()
        runCatching {
            val resp = innertubePost("next", JSONObject().put("videoId", videoId).put("isAudioOnly", true))
            val contents = resp.optJSONObject("contents")?.optJSONObject("singleColumnMusicWatchNextResultsRenderer")
                ?.optJSONObject("tabbedRenderer")?.optJSONObject("watchNextTabbedResultsRenderer")
                ?.optJSONArray("tabs")?.optJSONObject(0)?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")?.optJSONObject("musicQueueRenderer")
                ?.optJSONObject("content")?.optJSONObject("playlistPanelRenderer")
                ?.optJSONArray("contents") ?: JSONArray()

            for (i in 0 until contents.length()) {
                val pvr = contents.optJSONObject(i)?.optJSONObject("playlistPanelVideoRenderer") ?: continue
                val vid = pvr.optString("videoId")
                if (vid.isEmpty()) continue
                val title = runsText(pvr.optJSONObject("title"))
                val longBy = pvr.optJSONObject("longBylineText")?.optJSONArray("runs")
                val artist = longBy?.optJSONObject(0)?.optString("text")?.ifEmpty { null }
                    ?: runsText(pvr.optJSONObject("shortBylineText")).ifEmpty { "Unknown Artist" }
                val artistId = longBy?.optJSONObject(0)?.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
                val durStr = runsText(pvr.optJSONObject("lengthText"))
                val thumb = bestThumb(pvr.optJSONObject("thumbnail"), vid)
                list.add(JSONObject().apply {
                    put("video_id", vid)
                    put("title", title)
                    put("artist", artist)
                    put("artist_id", artistId)
                    put("album", "")
                    put("album_id", "")
                    put("duration", durStr)
                    put("duration_sec", parseDurationSec(durStr))
                    put("thumbnail", thumb)
                })
                if (list.size >= limit) break
            }
        }
        if (list.isNotEmpty()) {
            cacheSet(cacheKey, JSONArray(list).toString())
        }
        return list
    }

    fun getSmartNextTracks(videoId: String, db: SpotifyDbHelper, limit: Int = 25): JSONArray {
        val ctx = db.getLearningContext(videoId)
        val candidates = linkedMapOf<String, Pair<JSONObject, Double>>()

        val radio = getWatchRadio(videoId, 30)
        radio.forEachIndexed { idx, track ->
            val vid = track.optString("video_id")
            if (vid.isNotEmpty() && vid != videoId) {
                val baseRel = maxOf(1.0, 12.0 - idx * 0.35)
                candidates[vid] = track to baseRel
            }
        }

        // Inject positive-affinity learned tracks
        ctx.trackScores.forEach { (vid, sig) ->
            if (vid != videoId && sig.optDouble("affinity_score", 0.0) > 0.5 && !candidates.containsKey(vid)) {
                if (sig.optString("title").isNotEmpty()) {
                    candidates[vid] = sig to 3.0
                }
            }
        }

        // Blend in fresh discovery tracks from current trending charts so next songs stay new
        runCatching {
            val charts = getCharts("US")
            val chartTracks = charts.optJSONArray("tracks") ?: JSONArray()
            for (i in 0 until minOf(6, chartTracks.length())) {
                val tr = chartTracks.getJSONObject(i)
                val vid = tr.optString("video_id")
                if (vid.isNotEmpty() && vid != videoId && !candidates.containsKey(vid) && !ctx.recentIds.contains(vid)) {
                    candidates[vid] = tr to 4.2
                }
            }
        }

        val scored = candidates.map { (vid, pair) ->
            val (track, baseScore) = pair
            val primaryArtist = track.optString("artist").split(",").firstOrNull()?.trim()?.lowercase().orEmpty()
            val artistAff = (ctx.artistScores[primaryArtist] ?: 0.0) * 0.65
            val tSig = ctx.trackScores[vid]
            val trackAff = (tSig?.optDouble("affinity_score", 0.0) ?: 0.0) * 0.75
            val skipPen = (tSig?.optInt("skips", 0) ?: 0) * 3.0
            val transBoost = (ctx.transitions[vid] ?: 0.0) * 1.4
            val recentPen = if (ctx.recentIds.contains(vid)) 18.0 else 0.0
            val novelty = if (tSig == null) 1.5 else 0.0
            val score = baseScore + artistAff + trackAff + transBoost + novelty - skipPen - recentPen
            score to track
        }.sortedByDescending { it.first }

        // Diversity pass: prevent 3+ consecutive songs by same artist
        val ordered = mutableListOf<JSONObject>()
        val deferred = mutableListOf<JSONObject>()
        val lastArtists = mutableListOf<String>()

        for ((_, tr) in scored) {
            val art = tr.optString("artist").split(",").firstOrNull()?.trim()?.lowercase().orEmpty()
            if (lastArtists.size >= 2 && lastArtists[lastArtists.size - 1] == art && lastArtists[lastArtists.size - 2] == art) {
                deferred.add(tr)
                continue
            }
            ordered.add(tr)
            lastArtists.add(art)
            if (ordered.size >= limit) break
        }
        for (tr in deferred) {
            if (ordered.size >= limit) break
            ordered.add(tr)
        }
        return JSONArray(ordered)
    }

    fun getHome(country: String = "US", db: SpotifyDbHelper): JSONObject {
        val charts = getCharts(country)
        val moods = getMoods()
        val recent = db.getRecentHistory(12)

        val tracks = charts.optJSONArray("tracks") ?: JSONArray()
        val quickPicks = JSONArray().apply {
            for (i in 0 until minOf(6, tracks.length())) put(tracks.getJSONObject(i))
        }

        val featured = JSONArray()
        val moodList = moods.optJSONArray("Moods & moments") ?: JSONArray()
        for (i in 0 until minOf(2, moodList.length())) {
            val params = moodList.getJSONObject(i).optString("params")
            runCatching {
                val pls = getMoodPlaylists(params)
                for (j in 0 until minOf(4, pls.length())) featured.put(pls.getJSONObject(j))
            }
        }

        val seedVid = if (recent.length() > 0) {
            recent.getJSONObject(0).optString("video_id")
        } else if (tracks.length() > 0) {
            tracks.getJSONObject(0).optString("video_id")
        } else ""

        val madeForYou = if (seedVid.isNotEmpty()) getSmartNextTracks(seedVid, db, 12) else JSONArray()

        // Fresh new song suggestions based on current trending songs (excluding already-trending & recent)
        val excludeIds = mutableSetOf<String>()
        for (i in 0 until tracks.length()) excludeIds.add(tracks.getJSONObject(i).optString("video_id"))
        for (i in 0 until recent.length()) excludeIds.add(recent.getJSONObject(i).optString("video_id"))
        val trendingSuggestions = JSONArray()
        for (i in 0 until minOf(3, tracks.length())) {
            val seed = tracks.getJSONObject(i).optString("video_id")
            if (seed.isEmpty()) continue
            val related = getWatchRadio(seed, 10)
            for (cand in related) {
                val cvid = cand.optString("video_id")
                if (cvid.isNotEmpty() && !excludeIds.contains(cvid)) {
                    excludeIds.add(cvid)
                    trendingSuggestions.put(cand)
                }
                if (trendingSuggestions.length() >= 12) break
            }
            if (trendingSuggestions.length() >= 12) break
        }

        return JSONObject().apply {
            put("quick_picks", quickPicks)
            put("trending_tracks", tracks)
            put("trending_suggestions", trendingSuggestions)
            put("top_artists", charts.optJSONArray("artists") ?: JSONArray())
            put("chart_playlists", charts.optJSONArray("playlists") ?: JSONArray())
            put("featured_playlists", featured)
            put("made_for_you", madeForYou)
            put("moods", moods)
            put("countries", charts.optJSONArray("countries") ?: JSONArray())
            put("recently_played", recent)
        }
    }

    // -------------------- Lyrics via LRCLIB --------------------

    fun getLyrics(videoId: String, title: String, artist: String): JSONObject {
        val cacheKey = "lyrics:$videoId"
        cacheGet(cacheKey, 3600_000)?.let { return JSONObject(it) }

        val cleanTitle = title.replace(Regex("\\(.*?\\)|\\[.*?\\]"), "").trim()
        val cleanArtist = artist.split(",").firstOrNull()?.trim().orEmpty()
        val lines = JSONArray()
        var plain = ""
        var source = ""

        runCatching {
            val q = URLEncoder.encode("$cleanTitle $cleanArtist".trim(), "UTF-8")
            val req = Request.Builder()
                .url("https://lrclib.net/api/search?q=$q")
                .header("User-Agent", "SpotifyClone/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val arr = JSONArray(resp.body?.string() ?: "[]")
                    if (arr.length() > 0) {
                        val first = arr.getJSONObject(0)
                        val synced = first.optString("syncedLyrics")
                        plain = first.optString("plainLyrics")
                        if (synced.isNotEmpty()) {
                            source = "Synced LRC"
                            val pat = Regex("\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?](.*)")
                            synced.lines().forEach { line ->
                                pat.find(line)?.let { m ->
                                    val mins = m.groupValues[1].toInt()
                                    val secs = m.groupValues[2].toInt()
                                    val ms = m.groupValues[3].padEnd(3, '0').take(3).toInt()
                                    val timeSec = mins * 60.0 + secs + ms / 1000.0
                                    lines.put(JSONObject().put("time", timeSec).put("text", m.groupValues[4].trim()))
                                }
                            }
                        } else if (plain.isNotEmpty()) {
                            source = "LRCLIB"
                        }
                    }
                }
            }
        }

        val out = JSONObject().apply {
            put("video_id", videoId)
            put("synced", lines.length() > 0)
            put("lines", lines)
            put("plain", plain)
            put("source", source)
        }
        cacheSet(cacheKey, out.toString())
        return out
    }
}
