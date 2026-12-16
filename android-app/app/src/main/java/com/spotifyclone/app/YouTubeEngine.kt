package com.spotifyclone.app

import okhttp3.ConnectionPool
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
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class YouTubeEngine {

    companion object {
        const val TELUGU_CHART_PLAYLIST_ID = "PL4fGSI1pDJn5ALuqpEj_YZ8mEyw9WN8jd"
        const val HINDI_CHART_PLAYLIST_ID = "PL4fGSI1pDJn5RgLW0Sb_zECecWdH_4zOX"

        private val GOOGLE_WH_REGEX = Regex("=w\\d+-h\\d+")
        private val GOOGLE_S_REGEX = Regex("=s\\d+(?=[-&?]|$)")
        private val YTIMG_LOW_REGEX = Regex("/(default|mqdefault)\\.(jpg|webp)$")
        private val TITLE_NOISE_REGEX = Regex("\\s*[(\\[](?:official|lyrical|full|video|audio|hd|4k|from|feat\\.?|ft\\.?).*?[)\\]]", RegexOption.IGNORE_CASE)

        fun upgradeThumbUrl(url: String?): String {
            if (url.isNullOrBlank()) return ""
            var u = url.trim()
            if (u.startsWith("//")) u = "https:$u"
            if (u.contains("googleusercontent.com") || u.contains("ggpht.com")) {
                u = GOOGLE_WH_REGEX.replace(u, "=w720-h720")
                u = GOOGLE_S_REGEX.replace(u, "=s720")
            } else if (u.contains("i.ytimg.com/vi/") || u.contains("img.youtube.com/vi/")) {
                u = YTIMG_LOW_REGEX.replace(u, "/hqdefault.jpg")
            }
            return u
        }

        fun normalizeTitleKey(title: String): String {
            val cleaned = TITLE_NOISE_REGEX.replace(title, "")
                .lowercase()
                .replace(Regex("[^a-z0-9\\u0c00-\\u0c7f\\u0900-\\u097f]+"), " ")
                .trim()
            return cleaned
        }

        private val TELUGU_HINTS = listOf(
            "telugu", "tollywood", "devi sri prasad", "dsp", "thaman", "s. thaman", "ss thaman",
            "anirudh", "sid sriram", "anurag kulkarni", "ram miriyala", "bheems ceciroleo",
            "keeravani", "m.m. keeravani", "manisharma", "mani sharma", "harish jayaraj",
            "mickey j meyer", "gopi sundar", "vivek sagar", "hesam abdul", "hesham abdul",
            "mangli", "sunitha", "geetha madhuri", "sp balasubrahmanyam", "s.p. balasubrahmanyam",
            "chitra", "ks chitra", "k. s. chithra", "karthik", "chinmayi", "armann malik",
            "sai abhyankkar", "aditya music", "lahari music", "saregama telugu", "t-series telugu",
            "sony music south", "mango music", "geetha arts", "mythri movie", "sitara entertainments",
            "pushpa", "devara", "kalki", "rrr", "ala vaikunthapurramuloo", "guntur kaaram",
            "saaho", "baahubali", "hi nanna", "tillu", "hanuman", "salar", "salaar",
            "game changer", "og ", "daaku maharaaj", "sankranthiki", "thandel", "kubera",
            "court", "dude", "ranabaali", "jaabilamma", "premalo", "nuvvunte", "maate", "butta bomma",
            "srivalli", "oo antava", "naatu naatu", "samajavaragamana", "ramuloo", "inkem inkem",
            "yeshanagula", "chuttamalle", "fear song", "kurchi madathapetti", "suvarna",
            "kasarla shyam", "ramajogayya sastry", "chandrabose", "sirivennela", "ananta sriram",
            "shreya ghoshal", "ramya behara", "roll rida", "prudhvi chandra", "lv revanth"
        )

        private val HINDI_HINTS = listOf(
            "hindi", "bollywood", "arijit singh", "pritam", "a.r. rahman", "ar rahman",
            "vishal-shekhar", "vishal mishra", "sachin-jigar", "tanishk bagchi", "mithoon",
            "badshah", "yo yo honey singh", "jubin nautiyal", "atif aslam", "sonu nigam",
            "shaan", "kk", "mohit chauhan", "neha kakkar", "sunidhi chauhan", "kumar sanu",
            "udit narayan", "alka yagnik", "lata mangeshkar", "kishore kumar", "armaan malik",
            "darshan raval", "b praak", "jaani", "diljit dosanjh", "karan aujla", "ap dhillon",
            "anuv jain", "prateek kuhad", "t-series", "zee music", "yrf", "sony music india",
            "saregama music", "tips official", "aashiqui", "brahmastra", "animal", "jawan",
            "pathaan", "stree", "saiyara", "saiyaara", "dhurandhar", "ishq", "pyaar", "dil", "tum", "tera", "meri"
        )

        private fun detectLanguageScore(track: JSONObject): String {
            val text = buildString {
                append(track.optString("title")).append(' ')
                append(track.optString("artist")).append(' ')
                append(track.optString("album"))
            }.lowercase()
            if (text.any { it in '\u0C00'..'\u0C7F' }) return "telugu"
            if (text.any { it in '\u0900'..'\u097F' }) return "hindi"
            val tHits = TELUGU_HINTS.count { text.contains(it) }
            val hHits = HINDI_HINTS.count { text.contains(it) }
            return when {
                tHits > 0 && tHits >= hHits -> "telugu"
                hHits > 0 -> "hindi"
                else -> "other"
            }
        }
    }

    data class ResolvedStream(
        val videoId: String,
        val streamUrl: String,
        val mimeType: String,
        val ext: String,
        val bitrate: Int,
        val expiresAtMs: Long
    )

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val bgPool = Executors.newFixedThreadPool(4)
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
            if (bestUrl.isNotEmpty()) return upgradeThumbUrl(bestUrl)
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
                                put("thumbnail", upgradeThumbUrl(item.thumbnails.maxByOrNull { it.width * it.height }?.url)
                                    .ifEmpty { "https://i.ytimg.com/vi/$vid/hqdefault.jpg" })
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
                                put("thumbnail", upgradeThumbUrl(item.thumbnails.maxByOrNull { it.width * it.height }?.url))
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
                                    put("thumbnail", upgradeThumbUrl(item.thumbnails.maxByOrNull { it.width * it.height }?.url))
                                })
                            } else {
                                target.put(JSONObject().apply {
                                    put("kind", "playlist")
                                    put("browse_id", pid)
                                    put("title", item.name)
                                    put("author", item.uploaderName ?: "YouTube Music")
                                    put("thumbnail", upgradeThumbUrl(item.thumbnails.maxByOrNull { it.width * it.height }?.url))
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
                val fSongs = bgPool.submit(Callable { runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS, songs, 12) })
                val fArtists = bgPool.submit(Callable { runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_ARTISTS, artists, 6) })
                val fAlbums = bgPool.submit(Callable { runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS, albums, 6) })
                val fPls = bgPool.submit(Callable { runExtractor(YoutubeSearchQueryHandlerFactory.MUSIC_PLAYLISTS, playlists, 6) })
                runCatching { fSongs.get() }
                runCatching { fArtists.get() }
                runCatching { fAlbums.get() }
                runCatching { fPls.get() }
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

    private fun deduplicateTracks(list: List<JSONObject>): List<JSONObject> {
        val seenIds = mutableSetOf<String>()
        val seenTitles = mutableSetOf<String>()
        val out = mutableListOf<JSONObject>()
        for (tr in list) {
            val vid = tr.optString("video_id")
            if (vid.isEmpty() || !seenIds.add(vid)) continue
            val tKey = normalizeTitleKey(tr.optString("title"))
            if (tKey.isNotEmpty() && !seenTitles.add(tKey)) continue
            out.add(tr)
        }
        return out
    }

    fun getRegionalLanguageTracks(languagePriority: String = "telugu_hindi"): List<JSONObject> {
        val cacheKey = "regional:$languagePriority"
        cacheGet(cacheKey, 1_200_000)?.let { cached ->
            val arr = JSONArray(cached)
            return List(arr.length()) { arr.getJSONObject(it) }
        }

        val fTeluguPl = bgPool.submit(Callable {
            runCatching { getYtPlaylist(TELUGU_CHART_PLAYLIST_ID).optJSONArray("tracks") ?: JSONArray() }.getOrDefault(JSONArray())
        })
        val fTeluguSearch = bgPool.submit(Callable {
            runCatching { search("Latest Telugu Hit Songs", "songs", 15).optJSONArray("songs") ?: JSONArray() }.getOrDefault(JSONArray())
        })
        val fHindiPl = bgPool.submit(Callable {
            if (languagePriority == "telugu_only") JSONArray()
            else runCatching { getYtPlaylist(HINDI_CHART_PLAYLIST_ID).optJSONArray("tracks") ?: JSONArray() }.getOrDefault(JSONArray())
        })

        val teluguRaw = mutableListOf<JSONObject>()
        val tPlArr = fTeluguPl.get()
        for (i in 0 until tPlArr.length()) teluguRaw.add(tPlArr.getJSONObject(i))
        val tSearchArr = fTeluguSearch.get()
        for (i in 0 until tSearchArr.length()) teluguRaw.add(tSearchArr.getJSONObject(i))
        val teluguClean = deduplicateTracks(teluguRaw)

        val hindiRaw = mutableListOf<JSONObject>()
        val hPlArr = fHindiPl.get()
        for (i in 0 until hPlArr.length()) hindiRaw.add(hPlArr.getJSONObject(i))
        val hindiClean = deduplicateTracks(hindiRaw)

        val combined = when (languagePriority) {
            "telugu_only" -> teluguClean.take(25)
            "hindi_telugu" -> deduplicateTracks(hindiClean.take(15) + teluguClean.take(10))
            else -> deduplicateTracks(teluguClean.take(16) + hindiClean.take(8))
        }
        if (combined.isNotEmpty()) {
            cacheSet(cacheKey, JSONArray(combined).toString())
        }
        return combined
    }

    fun getCharts(country: String = "IN", languagePriority: String = "telugu_hindi"): JSONObject {
        val cacheKey = "charts:$country:$languagePriority"
        cacheGet(cacheKey, 900_000)?.let { return JSONObject(it) }

        val resp = innertubePost("browse", JSONObject().put("browseId", "FEmusic_charts"), country)
        val rawTracks = JSONArray()
        val cards = JSONArray()
        collectBrowseItems(resp, rawTracks, cards)

        val artists = JSONArray()
        val rawPlaylists = mutableListOf<JSONObject>()
        for (i in 0 until cards.length()) {
            val c = cards.getJSONObject(i)
            when (c.optString("kind")) {
                "artist" -> artists.put(c)
                "playlist" -> rawPlaylists.add(c)
            }
        }

        // Prioritize Telugu then Hindi playlists in charts when in India or Telugu/Hindi mode
        val sortedPlaylists = if (country == "IN" || languagePriority != "region") {
            val teluguPls = rawPlaylists.filter { it.optString("title").contains("Telugu", true) || it.optString("browse_id") == TELUGU_CHART_PLAYLIST_ID }
            val hindiPls = rawPlaylists.filter { it.optString("title").contains("Hindi", true) || it.optString("browse_id") == HINDI_CHART_PLAYLIST_ID }
            val others = rawPlaylists.filter { it !in teluguPls && it !in hindiPls }
            teluguPls + hindiPls + others
        } else {
            rawPlaylists
        }
        val playlists = JSONArray(sortedPlaylists)

        val trackList = mutableListOf<JSONObject>()
        if (languagePriority != "region" && (country == "IN" || languagePriority == "telugu_hindi" || languagePriority == "telugu_only" || languagePriority == "hindi_telugu")) {
            trackList.addAll(getRegionalLanguageTracks(languagePriority))
        }
        if (trackList.isEmpty()) {
            for (i in 0 until rawTracks.length()) trackList.add(rawTracks.getJSONObject(i))
        }
        if (trackList.isEmpty() && playlists.length() > 0) {
            val topPlId = playlists.getJSONObject(0).optString("browse_id")
            if (topPlId.isNotEmpty()) {
                runCatching {
                    val pl = getYtPlaylist(topPlId)
                    val plTracks = pl.optJSONArray("tracks") ?: JSONArray()
                    for (i in 0 until minOf(plTracks.length(), 25)) {
                        trackList.add(plTracks.getJSONObject(i))
                    }
                }
            }
        }

        val tracks = JSONArray(deduplicateTracks(trackList))
        val out = JSONObject().apply {
            put("country", country)
            put("countries", JSONArray(listOf("IN", "US", "GB", "CA", "AU", "JP", "KR", "DE", "FR", "BR", "ZZ")))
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

    private fun tokenizeVibe(text: String): Set<String> {
        val stop = setOf("the", "from", "song", "songs", "video", "audio", "official", "full", "lyrical", "with", "and", "feat")
        return text.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && !stop.contains(it) }
            .toSet()
    }

    fun getSmartNextTracks(videoId: String, db: SpotifyDbHelper, limit: Int = 25): JSONArray {
        val ctx = db.getLearningContext(videoId)
        val candidates = linkedMapOf<String, Pair<JSONObject, Double>>()
        val veryRecentSet = ctx.recentIds.take(14).toSet()
        val recentSet = ctx.recentIds.toSet()

        // 1. Parallel Candidate Generation: current track radio + top listening-history seed radios + regional Telugu/Hindi discovery
        val fMainRadio = bgPool.submit(Callable { getWatchRadio(videoId, 28) })
        val seedFutures = ctx.topAffinitySeeds.take(2).map { seed ->
            bgPool.submit(Callable { getWatchRadio(seed, 12) })
        }
        val fRegional = bgPool.submit(Callable {
            runCatching { getRegionalLanguageTracks(ctx.languagePriority) }.getOrDefault(emptyList())
        })

        val mainRadio = runCatching { fMainRadio.get() }.getOrDefault(emptyList())
        mainRadio.forEachIndexed { idx, track ->
            val vid = track.optString("video_id")
            if (vid.isNotEmpty() && vid != videoId) {
                val baseRel = maxOf(1.5, 13.0 - idx * 0.35)
                candidates[vid] = track to baseRel
            }
        }

        // Taste-profile radio seeded from user's listening history & liked tracks
        seedFutures.forEachIndexed { sIdx, fut ->
            val seedList = runCatching { fut.get() }.getOrDefault(emptyList())
            val seedWeight = if (sIdx == 0) 8.0 else 6.5
            seedList.forEachIndexed { idx, track ->
                val vid = track.optString("video_id")
                if (vid.isNotEmpty() && vid != videoId) {
                    val rel = maxOf(1.0, seedWeight - idx * 0.35)
                    val existing = candidates[vid]
                    if (existing == null) {
                        candidates[vid] = track to rel
                    } else {
                        // Track appears in BOTH current radio AND user's history taste neighborhood -> strong match!
                        candidates[vid] = existing.first to (existing.second + rel * 0.45)
                    }
                }
            }
        }

        // Inject positive-affinity learned / liked tracks for occasional comfort rediscovery
        ctx.trackScores.forEach { (vid, sig) ->
            val aff = sig.optDouble("affinity_score", 0.0)
            if (vid != videoId && (aff > 1.0 || ctx.likedIds.contains(vid)) && !candidates.containsKey(vid) && !veryRecentSet.contains(vid)) {
                if (sig.optString("title").isNotEmpty()) {
                    candidates[vid] = sig to 3.5
                }
            }
        }

        // Regional Telugu-first + Hindi-next discovery tracks
        val regional = runCatching { fRegional.get() }.getOrDefault(emptyList())
        regional.take(14).forEachIndexed { idx, tr ->
            val vid = tr.optString("video_id")
            if (vid.isNotEmpty() && vid != videoId && !veryRecentSet.contains(vid)) {
                val existing = candidates[vid]
                if (existing == null) {
                    candidates[vid] = tr to maxOf(1.5, 5.2 - idx * 0.2)
                } else {
                    candidates[vid] = existing.first to (existing.second + 1.2)
                }
            }
        }

        // Compute user's dynamic language taste from recent history
        var recentTeluguCount = 0
        var recentHindiCount = 0
        val recentVibeTokens = mutableSetOf<String>()
        ctx.recentTracksMeta.forEach { meta ->
            when (detectLanguageScore(meta)) {
                "telugu" -> recentTeluguCount++
                "hindi" -> recentHindiCount++
            }
            recentVibeTokens.addAll(tokenizeVibe(meta.optString("title") + " " + meta.optString("artist")))
        }
        val mainSeedLang = mainRadio.firstOrNull()?.let { detectLanguageScore(it) } ?: "other"

        // 2. Spotify-style Multi-Factor Scoring
        val scored = candidates.map { (vid, pair) ->
            val (track, baseScore) = pair
            val artists = track.optString("artist")
                .split(",", "&", "feat.", "ft.")
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }

            var artistAff = 0.0
            var followedBonus = 0.0
            artists.forEachIndexed { idx, art ->
                val w = if (idx == 0) 0.75 else 0.45
                artistAff += (ctx.artistScores[art] ?: 0.0) * w
                if (ctx.followedArtists.contains(art)) followedBonus = 4.0
            }

            val tSig = ctx.trackScores[vid]
            val trackAff = (tSig?.optDouble("affinity_score", 0.0) ?: 0.0) * 0.75
            val comp = tSig?.optInt("completions", 0) ?: 0
            val skips = tSig?.optInt("skips", 0) ?: 0
            val completionRateBonus = if (comp + skips > 0) ((comp.toDouble() / (comp + skips)) - 0.5) * 4.0 else 0.0
            val skipPen = skips * 4.5
            val likeBonus = if (ctx.likedIds.contains(vid)) 3.5 else 0.0
            val histBoost = minOf(5.0, (ctx.historyTrackBoosts[vid] ?: 0.0) * 1.4)
            val transBoost = (ctx.transitions[vid] ?: 0.0) * 1.8

            val lang = detectLanguageScore(track)
            val langBoost = when (ctx.languagePriority) {
                "telugu_only" -> if (lang == "telugu") 6.0 else -3.0
                "hindi_telugu" -> when (lang) {
                    "hindi" -> 4.2 + minOf(2.0, recentHindiCount * 0.35)
                    "telugu" -> 2.4 + minOf(1.5, recentTeluguCount * 0.25)
                    else -> 0.0
                }
                "region" -> 0.0
                else -> when (lang) { // "telugu_hindi" default: Telugu top priority, Hindi next
                    "telugu" -> 4.8 + minOf(2.5, recentTeluguCount * 0.35)
                    "hindi" -> 2.2 + minOf(1.8, recentHindiCount * 0.25)
                    else -> if (mainSeedLang == "other") 1.5 else -0.5
                }
            }

            val candTokens = tokenizeVibe(track.optString("title") + " " + track.optString("artist"))
            val overlap = candTokens.intersect(recentVibeTokens).size
            val vibeBoost = minOf(3.0, overlap * 0.8)

            val recentPen = when {
                veryRecentSet.contains(vid) -> 28.0
                recentSet.contains(vid) -> 9.0
                else -> 0.0
            }
            val novelty = if (tSig == null && !recentSet.contains(vid)) 1.8 else 0.0

            val score = baseScore + artistAff + followedBonus + trackAff + completionRateBonus +
                likeBonus + histBoost + transBoost + langBoost + vibeBoost + novelty - skipPen - recentPen
            score to track
        }.sortedByDescending { it.first }

        // 3. Deduplication + Spotify-style Artist Diversity Pass (no back-to-back same artist, cap per artist)
        val ordered = mutableListOf<JSONObject>()
        val deferred = mutableListOf<JSONObject>()
        val seenTitles = mutableSetOf<String>()
        val artistCounts = mutableMapOf<String, Int>()
        var lastArtist = ""

        for ((_, tr) in scored) {
            val tKey = normalizeTitleKey(tr.optString("title"))
            if (tKey.isNotEmpty() && !seenTitles.add(tKey)) continue

            val art = tr.optString("artist").split(",").firstOrNull()?.trim()?.lowercase().orEmpty()
            val cnt = artistCounts[art] ?: 0
            if (art.isNotEmpty() && (art == lastArtist || cnt >= 3)) {
                deferred.add(tr)
                continue
            }
            ordered.add(tr)
            if (art.isNotEmpty()) {
                lastArtist = art
                artistCounts[art] = cnt + 1
            }
            if (ordered.size >= limit) break
        }
        for (tr in deferred) {
            if (ordered.size >= limit) break
            ordered.add(tr)
        }
        return JSONArray(ordered)
    }

    fun getHome(country: String = "IN", db: SpotifyDbHelper): JSONObject {
        val profile = db.getProfile()
        val settings = profile.optJSONObject("settings") ?: SpotifyDbHelper.DEFAULT_SETTINGS
        val langPriority = settings.optString("language_priority", "telugu_hindi")

        val fCharts = bgPool.submit(Callable { getCharts(country, langPriority) })
        val fMoods = bgPool.submit(Callable { getMoods() })
        val fRegional = bgPool.submit(Callable {
            if (langPriority != "region" || country == "IN") getRegionalLanguageTracks(langPriority)
            else emptyList()
        })
        val fTeluguPlaylists = bgPool.submit(Callable {
            if (langPriority != "region" || country == "IN") {
                runCatching { search("Telugu Hit Songs Playlist", "playlists", 6).optJSONArray("playlists") ?: JSONArray() }
                    .getOrDefault(JSONArray())
            } else JSONArray()
        })
        val fHindiPlaylists = bgPool.submit(Callable {
            if (langPriority != "region" && langPriority != "telugu_only") {
                runCatching { search("Hindi Hit Songs Playlist", "playlists", 4).optJSONArray("playlists") ?: JSONArray() }
                    .getOrDefault(JSONArray())
            } else JSONArray()
        })

        val recent = db.getRecentHistory(12)
        val charts = runCatching { fCharts.get() }.getOrDefault(JSONObject())
        val moods = runCatching { fMoods.get() }.getOrDefault(JSONObject())
        val regional = runCatching { fRegional.get() }.getOrDefault(emptyList())

        val chartTracks = charts.optJSONArray("tracks") ?: JSONArray()
        val trendingList = mutableListOf<JSONObject>()
        trendingList.addAll(regional)
        for (i in 0 until chartTracks.length()) trendingList.add(chartTracks.getJSONObject(i))
        val tracks = JSONArray(deduplicateTracks(trendingList))

        // Quick Picks: blend user's top affinity/recent vibe + top Telugu hits + Hindi hit
        val quickList = mutableListOf<JSONObject>()
        for (i in 0 until minOf(6, tracks.length())) quickList.add(tracks.getJSONObject(i))
        val quickPicks = JSONArray(quickList)

        // Featured Playlists: Telugu hit playlists first, Hindi next, then Mood playlists
        val featuredList = mutableListOf<JSONObject>()
        val seenPlIds = mutableSetOf<String>()
        fun addPl(pl: JSONObject) {
            val bid = pl.optString("browse_id")
            if (bid.isNotEmpty() && seenPlIds.add(bid)) featuredList.add(pl)
        }
        val chartPls = charts.optJSONArray("playlists") ?: JSONArray()
        for (i in 0 until chartPls.length()) {
            val p = chartPls.getJSONObject(i)
            if (p.optString("title").contains("Telugu", true)) addPl(p)
        }
        val telPls = runCatching { fTeluguPlaylists.get() }.getOrDefault(JSONArray())
        for (i in 0 until minOf(5, telPls.length())) addPl(telPls.getJSONObject(i))

        for (i in 0 until chartPls.length()) {
            val p = chartPls.getJSONObject(i)
            if (p.optString("title").contains("Hindi", true)) addPl(p)
        }
        val hinPls = runCatching { fHindiPlaylists.get() }.getOrDefault(JSONArray())
        for (i in 0 until minOf(3, hinPls.length())) addPl(hinPls.getJSONObject(i))

        val moodList = moods.optJSONArray("Moods & moments") ?: JSONArray()
        for (i in 0 until minOf(2, moodList.length())) {
            val params = moodList.getJSONObject(i).optString("params")
            runCatching {
                val pls = getMoodPlaylists(params)
                for (j in 0 until minOf(3, pls.length())) addPl(pls.getJSONObject(j))
            }
        }
        val featured = JSONArray(featuredList.take(16))

        val seedVid = if (recent.length() > 0) {
            recent.getJSONObject(0).optString("video_id")
        } else if (tracks.length() > 0) {
            tracks.getJSONObject(0).optString("video_id")
        } else ""

        val madeForYouFuture = bgPool.submit(Callable {
            if (seedVid.isNotEmpty()) getSmartNextTracks(seedVid, db, 12) else JSONArray()
        })

        // Fresh new song suggestions based on current Telugu/Hindi trending songs (in parallel)
        val excludeIds = mutableSetOf<String>()
        for (i in 0 until tracks.length()) excludeIds.add(tracks.getJSONObject(i).optString("video_id"))
        for (i in 0 until recent.length()) excludeIds.add(recent.getJSONObject(i).optString("video_id"))

        val radioSeeds = (0 until minOf(3, tracks.length())).mapNotNull { i ->
            tracks.getJSONObject(i).optString("video_id").takeIf { it.isNotEmpty() }
        }
        val radioFutures = radioSeeds.map { seed -> bgPool.submit(Callable { getWatchRadio(seed, 10) }) }
        val trendingSuggestions = JSONArray()
        val seenSuggTitles = mutableSetOf<String>()
        for (fut in radioFutures) {
            val related = runCatching { fut.get() }.getOrDefault(emptyList())
            for (cand in related) {
                val cvid = cand.optString("video_id")
                val tKey = normalizeTitleKey(cand.optString("title"))
                if (cvid.isNotEmpty() && !excludeIds.contains(cvid) && (tKey.isEmpty() || seenSuggTitles.add(tKey))) {
                    excludeIds.add(cvid)
                    trendingSuggestions.put(cand)
                }
                if (trendingSuggestions.length() >= 12) break
            }
            if (trendingSuggestions.length() >= 12) break
        }

        val madeForYou = runCatching { madeForYouFuture.get() }.getOrDefault(JSONArray())

        return JSONObject().apply {
            put("quick_picks", quickPicks)
            put("trending_tracks", tracks)
            put("trending_suggestions", trendingSuggestions)
            put("top_artists", charts.optJSONArray("artists") ?: JSONArray())
            put("chart_playlists", chartPls)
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
