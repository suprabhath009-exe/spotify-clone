package com.spotifyclone.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class SpotifyDbHelper(context: Context) :
    SQLiteOpenHelper(context, "spotify_clone.db", null, 2) {

    val downloadsDir: File = File(context.filesDir, "downloads").apply { mkdirs() }

    companion object {
        val DEFAULT_SETTINGS = JSONObject().apply {
            put("audio_quality", "high")
            put("crossfade_seconds", 0)
            put("gapless", true)
            put("autoplay", true)
            put("normalize_volume", true)
            put("eq_enabled", false)
            put("eq_preset", "Flat")
            put("eq_bands", JSONArray(List(10) { 0 }))
            put("playback_speed", 1.0)
            put("compact_library", false)
            put("country", "IN")
            put("language_priority", "telugu_hindi")
        }

        private val SIGNAL_WEIGHTS = mapOf(
            "complete" to (2.5 to 2.0),
            "like" to (4.5 to 3.5),
            "unlike" to (-3.0 to -1.5),
            "playlist_add" to (3.5 to 2.5),
            "repeat" to (3.0 to 2.0),
            "skip" to (-3.0 to -1.2),
            "play" to (0.6 to 0.5)
        )
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS user_profile (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                display_name TEXT NOT NULL DEFAULT 'Music Lover',
                avatar_color TEXT NOT NULL DEFAULT '#1DB954',
                plan_name TEXT NOT NULL DEFAULT 'Premium',
                settings_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlists (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                cover_url TEXT NOT NULL DEFAULT '',
                folder_name TEXT NOT NULL DEFAULT '',
                is_pinned INTEGER NOT NULL DEFAULT 0,
                is_public INTEGER NOT NULL DEFAULT 1,
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlist_tracks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                playlist_id TEXT NOT NULL,
                video_id TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                artist_id TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                album_id TEXT NOT NULL DEFAULT '',
                duration TEXT NOT NULL DEFAULT '',
                duration_sec INTEGER NOT NULL DEFAULT 0,
                thumbnail TEXT NOT NULL DEFAULT '',
                position INTEGER NOT NULL DEFAULT 0,
                added_at REAL NOT NULL,
                FOREIGN KEY (playlist_id) REFERENCES playlists(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS liked_tracks (
                video_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                artist_id TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                album_id TEXT NOT NULL DEFAULT '',
                duration TEXT NOT NULL DEFAULT '',
                duration_sec INTEGER NOT NULL DEFAULT 0,
                thumbnail TEXT NOT NULL DEFAULT '',
                added_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saved_albums (
                album_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                artist_id TEXT NOT NULL DEFAULT '',
                year TEXT NOT NULL DEFAULT '',
                thumbnail TEXT NOT NULL DEFAULT '',
                saved_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS followed_artists (
                artist_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                thumbnail TEXT NOT NULL DEFAULT '',
                subscribers TEXT NOT NULL DEFAULT '',
                followed_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saved_playlists (
                browse_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                author TEXT NOT NULL DEFAULT 'YouTube Music',
                thumbnail TEXT NOT NULL DEFAULT '',
                track_count TEXT NOT NULL DEFAULT '',
                is_pinned INTEGER NOT NULL DEFAULT 0,
                saved_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS play_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                video_id TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                artist_id TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                album_id TEXT NOT NULL DEFAULT '',
                duration TEXT NOT NULL DEFAULT '',
                duration_sec INTEGER NOT NULL DEFAULT 0,
                thumbnail TEXT NOT NULL DEFAULT '',
                context_type TEXT NOT NULL DEFAULT '',
                context_id TEXT NOT NULL DEFAULT '',
                played_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS downloads (
                video_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                artist_id TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                album_id TEXT NOT NULL DEFAULT '',
                duration TEXT NOT NULL DEFAULT '',
                duration_sec INTEGER NOT NULL DEFAULT 0,
                thumbnail TEXT NOT NULL DEFAULT '',
                file_path TEXT NOT NULL,
                mime_type TEXT NOT NULL DEFAULT 'audio/mp4',
                file_size INTEGER NOT NULL DEFAULT 0,
                downloaded_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS artist_affinity (
                artist TEXT PRIMARY KEY,
                artist_id TEXT NOT NULL DEFAULT '',
                score REAL NOT NULL DEFAULT 0.0,
                updated_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS track_signals (
                video_id TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                artist TEXT NOT NULL DEFAULT '',
                artist_id TEXT NOT NULL DEFAULT '',
                album TEXT NOT NULL DEFAULT '',
                album_id TEXT NOT NULL DEFAULT '',
                duration TEXT NOT NULL DEFAULT '',
                duration_sec INTEGER NOT NULL DEFAULT 0,
                thumbnail TEXT NOT NULL DEFAULT '',
                affinity_score REAL NOT NULL DEFAULT 0.0,
                completions INTEGER NOT NULL DEFAULT 0,
                skips INTEGER NOT NULL DEFAULT 0,
                updated_at REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS track_transitions (
                prev_video_id TEXT NOT NULL,
                next_video_id TEXT NOT NULL,
                weight REAL NOT NULL DEFAULT 1.0,
                updated_at REAL NOT NULL,
                PRIMARY KEY (prev_video_id, next_video_id)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playback_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                track_json TEXT NOT NULL DEFAULT '{}',
                position_sec REAL NOT NULL DEFAULT 0.0,
                duration_sec REAL NOT NULL DEFAULT 0.0,
                context_json TEXT NOT NULL DEFAULT '{}',
                updated_at REAL NOT NULL DEFAULT 0.0
            )
            """.trimIndent()
        )

        db.execSQL(
            "INSERT OR IGNORE INTO user_profile (id, display_name, avatar_color, plan_name, settings_json) VALUES (1, ?, ?, ?, ?)",
            arrayOf("Music Lover", "#1DB954", "Premium", DEFAULT_SETTINGS.toString())
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playback_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                track_json TEXT NOT NULL DEFAULT '{}',
                position_sec REAL NOT NULL DEFAULT 0.0,
                duration_sec REAL NOT NULL DEFAULT 0.0,
                context_json TEXT NOT NULL DEFAULT '{}',
                updated_at REAL NOT NULL DEFAULT 0.0
            )
            """.trimIndent()
        )
    }

    fun savePlaybackState(track: JSONObject, positionSec: Double, durationSec: Double, contextMeta: JSONObject? = null) {
        val vid = track.optString("video_id")
        if (vid.isEmpty()) return
        writableDatabase.insertWithOnConflict(
            "playback_state",
            null,
            ContentValues().apply {
                put("id", 1)
                put("track_json", track.toString())
                put("position_sec", positionSec.coerceAtLeast(0.0))
                put("duration_sec", durationSec.coerceAtLeast(0.0))
                put("context_json", (contextMeta ?: JSONObject()).toString())
                put("updated_at", nowSec())
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun getPlaybackState(): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM playback_state WHERE id = 1", null).use { c ->
            if (!c.moveToFirst()) return null
            val track = runCatching { JSONObject(c.getString(c.getColumnIndexOrThrow("track_json"))) }.getOrNull() ?: return null
            if (track.optString("video_id").isEmpty()) return null
            val ctx = runCatching { JSONObject(c.getString(c.getColumnIndexOrThrow("context_json"))) }.getOrDefault(JSONObject())
            return JSONObject().apply {
                put("track", track)
                put("currentTime", c.getDouble(c.getColumnIndexOrThrow("position_sec")))
                put("duration", c.getDouble(c.getColumnIndexOrThrow("duration_sec")))
                put("contextMeta", ctx)
                put("updatedAt", c.getDouble(c.getColumnIndexOrThrow("updated_at")))
            }
        }
    }

    private fun nowSec(): Double = System.currentTimeMillis() / 1000.0

    fun getProfile(): JSONObject {
        val db = readableDatabase
        db.rawQuery("SELECT * FROM user_profile WHERE id = 1", null).use { c ->
            if (!c.moveToFirst()) return JSONObject()
            val stored = runCatching { JSONObject(c.getString(c.getColumnIndexOrThrow("settings_json"))) }
                .getOrDefault(JSONObject())
            val merged = JSONObject(DEFAULT_SETTINGS.toString())
            val keys = stored.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                merged.put(k, stored.get(k))
            }
            // Migrate untouched legacy default ("US" without language_priority) to India + Telugu/Hindi priority
            if (!stored.has("language_priority") && stored.optString("country") == "US") {
                merged.put("country", "IN")
                merged.put("language_priority", "telugu_hindi")
            }
            return JSONObject().apply {
                put("display_name", c.getString(c.getColumnIndexOrThrow("display_name")))
                put("avatar_color", c.getString(c.getColumnIndexOrThrow("avatar_color")))
                put("plan_name", c.getString(c.getColumnIndexOrThrow("plan_name")))
                put("settings", merged)
            }
        }
    }

    fun updateProfile(payload: JSONObject): JSONObject {
        val cur = getProfile()
        val name = payload.optString("display_name").takeIf { it.isNotBlank() } ?: cur.optString("display_name")
        val color = payload.optString("avatar_color").takeIf { it.isNotBlank() } ?: cur.optString("avatar_color")
        val curSettings = cur.optJSONObject("settings") ?: JSONObject()
        val patchSettings = payload.optJSONObject("settings")
        if (patchSettings != null) {
            val keys = patchSettings.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                curSettings.put(k, patchSettings.get(k))
            }
        }
        val cv = ContentValues().apply {
            put("display_name", name)
            put("avatar_color", color)
            put("settings_json", curSettings.toString())
        }
        writableDatabase.update("user_profile", cv, "id = 1", null)
        return getProfile()
    }

    fun listPlaylists(): JSONArray {
        val arr = JSONArray()
        val sql = """
            SELECT p.*, COUNT(pt.id) AS track_count,
                   COALESCE(
                       NULLIF(p.cover_url, ''),
                       (SELECT pt2.thumbnail FROM playlist_tracks pt2 WHERE pt2.playlist_id = p.id AND pt2.thumbnail != '' ORDER BY pt2.position ASC LIMIT 1),
                       ''
                   ) AS resolved_cover
            FROM playlists p
            LEFT JOIN playlist_tracks pt ON pt.playlist_id = p.id
            GROUP BY p.id
            ORDER BY p.is_pinned DESC, p.updated_at DESC
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.getString(c.getColumnIndexOrThrow("id")))
                        put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        put("description", c.getString(c.getColumnIndexOrThrow("description")))
                        put("cover_url", c.getString(c.getColumnIndexOrThrow("resolved_cover")))
                        put("custom_cover_url", c.getString(c.getColumnIndexOrThrow("cover_url")))
                        put("folder_name", c.getString(c.getColumnIndexOrThrow("folder_name")))
                        put("is_pinned", c.getInt(c.getColumnIndexOrThrow("is_pinned")) == 1)
                        put("is_public", c.getInt(c.getColumnIndexOrThrow("is_public")) == 1)
                        put("track_count", c.getInt(c.getColumnIndexOrThrow("track_count")))
                        put("created_at", c.getDouble(c.getColumnIndexOrThrow("created_at")))
                        put("updated_at", c.getDouble(c.getColumnIndexOrThrow("updated_at")))
                    }
                )
            }
        }
        return arr
    }

    fun createPlaylist(payload: JSONObject): JSONObject? {
        val id = UUID.randomUUID().toString().take(12)
        val now = nowSec()
        val cv = ContentValues().apply {
            put("id", id)
            put("title", payload.optString("title").trim().ifEmpty { "New Playlist" })
            put("description", payload.optString("description"))
            put("cover_url", payload.optString("cover_url"))
            put("folder_name", payload.optString("folder_name"))
            put("is_pinned", 0)
            put("is_public", 1)
            put("created_at", now)
            put("updated_at", now)
        }
        writableDatabase.insert("playlists", null, cv)
        return getPlaylist(id)
    }

    fun getPlaylist(id: String): JSONObject? {
        val db = readableDatabase
        var result: JSONObject? = null
        db.rawQuery("SELECT * FROM playlists WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            result = JSONObject().apply {
                put("id", c.getString(c.getColumnIndexOrThrow("id")))
                put("title", c.getString(c.getColumnIndexOrThrow("title")))
                put("description", c.getString(c.getColumnIndexOrThrow("description")))
                put("custom_cover_url", c.getString(c.getColumnIndexOrThrow("cover_url")))
                put("folder_name", c.getString(c.getColumnIndexOrThrow("folder_name")))
                put("is_pinned", c.getInt(c.getColumnIndexOrThrow("is_pinned")) == 1)
                put("is_public", c.getInt(c.getColumnIndexOrThrow("is_public")) == 1)
                put("created_at", c.getDouble(c.getColumnIndexOrThrow("created_at")))
                put("updated_at", c.getDouble(c.getColumnIndexOrThrow("updated_at")))
            }
        }
        val tracks = JSONArray()
        var firstThumb = ""
        var totalSec = 0
        db.rawQuery(
            "SELECT * FROM playlist_tracks WHERE playlist_id = ? ORDER BY position ASC, added_at ASC",
            arrayOf(id)
        ).use { tc ->
            while (tc.moveToNext()) {
                val thumb = tc.getString(tc.getColumnIndexOrThrow("thumbnail"))
                if (firstThumb.isEmpty() && thumb.isNotEmpty()) firstThumb = thumb
                val dur = tc.getInt(tc.getColumnIndexOrThrow("duration_sec"))
                totalSec += dur
                tracks.put(
                    JSONObject().apply {
                        put("id", tc.getInt(tc.getColumnIndexOrThrow("id")))
                        put("playlist_id", tc.getString(tc.getColumnIndexOrThrow("playlist_id")))
                        put("video_id", tc.getString(tc.getColumnIndexOrThrow("video_id")))
                        put("title", tc.getString(tc.getColumnIndexOrThrow("title")))
                        put("artist", tc.getString(tc.getColumnIndexOrThrow("artist")))
                        put("artist_id", tc.getString(tc.getColumnIndexOrThrow("artist_id")))
                        put("album", tc.getString(tc.getColumnIndexOrThrow("album")))
                        put("album_id", tc.getString(tc.getColumnIndexOrThrow("album_id")))
                        put("duration", tc.getString(tc.getColumnIndexOrThrow("duration")))
                        put("duration_sec", dur)
                        put("thumbnail", thumb)
                    }
                )
            }
        }
        result?.apply {
            val customCover = optString("custom_cover_url")
            put("cover_url", customCover.ifEmpty { firstThumb })
            put("track_count", tracks.length())
            put("total_duration_sec", totalSec)
            put("tracks", tracks)
        }
        return result
    }

    fun updatePlaylist(id: String, payload: JSONObject): JSONObject? {
        val cur = getPlaylist(id) ?: return null
        val cv = ContentValues().apply {
            if (payload.has("title") && payload.optString("title").isNotBlank()) put("title", payload.optString("title").trim())
            if (payload.has("description")) put("description", payload.optString("description"))
            if (payload.has("cover_url")) put("cover_url", payload.optString("cover_url"))
            if (payload.has("folder_name")) put("folder_name", payload.optString("folder_name"))
            if (payload.has("is_pinned")) put("is_pinned", if (payload.optBoolean("is_pinned")) 1 else 0)
            if (payload.has("is_public")) put("is_public", if (payload.optBoolean("is_public")) 1 else 0)
            put("updated_at", nowSec())
        }
        writableDatabase.update("playlists", cv, "id = ?", arrayOf(id))
        return getPlaylist(id) ?: cur
    }

    fun deletePlaylist(id: String): Boolean =
        writableDatabase.delete("playlists", "id = ?", arrayOf(id)) > 0

    fun addTrackToPlaylist(playlistId: String, track: JSONObject): JSONObject? {
        val db = writableDatabase
        var maxPos = -1
        db.rawQuery(
            "SELECT COALESCE(MAX(position), -1) FROM playlist_tracks WHERE playlist_id = ?",
            arrayOf(playlistId)
        ).use { c -> if (c.moveToFirst()) maxPos = c.getInt(0) }
        val now = nowSec()
        val cv = ContentValues().apply {
            put("playlist_id", playlistId)
            put("video_id", track.optString("video_id"))
            put("title", track.optString("title", "Unknown Track"))
            put("artist", track.optString("artist", "Unknown Artist"))
            put("artist_id", track.optString("artist_id"))
            put("album", track.optString("album"))
            put("album_id", track.optString("album_id"))
            put("duration", track.optString("duration"))
            put("duration_sec", track.optInt("duration_sec", 0))
            put("thumbnail", track.optString("thumbnail"))
            put("position", maxPos + 1)
            put("added_at", now)
        }
        db.insert("playlist_tracks", null, cv)
        db.update("playlists", ContentValues().apply { put("updated_at", now) }, "id = ?", arrayOf(playlistId))
        return getPlaylist(playlistId)
    }

    fun removeTrackFromPlaylist(playlistId: String, entryId: Int): JSONObject? {
        val db = writableDatabase
        db.delete("playlist_tracks", "playlist_id = ? AND id = ?", arrayOf(playlistId, entryId.toString()))
        db.update("playlists", ContentValues().apply { put("updated_at", nowSec()) }, "id = ?", arrayOf(playlistId))
        return getPlaylist(playlistId)
    }

    fun reorderPlaylistTracks(playlistId: String, entryIds: JSONArray): JSONObject? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until entryIds.length()) {
                val entryId = entryIds.optInt(i)
                db.update(
                    "playlist_tracks",
                    ContentValues().apply { put("position", i) },
                    "playlist_id = ? AND id = ?",
                    arrayOf(playlistId, entryId.toString())
                )
            }
            db.update("playlists", ContentValues().apply { put("updated_at", nowSec()) }, "id = ?", arrayOf(playlistId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return getPlaylist(playlistId)
    }

    fun listLikedTracks(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM liked_tracks ORDER BY added_at DESC", null).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject().apply {
                        put("video_id", c.getString(c.getColumnIndexOrThrow("video_id")))
                        put("title", c.getString(c.getColumnIndexOrThrow("title")))
                        put("artist", c.getString(c.getColumnIndexOrThrow("artist")))
                        put("artist_id", c.getString(c.getColumnIndexOrThrow("artist_id")))
                        put("album", c.getString(c.getColumnIndexOrThrow("album")))
                        put("album_id", c.getString(c.getColumnIndexOrThrow("album_id")))
                        put("duration", c.getString(c.getColumnIndexOrThrow("duration")))
                        put("duration_sec", c.getInt(c.getColumnIndexOrThrow("duration_sec")))
                        put("thumbnail", c.getString(c.getColumnIndexOrThrow("thumbnail")))
                    }
                )
            }
        }
        return arr
    }

    fun toggleLikeTrack(track: JSONObject): JSONObject {
        val vid = track.optString("video_id")
        val db = writableDatabase
        val exists = db.rawQuery("SELECT video_id FROM liked_tracks WHERE video_id = ?", arrayOf(vid)).use { it.moveToFirst() }
        val liked = if (exists) {
            db.delete("liked_tracks", "video_id = ?", arrayOf(vid))
            false
        } else {
            val cv = ContentValues().apply {
                put("video_id", vid)
                put("title", track.optString("title", "Unknown Track"))
                put("artist", track.optString("artist", "Unknown Artist"))
                put("artist_id", track.optString("artist_id"))
                put("album", track.optString("album"))
                put("album_id", track.optString("album_id"))
                put("duration", track.optString("duration"))
                put("duration_sec", track.optInt("duration_sec", 0))
                put("thumbnail", track.optString("thumbnail"))
                put("added_at", nowSec())
            }
            db.insert("liked_tracks", null, cv)
            true
        }
        return JSONObject().put("liked", liked).put("video_id", vid)
    }

    fun listSavedAlbums(): JSONArray = querySimpleTable("SELECT * FROM saved_albums ORDER BY saved_at DESC")
    fun listFollowedArtists(): JSONArray = querySimpleTable("SELECT * FROM followed_artists ORDER BY followed_at DESC")
    fun listSavedPlaylists(): JSONArray = querySimpleTable("SELECT * FROM saved_playlists ORDER BY is_pinned DESC, saved_at DESC")

    private fun querySimpleTable(sql: String): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val obj = JSONObject()
                for (i in 0 until c.columnCount) {
                    val name = c.getColumnName(i)
                    when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_INTEGER -> obj.put(name, c.getLong(i))
                        android.database.Cursor.FIELD_TYPE_FLOAT -> obj.put(name, c.getDouble(i))
                        android.database.Cursor.FIELD_TYPE_STRING -> obj.put(name, c.getString(i))
                    }
                }
                arr.put(obj)
            }
        }
        return arr
    }

    fun toggleSaveAlbum(album: JSONObject): JSONObject {
        val aid = album.optString("album_id")
        val db = writableDatabase
        val exists = db.rawQuery("SELECT album_id FROM saved_albums WHERE album_id = ?", arrayOf(aid)).use { it.moveToFirst() }
        val saved = if (exists) {
            db.delete("saved_albums", "album_id = ?", arrayOf(aid))
            false
        } else {
            db.insert("saved_albums", null, ContentValues().apply {
                put("album_id", aid)
                put("title", album.optString("title"))
                put("artist", album.optString("artist"))
                put("artist_id", album.optString("artist_id"))
                put("year", album.optString("year"))
                put("thumbnail", album.optString("thumbnail"))
                put("saved_at", nowSec())
            })
            true
        }
        return JSONObject().put("saved", saved).put("album_id", aid)
    }

    fun toggleFollowArtist(artist: JSONObject): JSONObject {
        val aid = artist.optString("artist_id")
        val db = writableDatabase
        val exists = db.rawQuery("SELECT artist_id FROM followed_artists WHERE artist_id = ?", arrayOf(aid)).use { it.moveToFirst() }
        val followed = if (exists) {
            db.delete("followed_artists", "artist_id = ?", arrayOf(aid))
            false
        } else {
            db.insert("followed_artists", null, ContentValues().apply {
                put("artist_id", aid)
                put("name", artist.optString("name"))
                put("thumbnail", artist.optString("thumbnail"))
                put("subscribers", artist.optString("subscribers"))
                put("followed_at", nowSec())
            })
            true
        }
        return JSONObject().put("followed", followed).put("artist_id", aid)
    }

    fun toggleSavePlaylist(pl: JSONObject): JSONObject {
        val bid = pl.optString("browse_id")
        val db = writableDatabase
        val exists = db.rawQuery("SELECT browse_id FROM saved_playlists WHERE browse_id = ?", arrayOf(bid)).use { it.moveToFirst() }
        val saved = if (exists) {
            db.delete("saved_playlists", "browse_id = ?", arrayOf(bid))
            false
        } else {
            db.insert("saved_playlists", null, ContentValues().apply {
                put("browse_id", bid)
                put("title", pl.optString("title"))
                put("author", pl.optString("author", "YouTube Music"))
                put("thumbnail", pl.optString("thumbnail"))
                put("track_count", pl.optString("track_count"))
                put("is_pinned", 0)
                put("saved_at", nowSec())
            })
            true
        }
        return JSONObject().put("saved", saved).put("browse_id", bid)
    }

    fun recordPlay(track: JSONObject, contextType: String = "", contextId: String = "") {
        writableDatabase.insert("play_history", null, ContentValues().apply {
            put("video_id", track.optString("video_id"))
            put("title", track.optString("title", "Unknown Track"))
            put("artist", track.optString("artist", "Unknown Artist"))
            put("artist_id", track.optString("artist_id"))
            put("album", track.optString("album"))
            put("album_id", track.optString("album_id"))
            put("duration", track.optString("duration"))
            put("duration_sec", track.optInt("duration_sec", 0))
            put("thumbnail", track.optString("thumbnail"))
            put("context_type", contextType)
            put("context_id", contextId)
            put("played_at", nowSec())
        })
    }

    fun getRecentHistory(limit: Int = 30): JSONArray = querySimpleTable(
        """
        SELECT * FROM play_history
        WHERE id IN (SELECT MAX(id) FROM play_history GROUP BY video_id)
        ORDER BY played_at DESC LIMIT $limit
        """.trimIndent()
    )

    fun getListeningStats(): JSONObject {
        var plays = 0
        var totalSec = 0L
        readableDatabase.rawQuery("SELECT COUNT(*), COALESCE(SUM(duration_sec), 0) FROM play_history", null).use { c ->
            if (c.moveToFirst()) {
                plays = c.getInt(0)
                totalSec = c.getLong(1)
            }
        }
        val topTracks = querySimpleTable(
            """
            SELECT video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, COUNT(*) AS play_count
            FROM play_history GROUP BY video_id ORDER BY play_count DESC, MAX(played_at) DESC LIMIT 20
            """.trimIndent()
        )
        val topArtists = querySimpleTable(
            """
            SELECT artist, MAX(artist_id) AS artist_id, MAX(thumbnail) AS thumbnail, COUNT(*) AS play_count, COALESCE(SUM(duration_sec), 0) AS total_sec
            FROM play_history WHERE artist != '' GROUP BY artist ORDER BY play_count DESC LIMIT 12
            """.trimIndent()
        )
        return JSONObject().apply {
            put("total_plays", plays)
            put("total_minutes", Math.round((totalSec / 60.0) * 10.0) / 10.0)
            put("top_tracks", topTracks)
            put("top_artists", topArtists)
            put("recent", getRecentHistory(20))
        }
    }

    fun listDownloads(): JSONArray {
        val arr = JSONArray()
        val raw = querySimpleTable("SELECT * FROM downloads ORDER BY downloaded_at DESC")
        for (i in 0 until raw.length()) {
            val item = raw.getJSONObject(i)
            val path = item.optString("file_path")
            if (path.isNotEmpty() && File(path).exists()) arr.put(item)
        }
        return arr
    }

    fun getDownload(videoId: String): JSONObject? {
        val raw = querySimpleTable("SELECT * FROM downloads WHERE video_id = '${videoId.replace("'", "")}' LIMIT 1")
        if (raw.length() == 0) return null
        val item = raw.getJSONObject(0)
        return if (File(item.optString("file_path")).exists()) item else null
    }

    fun saveDownload(track: JSONObject, filePath: String, mimeType: String, fileSize: Long): JSONObject? {
        writableDatabase.insertWithOnConflict(
            "downloads",
            null,
            ContentValues().apply {
                put("video_id", track.optString("video_id"))
                put("title", track.optString("title", "Unknown Track"))
                put("artist", track.optString("artist", "Unknown Artist"))
                put("artist_id", track.optString("artist_id"))
                put("album", track.optString("album"))
                put("album_id", track.optString("album_id"))
                put("duration", track.optString("duration"))
                put("duration_sec", track.optInt("duration_sec", 0))
                put("thumbnail", track.optString("thumbnail"))
                put("file_path", filePath)
                put("mime_type", mimeType)
                put("file_size", fileSize)
                put("downloaded_at", nowSec())
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return getDownload(track.optString("video_id"))
    }

    fun deleteDownload(videoId: String): Boolean {
        getDownload(videoId)?.optString("file_path")?.let { path ->
            runCatching { File(path).delete() }
        }
        return writableDatabase.delete("downloads", "video_id = ?", arrayOf(videoId)) > 0
    }

    fun getLibrarySnapshot(): JSONObject {
        val liked = listLikedTracks()
        val likedIds = JSONArray().apply {
            for (i in 0 until liked.length()) put(liked.getJSONObject(i).optString("video_id"))
        }
        val dls = listDownloads()
        val dlIds = JSONArray().apply {
            for (i in 0 until dls.length()) put(dls.getJSONObject(i).optString("video_id"))
        }
        val recentOne = getRecentHistory(1)
        val lastPlayed: Any = if (recentOne.length() > 0) recentOne.getJSONObject(0) else JSONObject.NULL
        val lastPlayback: Any = getPlaybackState() ?: JSONObject.NULL
        return JSONObject().apply {
            put("profile", getProfile())
            put("playlists", listPlaylists())
            put("liked_tracks", liked)
            put("liked_ids", likedIds)
            put("saved_albums", listSavedAlbums())
            put("followed_artists", listFollowedArtists())
            put("saved_playlists", listSavedPlaylists())
            put("downloads", dls)
            put("downloaded_ids", dlIds)
            put("last_played", lastPlayed)
            put("last_playback", lastPlayback)
        }
    }

    fun recordLearningSignal(track: JSONObject, signalType: String, prevVideoId: String = "") {
        val vid = track.optString("video_id")
        if (vid.isEmpty()) return
        val (tDelta, aDelta) = SIGNAL_WEIGHTS[signalType] ?: (0.5 to 0.3)
        val now = nowSec()
        val rawArtists = track.optString("artist")
            .split(",", "&", "feat.", "ft.")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("Unknown Artist", true) }
            .distinct()
        val compInc = if (signalType == "complete") 1 else 0
        val skipInc = if (signalType == "skip") 1 else 0
        val db = writableDatabase

        db.execSQL(
            """
            INSERT INTO track_signals (video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, affinity_score, completions, skips, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(video_id) DO UPDATE SET
                affinity_score = MAX(-15.0, MIN(30.0, track_signals.affinity_score + excluded.affinity_score)),
                completions = track_signals.completions + excluded.completions,
                skips = track_signals.skips + excluded.skips,
                updated_at = excluded.updated_at
            """.trimIndent(),
            arrayOf(
                vid,
                track.optString("title"),
                track.optString("artist"),
                track.optString("artist_id"),
                track.optString("album"),
                track.optString("album_id"),
                track.optString("duration"),
                track.optInt("duration_sec", 0),
                track.optString("thumbnail"),
                tDelta,
                compInc,
                skipInc,
                now
            )
        )

        rawArtists.forEachIndexed { idx, artistName ->
            val factor = if (idx == 0) 1.0 else 0.7
            val aid = if (idx == 0) track.optString("artist_id") else ""
            db.execSQL(
                """
                INSERT INTO artist_affinity (artist, artist_id, score, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(artist) DO UPDATE SET
                    score = MAX(-10.0, MIN(40.0, artist_affinity.score + excluded.score)),
                    artist_id = COALESCE(NULLIF(excluded.artist_id, ''), artist_affinity.artist_id),
                    updated_at = excluded.updated_at
                """.trimIndent(),
                arrayOf(artistName, aid, aDelta * factor, now)
            )
        }

        if (prevVideoId.isNotEmpty() && prevVideoId != vid && (signalType == "complete" || signalType == "play")) {
            val weight = if (signalType == "complete") 1.5 else 0.5
            db.execSQL(
                """
                INSERT INTO track_transitions (prev_video_id, next_video_id, weight, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(prev_video_id, next_video_id) DO UPDATE SET
                    weight = MIN(20.0, track_transitions.weight + excluded.weight),
                    updated_at = excluded.updated_at
                """.trimIndent(),
                arrayOf(prevVideoId, vid, weight, now)
            )
        }
    }

    data class LearningContext(
        val artistScores: Map<String, Double>,
        val trackScores: Map<String, JSONObject>,
        val recentIds: List<String>,
        val transitions: Map<String, Double>,
        val likedIds: Set<String>,
        val followedArtists: Set<String>,
        val historyTrackBoosts: Map<String, Double>,
        val topAffinitySeeds: List<String>,
        val recentTracksMeta: List<JSONObject>,
        val languagePriority: String,
        val country: String
    )

    fun getLearningContext(seedVideoId: String): LearningContext {
        val artistMap = mutableMapOf<String, Double>()
        readableDatabase.rawQuery("SELECT artist, score FROM artist_affinity ORDER BY score DESC LIMIT 60", null).use { c ->
            while (c.moveToNext()) artistMap[c.getString(0).lowercase()] = c.getDouble(1)
        }

        val trackMap = mutableMapOf<String, JSONObject>()
        val tracks = querySimpleTable("SELECT * FROM track_signals")
        for (i in 0 until tracks.length()) {
            val obj = tracks.getJSONObject(i)
            trackMap[obj.optString("video_id")] = obj
        }

        val likedSet = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT video_id, artist FROM liked_tracks", null).use { c ->
            while (c.moveToNext()) {
                likedSet.add(c.getString(0))
                val art = c.getString(1).split(",").firstOrNull()?.trim()?.lowercase().orEmpty()
                if (art.isNotEmpty()) artistMap[art] = (artistMap[art] ?: 0.0) + 1.5
            }
        }

        val followedSet = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT name FROM followed_artists", null).use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0).trim().lowercase()
                if (n.isNotEmpty()) {
                    followedSet.add(n)
                    artistMap[n] = (artistMap[n] ?: 0.0) + 3.0
                }
            }
        }

        val now = nowSec()
        val recentOrdered = mutableListOf<String>()
        val recentSeen = mutableSetOf<String>()
        val recentMeta = mutableListOf<JSONObject>()
        val historyBoosts = mutableMapOf<String, Double>()
        val historyArtistBoosts = mutableMapOf<String, Double>()

        readableDatabase.rawQuery(
            "SELECT video_id, title, artist, played_at FROM play_history ORDER BY played_at DESC LIMIT 150",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val vid = c.getString(0)
                val title = c.getString(1)
                val artist = c.getString(2)
                val playedAt = c.getDouble(3)
                val ageHours = ((now - playedAt) / 3600.0).coerceAtLeast(0.0)
                val decay = Math.exp(-ageHours / 72.0)

                if (recentSeen.add(vid) && recentOrdered.size < 30) {
                    recentOrdered.add(vid)
                    if (recentMeta.size < 10) {
                        recentMeta.add(JSONObject().put("video_id", vid).put("title", title).put("artist", artist))
                    }
                }
                historyBoosts[vid] = (historyBoosts[vid] ?: 0.0) + decay
                val primArt = artist.split(",").firstOrNull()?.trim()?.lowercase().orEmpty()
                if (primArt.isNotEmpty() && primArt != "unknown artist") {
                    historyArtistBoosts[primArt] = (historyArtistBoosts[primArt] ?: 0.0) + decay * 0.9
                }
            }
        }
        historyArtistBoosts.forEach { (art, boost) ->
            artistMap[art] = (artistMap[art] ?: 0.0) + minOf(8.0, boost)
        }

        // Top seed video IDs for multi-seed personalized radio (distinct from current seed)
        val seedCandidates = mutableListOf<Pair<String, Double>>()
        historyBoosts.forEach { (vid, hBoost) ->
            if (vid == seedVideoId) return@forEach
            val sig = trackMap[vid]
            val aff = sig?.optDouble("affinity_score", 0.0) ?: 0.0
            val skips = sig?.optInt("skips", 0) ?: 0
            val likeBonus = if (likedSet.contains(vid)) 4.0 else 0.0
            val score = hBoost * 2.5 + aff * 0.5 + likeBonus - skips * 3.0
            if (score > 0.5) seedCandidates.add(vid to score)
        }
        likedSet.forEach { vid ->
            if (vid != seedVideoId && !historyBoosts.containsKey(vid)) {
                seedCandidates.add(vid to 3.5)
            }
        }
        val topSeeds = seedCandidates
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(3)

        val transMap = mutableMapOf<String, Double>()
        if (seedVideoId.isNotEmpty()) {
            readableDatabase.rawQuery(
                "SELECT next_video_id, weight FROM track_transitions WHERE prev_video_id = ? ORDER BY weight DESC LIMIT 15",
                arrayOf(seedVideoId)
            ).use { c ->
                while (c.moveToNext()) transMap[c.getString(0)] = c.getDouble(1)
            }
        }

        val settings = getProfile().optJSONObject("settings") ?: DEFAULT_SETTINGS
        val langPriority = settings.optString("language_priority", "telugu_hindi")
        val country = settings.optString("country", "IN")

        return LearningContext(
            artistScores = artistMap,
            trackScores = trackMap,
            recentIds = recentOrdered,
            transitions = transMap,
            likedIds = likedSet,
            followedArtists = followedSet,
            historyTrackBoosts = historyBoosts,
            topAffinitySeeds = topSeeds,
            recentTracksMeta = recentMeta,
            languagePriority = langPriority,
            country = country
        )
    }
}
