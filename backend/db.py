import json
import math
import os
import re
import sqlite3
import time
import uuid
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, List, Optional

BASE_DIR = Path(__file__).resolve().parent.parent
DATA_DIR = BASE_DIR / "data"
DOWNLOADS_DIR = DATA_DIR / "downloads"
DB_PATH = DATA_DIR / "spotify_clone.db"

DEFAULT_SETTINGS: Dict[str, Any] = {
    "audio_quality": "high",
    "crossfade_seconds": 0,
    "gapless": True,
    "autoplay": True,
    "normalize_volume": True,
    "eq_enabled": False,
    "eq_preset": "Flat",
    "eq_bands": [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
    "playback_speed": 1.0,
    "show_friend_activity": False,
    "compact_library": False,
    "country": "IN",
    "language_priority": "telugu_hindi",
}


def ensure_dirs() -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    DOWNLOADS_DIR.mkdir(parents=True, exist_ok=True)


@contextmanager
def get_conn():
    ensure_dirs()
    conn = sqlite3.connect(str(DB_PATH), check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")
    try:
        yield conn
        conn.commit()
    finally:
        conn.close()


def init_db() -> None:
    with get_conn() as conn:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS user_profile (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                display_name TEXT NOT NULL DEFAULT 'Music Lover',
                avatar_color TEXT NOT NULL DEFAULT '#1DB954',
                plan_name TEXT NOT NULL DEFAULT 'Premium',
                settings_json TEXT NOT NULL DEFAULT '{}'
            );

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
            );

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
            );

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
            );

            CREATE TABLE IF NOT EXISTS saved_albums (
                album_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                artist_id TEXT NOT NULL DEFAULT '',
                year TEXT NOT NULL DEFAULT '',
                thumbnail TEXT NOT NULL DEFAULT '',
                saved_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS followed_artists (
                artist_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                thumbnail TEXT NOT NULL DEFAULT '',
                subscribers TEXT NOT NULL DEFAULT '',
                followed_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS saved_playlists (
                browse_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                author TEXT NOT NULL DEFAULT 'YouTube Music',
                thumbnail TEXT NOT NULL DEFAULT '',
                track_count TEXT NOT NULL DEFAULT '',
                is_pinned INTEGER NOT NULL DEFAULT 0,
                saved_at REAL NOT NULL
            );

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
            );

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
            );

            CREATE TABLE IF NOT EXISTS artist_affinity (
                artist TEXT PRIMARY KEY,
                artist_id TEXT NOT NULL DEFAULT '',
                score REAL NOT NULL DEFAULT 0.0,
                updated_at REAL NOT NULL
            );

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
            );

            CREATE TABLE IF NOT EXISTS track_transitions (
                prev_video_id TEXT NOT NULL,
                next_video_id TEXT NOT NULL,
                weight REAL NOT NULL DEFAULT 1.0,
                updated_at REAL NOT NULL,
                PRIMARY KEY (prev_video_id, next_video_id)
            );

            CREATE TABLE IF NOT EXISTS playback_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                track_json TEXT NOT NULL DEFAULT '{}',
                position_sec REAL NOT NULL DEFAULT 0.0,
                duration_sec REAL NOT NULL DEFAULT 0.0,
                context_json TEXT NOT NULL DEFAULT '{}',
                updated_at REAL NOT NULL DEFAULT 0.0
            );
            """
        )

        row = conn.execute("SELECT id FROM user_profile WHERE id = 1").fetchone()
        if not row:
            conn.execute(
                "INSERT INTO user_profile (id, display_name, avatar_color, plan_name, settings_json) VALUES (1, ?, ?, ?, ?)",
                ("Suprabhath", "#1DB954", "Premium", json.dumps(DEFAULT_SETTINGS)),
            )


def get_profile() -> Dict[str, Any]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM user_profile WHERE id = 1").fetchone()
        if not row:
            init_db()
            row = conn.execute("SELECT * FROM user_profile WHERE id = 1").fetchone()
        stored = json.loads(row["settings_json"] or "{}")
        settings = {**DEFAULT_SETTINGS, **stored}
        if "language_priority" not in stored and stored.get("country") == "US":
            settings["country"] = "IN"
            settings["language_priority"] = "telugu_hindi"
        return {
            "display_name": row["display_name"],
            "avatar_color": row["avatar_color"],
            "plan_name": row["plan_name"],
            "settings": settings,
        }


def update_profile(display_name: Optional[str] = None, avatar_color: Optional[str] = None, settings: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    current = get_profile()
    new_name = display_name.strip() if display_name and display_name.strip() else current["display_name"]
    new_color = avatar_color or current["avatar_color"]
    new_settings = {**current["settings"], **(settings or {})}
    with get_conn() as conn:
        conn.execute(
            "UPDATE user_profile SET display_name = ?, avatar_color = ?, settings_json = ? WHERE id = 1",
            (new_name, new_color, json.dumps(new_settings)),
        )
    return get_profile()


def list_playlists() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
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
            """
        ).fetchall()
        return [
            {
                "id": r["id"],
                "title": r["title"],
                "description": r["description"],
                "cover_url": r["resolved_cover"],
                "custom_cover_url": r["cover_url"],
                "folder_name": r["folder_name"],
                "is_pinned": bool(r["is_pinned"]),
                "is_public": bool(r["is_public"]),
                "track_count": r["track_count"],
                "created_at": r["created_at"],
                "updated_at": r["updated_at"],
            }
            for r in rows
        ]


def create_playlist(title: str, description: str = "", cover_url: str = "", folder_name: str = "") -> Dict[str, Any]:
    pid = str(uuid.uuid4())[:12]
    now = time.time()
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO playlists (id, title, description, cover_url, folder_name, is_pinned, is_public, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 0, 1, ?, ?)
            """,
            (pid, title.strip() or "New Playlist", description, cover_url, folder_name, now, now),
        )
    return get_playlist(pid)


def get_playlist(playlist_id: str) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM playlists WHERE id = ?", (playlist_id,)).fetchone()
        if not row:
            return None
        tracks = conn.execute(
            "SELECT * FROM playlist_tracks WHERE playlist_id = ? ORDER BY position ASC, added_at ASC",
            (playlist_id,),
        ).fetchall()
        track_list = [dict(t) for t in tracks]
        cover = row["cover_url"] or (next((t["thumbnail"] for t in track_list if t["thumbnail"]), ""))
        total_sec = sum(t["duration_sec"] or 0 for t in track_list)
        return {
            "id": row["id"],
            "title": row["title"],
            "description": row["description"],
            "cover_url": cover,
            "custom_cover_url": row["cover_url"],
            "folder_name": row["folder_name"],
            "is_pinned": bool(row["is_pinned"]),
            "is_public": bool(row["is_public"]),
            "track_count": len(track_list),
            "total_duration_sec": total_sec,
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
            "tracks": track_list,
        }


def update_playlist(
    playlist_id: str,
    title: Optional[str] = None,
    description: Optional[str] = None,
    cover_url: Optional[str] = None,
    folder_name: Optional[str] = None,
    is_pinned: Optional[bool] = None,
    is_public: Optional[bool] = None,
) -> Optional[Dict[str, Any]]:
    current = get_playlist(playlist_id)
    if not current:
        return None
    now = time.time()
    with get_conn() as conn:
        conn.execute(
            """
            UPDATE playlists
            SET title = ?, description = ?, cover_url = ?, folder_name = ?, is_pinned = ?, is_public = ?, updated_at = ?
            WHERE id = ?
            """,
            (
                title.strip() if title is not None and title.strip() else current["title"],
                description if description is not None else current["description"],
                cover_url if cover_url is not None else current["custom_cover_url"],
                folder_name if folder_name is not None else current["folder_name"],
                int(is_pinned) if is_pinned is not None else int(current["is_pinned"]),
                int(is_public) if is_public is not None else int(current["is_public"]),
                now,
                playlist_id,
            ),
        )
    return get_playlist(playlist_id)


def delete_playlist(playlist_id: str) -> bool:
    with get_conn() as conn:
        cur = conn.execute("DELETE FROM playlists WHERE id = ?", (playlist_id,))
        return cur.rowcount > 0


def add_track_to_playlist(playlist_id: str, track: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        pl = conn.execute("SELECT id FROM playlists WHERE id = ?", (playlist_id,)).fetchone()
        if not pl:
            return None
        max_pos = conn.execute(
            "SELECT COALESCE(MAX(position), -1) AS m FROM playlist_tracks WHERE playlist_id = ?",
            (playlist_id,),
        ).fetchone()["m"]
        now = time.time()
        conn.execute(
            """
            INSERT INTO playlist_tracks
                (playlist_id, video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, position, added_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                playlist_id,
                track["video_id"],
                track["title"],
                track.get("artist", "Unknown Artist"),
                track.get("artist_id", ""),
                track.get("album", ""),
                track.get("album_id", ""),
                track.get("duration", ""),
                int(track.get("duration_sec", 0) or 0),
                track.get("thumbnail", ""),
                max_pos + 1,
                now,
            ),
        )
        conn.execute("UPDATE playlists SET updated_at = ? WHERE id = ?", (now, playlist_id))
    return get_playlist(playlist_id)


def remove_track_from_playlist(playlist_id: str, entry_id: int) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        conn.execute("DELETE FROM playlist_tracks WHERE playlist_id = ? AND id = ?", (playlist_id, entry_id))
        conn.execute("UPDATE playlists SET updated_at = ? WHERE id = ?", (time.time(), playlist_id))
    return get_playlist(playlist_id)


def reorder_playlist_tracks(playlist_id: str, ordered_entry_ids: List[int]) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        for idx, entry_id in enumerate(ordered_entry_ids):
            conn.execute(
                "UPDATE playlist_tracks SET position = ? WHERE playlist_id = ? AND id = ?",
                (idx, playlist_id, entry_id),
            )
        conn.execute("UPDATE playlists SET updated_at = ? WHERE id = ?", (time.time(), playlist_id))
    return get_playlist(playlist_id)


def list_liked_tracks() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute("SELECT * FROM liked_tracks ORDER BY added_at DESC").fetchall()
        return [dict(r) for r in rows]


def toggle_like_track(track: Dict[str, Any]) -> Dict[str, Any]:
    vid = track["video_id"]
    with get_conn() as conn:
        exists = conn.execute("SELECT video_id FROM liked_tracks WHERE video_id = ?", (vid,)).fetchone()
        if exists:
            conn.execute("DELETE FROM liked_tracks WHERE video_id = ?", (vid,))
            liked = False
        else:
            conn.execute(
                """
                INSERT INTO liked_tracks
                    (video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, added_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    vid,
                    track["title"],
                    track.get("artist", "Unknown Artist"),
                    track.get("artist_id", ""),
                    track.get("album", ""),
                    track.get("album_id", ""),
                    track.get("duration", ""),
                    int(track.get("duration_sec", 0) or 0),
                    track.get("thumbnail", ""),
                    time.time(),
                ),
            )
            liked = True
    return {"liked": liked, "video_id": vid}


def list_saved_albums() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute("SELECT * FROM saved_albums ORDER BY saved_at DESC").fetchall()
        return [dict(r) for r in rows]


def toggle_save_album(album: Dict[str, Any]) -> Dict[str, Any]:
    aid = album["album_id"]
    with get_conn() as conn:
        exists = conn.execute("SELECT album_id FROM saved_albums WHERE album_id = ?", (aid,)).fetchone()
        if exists:
            conn.execute("DELETE FROM saved_albums WHERE album_id = ?", (aid,))
            saved = False
        else:
            conn.execute(
                """
                INSERT INTO saved_albums (album_id, title, artist, artist_id, year, thumbnail, saved_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    aid,
                    album["title"],
                    album.get("artist", ""),
                    album.get("artist_id", ""),
                    str(album.get("year", "")),
                    album.get("thumbnail", ""),
                    time.time(),
                ),
            )
            saved = True
    return {"saved": saved, "album_id": aid}


def list_followed_artists() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute("SELECT * FROM followed_artists ORDER BY followed_at DESC").fetchall()
        return [dict(r) for r in rows]


def toggle_follow_artist(artist: Dict[str, Any]) -> Dict[str, Any]:
    aid = artist["artist_id"]
    with get_conn() as conn:
        exists = conn.execute("SELECT artist_id FROM followed_artists WHERE artist_id = ?", (aid,)).fetchone()
        if exists:
            conn.execute("DELETE FROM followed_artists WHERE artist_id = ?", (aid,))
            followed = False
        else:
            conn.execute(
                """
                INSERT INTO followed_artists (artist_id, name, thumbnail, subscribers, followed_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                (
                    aid,
                    artist["name"],
                    artist.get("thumbnail", ""),
                    artist.get("subscribers", ""),
                    time.time(),
                ),
            )
            followed = True
    return {"followed": followed, "artist_id": aid}


def list_saved_playlists() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute("SELECT * FROM saved_playlists ORDER BY is_pinned DESC, saved_at DESC").fetchall()
        return [dict(r) for r in rows]


def toggle_save_playlist(pl: Dict[str, Any]) -> Dict[str, Any]:
    bid = pl["browse_id"]
    with get_conn() as conn:
        exists = conn.execute("SELECT browse_id FROM saved_playlists WHERE browse_id = ?", (bid,)).fetchone()
        if exists:
            conn.execute("DELETE FROM saved_playlists WHERE browse_id = ?", (bid,))
            saved = False
        else:
            conn.execute(
                """
                INSERT INTO saved_playlists (browse_id, title, author, thumbnail, track_count, is_pinned, saved_at)
                VALUES (?, ?, ?, ?, ?, 0, ?)
                """,
                (
                    bid,
                    pl["title"],
                    pl.get("author", "YouTube Music"),
                    pl.get("thumbnail", ""),
                    str(pl.get("track_count", "")),
                    time.time(),
                ),
            )
            saved = True
    return {"saved": saved, "browse_id": bid}


def record_play(track: Dict[str, Any], context_type: str = "", context_id: str = "") -> None:
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO play_history
                (video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, context_type, context_id, played_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                track["video_id"],
                track["title"],
                track.get("artist", "Unknown Artist"),
                track.get("artist_id", ""),
                track.get("album", ""),
                track.get("album_id", ""),
                track.get("duration", ""),
                int(track.get("duration_sec", 0) or 0),
                track.get("thumbnail", ""),
                context_type,
                context_id,
                time.time(),
            ),
        )


def get_recent_history(limit: int = 30) -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT * FROM play_history
            WHERE id IN (
                SELECT MAX(id) FROM play_history GROUP BY video_id
            )
            ORDER BY played_at DESC
            LIMIT ?
            """,
            (limit,),
        ).fetchall()
        return [dict(r) for r in rows]


def get_listening_stats() -> Dict[str, Any]:
    with get_conn() as conn:
        totals = conn.execute(
            "SELECT COUNT(*) AS total_plays, COALESCE(SUM(duration_sec), 0) AS total_sec FROM play_history"
        ).fetchone()
        top_tracks = conn.execute(
            """
            SELECT video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail,
                   COUNT(*) AS play_count
            FROM play_history
            GROUP BY video_id
            ORDER BY play_count DESC, MAX(played_at) DESC
            LIMIT 20
            """
        ).fetchall()
        top_artists = conn.execute(
            """
            SELECT artist, MAX(artist_id) AS artist_id, MAX(thumbnail) AS thumbnail, COUNT(*) AS play_count,
                   COALESCE(SUM(duration_sec), 0) AS total_sec
            FROM play_history
            WHERE artist != ''
            GROUP BY artist
            ORDER BY play_count DESC
            LIMIT 12
            """
        ).fetchall()
        recent = get_recent_history(20)
        return {
            "total_plays": totals["total_plays"],
            "total_minutes": round((totals["total_sec"] or 0) / 60, 1),
            "top_tracks": [dict(r) for r in top_tracks],
            "top_artists": [dict(r) for r in top_artists],
            "recent": recent,
        }


def list_downloads() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute("SELECT * FROM downloads ORDER BY downloaded_at DESC").fetchall()
        result = []
        for r in rows:
            d = dict(r)
            if os.path.exists(d["file_path"]):
                result.append(d)
        return result


def get_download(video_id: str) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM downloads WHERE video_id = ?", (video_id,)).fetchone()
        if row and os.path.exists(row["file_path"]):
            return dict(row)
        return None


def save_download(track: Dict[str, Any], file_path: str, mime_type: str, file_size: int) -> Dict[str, Any]:
    with get_conn() as conn:
        conn.execute(
            """
            INSERT OR REPLACE INTO downloads
                (video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, file_path, mime_type, file_size, downloaded_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                track["video_id"],
                track["title"],
                track.get("artist", "Unknown Artist"),
                track.get("artist_id", ""),
                track.get("album", ""),
                track.get("album_id", ""),
                track.get("duration", ""),
                int(track.get("duration_sec", 0) or 0),
                track.get("thumbnail", ""),
                file_path,
                mime_type,
                file_size,
                time.time(),
            ),
        )
    return get_download(track["video_id"])  # type: ignore


def delete_download(video_id: str) -> bool:
    with get_conn() as conn:
        row = conn.execute("SELECT file_path FROM downloads WHERE video_id = ?", (video_id,)).fetchone()
        if row and row["file_path"] and os.path.exists(row["file_path"]):
            try:
                os.remove(row["file_path"])
            except OSError:
                pass
        cur = conn.execute("DELETE FROM downloads WHERE video_id = ?", (video_id,))
        return cur.rowcount > 0


def save_playback_state(track: Dict[str, Any], position_sec: float = 0.0, duration_sec: float = 0.0, context_meta: Optional[Dict[str, Any]] = None) -> None:
    if not track or not track.get("video_id"):
        return
    with get_conn() as conn:
        conn.execute(
            """
            INSERT OR REPLACE INTO playback_state (id, track_json, position_sec, duration_sec, context_json, updated_at)
            VALUES (1, ?, ?, ?, ?, ?)
            """,
            (
                json.dumps(track),
                max(0.0, float(position_sec or 0.0)),
                max(0.0, float(duration_sec or 0.0)),
                json.dumps(context_meta or {}),
                time.time(),
            ),
        )


def get_playback_state() -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM playback_state WHERE id = 1").fetchone()
        if not row:
            return None
        try:
            track = json.loads(row["track_json"] or "{}")
            ctx = json.loads(row["context_json"] or "{}")
        except Exception:
            return None
        if not track.get("video_id"):
            return None
        return {
            "track": track,
            "currentTime": row["position_sec"],
            "duration": row["duration_sec"],
            "contextMeta": ctx,
            "updatedAt": row["updated_at"],
        }


def get_library_snapshot() -> Dict[str, Any]:
    liked = list_liked_tracks()
    downloads = list_downloads()
    recent_one = get_recent_history(1)
    return {
        "profile": get_profile(),
        "playlists": list_playlists(),
        "liked_tracks": liked,
        "liked_ids": [t["video_id"] for t in liked],
        "saved_albums": list_saved_albums(),
        "followed_artists": list_followed_artists(),
        "saved_playlists": list_saved_playlists(),
        "downloads": downloads,
        "downloaded_ids": [d["video_id"] for d in downloads],
        "last_played": recent_one[0] if recent_one else None,
        "last_playback": get_playback_state(),
    }


SIGNAL_WEIGHTS = {
    "complete": (2.5, 2.0),   # (track_delta, artist_delta)
    "like": (4.5, 3.5),
    "unlike": (-3.0, -1.5),
    "playlist_add": (3.5, 2.5),
    "repeat": (3.0, 2.0),
    "skip": (-3.0, -1.2),
    "play": (0.6, 0.5),
}


def record_learning_signal(track: Dict[str, Any], signal_type: str, prev_video_id: str = "") -> None:
    vid = track.get("video_id")
    if not vid:
        return
    t_delta, a_delta = SIGNAL_WEIGHTS.get(signal_type, (0.5, 0.3))
    now = time.time()
    raw_artists = [
        a.strip()
        for a in re.split(r",|&|feat\.|ft\.", track.get("artist") or "", flags=re.IGNORECASE)
        if a.strip() and a.strip().lower() != "unknown artist"
    ]
    comp_inc = 1 if signal_type == "complete" else 0
    skip_inc = 1 if signal_type == "skip" else 0

    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO track_signals (video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, affinity_score, completions, skips, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(video_id) DO UPDATE SET
                affinity_score = MAX(-15.0, MIN(30.0, track_signals.affinity_score + excluded.affinity_score)),
                completions = track_signals.completions + excluded.completions,
                skips = track_signals.skips + excluded.skips,
                updated_at = excluded.updated_at
            """,
            (
                vid,
                track.get("title", ""),
                track.get("artist", ""),
                track.get("artist_id", ""),
                track.get("album", ""),
                track.get("album_id", ""),
                track.get("duration", ""),
                int(track.get("duration_sec", 0) or 0),
                track.get("thumbnail", ""),
                t_delta,
                comp_inc,
                skip_inc,
                now,
            ),
        )
        for idx, artist_name in enumerate(dict.fromkeys(raw_artists)):
            factor = 1.0 if idx == 0 else 0.7
            aid = track.get("artist_id", "") if idx == 0 else ""
            conn.execute(
                """
                INSERT INTO artist_affinity (artist, artist_id, score, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(artist) DO UPDATE SET
                    score = MAX(-10.0, MIN(40.0, artist_affinity.score + excluded.score)),
                    artist_id = COALESCE(NULLIF(excluded.artist_id, ''), artist_affinity.artist_id),
                    updated_at = excluded.updated_at
                """,
                (artist_name, aid, a_delta * factor, now),
            )
        if prev_video_id and prev_video_id != vid and signal_type in ("complete", "play"):
            inc = 1.5 if signal_type == "complete" else 0.5
            conn.execute(
                """
                INSERT INTO track_transitions (prev_video_id, next_video_id, weight, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(prev_video_id, next_video_id) DO UPDATE SET
                    weight = MIN(20.0, track_transitions.weight + excluded.weight),
                    updated_at = excluded.updated_at
                """,
                (prev_video_id, vid, inc, now),
            )


def get_learning_context(seed_video_id: str = "") -> Dict[str, Any]:
    now = time.time()
    with get_conn() as conn:
        artists = conn.execute(
            "SELECT artist, artist_id, score FROM artist_affinity ORDER BY score DESC LIMIT 60"
        ).fetchall()
        artist_scores = {r["artist"].lower(): float(r["score"]) for r in artists}

        tracks = conn.execute(
            "SELECT video_id, title, artist, artist_id, album, album_id, duration, duration_sec, thumbnail, affinity_score, completions, skips FROM track_signals"
        ).fetchall()
        track_scores = {r["video_id"]: dict(r) for r in tracks}

        liked_rows = conn.execute("SELECT video_id, artist FROM liked_tracks").fetchall()
        liked_ids = {r["video_id"] for r in liked_rows}
        for r in liked_rows:
            art = (r["artist"] or "").split(",")[0].strip().lower()
            if art:
                artist_scores[art] = artist_scores.get(art, 0.0) + 1.5

        followed_rows = conn.execute("SELECT name FROM followed_artists").fetchall()
        followed_artists = set()
        for r in followed_rows:
            n = (r["name"] or "").strip().lower()
            if n:
                followed_artists.add(n)
                artist_scores[n] = artist_scores.get(n, 0.0) + 3.0

        recent_rows = conn.execute(
            "SELECT video_id, title, artist, played_at FROM play_history ORDER BY played_at DESC LIMIT 150"
        ).fetchall()
        recent_ordered: List[str] = []
        recent_seen = set()
        recent_meta: List[Dict[str, str]] = []
        history_track_boosts: Dict[str, float] = {}
        history_artist_boosts: Dict[str, float] = {}
        for r in recent_rows:
            vid = r["video_id"]
            age_hours = max(0.0, (now - float(r["played_at"] or now)) / 3600.0)
            decay = math.exp(-age_hours / 72.0)
            if vid not in recent_seen and len(recent_ordered) < 30:
                recent_seen.add(vid)
                recent_ordered.append(vid)
                if len(recent_meta) < 10:
                    recent_meta.append({"video_id": vid, "title": r["title"], "artist": r["artist"]})
            history_track_boosts[vid] = history_track_boosts.get(vid, 0.0) + decay
            prim = (r["artist"] or "").split(",")[0].strip().lower()
            if prim and prim != "unknown artist":
                history_artist_boosts[prim] = history_artist_boosts.get(prim, 0.0) + decay * 0.9

        for art, boost in history_artist_boosts.items():
            artist_scores[art] = artist_scores.get(art, 0.0) + min(8.0, boost)

        seed_candidates = []
        for vid, h_boost in history_track_boosts.items():
            if vid == seed_video_id:
                continue
            sig = track_scores.get(vid) or {}
            aff = float(sig.get("affinity_score", 0.0))
            skips = int(sig.get("skips", 0))
            like_bonus = 4.0 if vid in liked_ids else 0.0
            score = h_boost * 2.5 + aff * 0.5 + like_bonus - skips * 3.0
            if score > 0.5:
                seed_candidates.append((vid, score))
        for vid in liked_ids:
            if vid != seed_video_id and vid not in history_track_boosts:
                seed_candidates.append((vid, 3.5))
        seed_candidates.sort(key=lambda x: x[1], reverse=True)
        top_affinity_seeds = []
        for vid, _ in seed_candidates:
            if vid not in top_affinity_seeds:
                top_affinity_seeds.append(vid)
            if len(top_affinity_seeds) >= 3:
                break

        transitions = []
        if seed_video_id:
            transitions = conn.execute(
                "SELECT next_video_id, weight FROM track_transitions WHERE prev_video_id = ? ORDER BY weight DESC LIMIT 15",
                (seed_video_id,),
            ).fetchall()

        settings = get_profile().get("settings", DEFAULT_SETTINGS)
        return {
            "artist_scores": artist_scores,
            "top_artist_ids": [r["artist_id"] for r in artists if r["artist_id"] and r["score"] > 1.0][:5],
            "track_scores": track_scores,
            "recent_ids": recent_ordered,
            "transitions": {r["next_video_id"]: r["weight"] for r in transitions},
            "liked_ids": liked_ids,
            "followed_artists": followed_artists,
            "history_track_boosts": history_track_boosts,
            "top_affinity_seeds": top_affinity_seeds,
            "recent_tracks_meta": recent_meta,
            "language_priority": settings.get("language_priority", "telugu_hindi"),
            "country": settings.get("country", "IN"),
        }
