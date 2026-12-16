from concurrent.futures import ThreadPoolExecutor
import re
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import httpx
import syncedlyrics
import yt_dlp
from ytmusicapi import YTMusic

from .db import DOWNLOADS_DIR

_ytm = YTMusic(location="IN")
_ttl_cache: Dict[str, Tuple[float, Any]] = {}
_stream_cache: Dict[str, Tuple[float, Dict[str, Any]]] = {}
_bg_pool = ThreadPoolExecutor(max_workers=4)

TELUGU_CHART_PLAYLIST_ID = "PL4fGSI1pDJn5ALuqpEj_YZ8mEyw9WN8jd"
HINDI_CHART_PLAYLIST_ID = "PL4fGSI1pDJn5RgLW0Sb_zECecWdH_4zOX"

_GOOGLE_WH_RE = re.compile(r"=w\d+-h\d+")
_GOOGLE_S_RE = re.compile(r"=s\d+(?=[-&?]|$)")
_YTIMG_LOW_RE = re.compile(r"/(default|mqdefault)\.(jpg|webp)$")
_TITLE_NOISE_RE = re.compile(r"\s*[(\[](?:official|lyrical|full|video|audio|hd|4k|from|feat\.?|ft\.?).*?[)\]]", re.IGNORECASE)

_TELUGU_HINTS = (
    "telugu", "tollywood", "devi sri prasad", "dsp", "thaman", "s. thaman", "ss thaman",
    "anirudh", "sid sriram", "anurag kulkarni", "ram miriyala", "bheems ceciroleo",
    "keeravani", "m.m. keeravani", "manisharma", "mani sharma", "mickey j meyer",
    "gopi sundar", "vivek sagar", "hesham abdul", "mangli", "sunitha", "geetha madhuri",
    "sp balasubrahmanyam", "ks chitra", "k. s. chithra", "karthik", "chinmayi",
    "sai abhyankkar", "aditya music", "lahari music", "saregama telugu", "t-series telugu",
    "sony music south", "mango music", "geetha arts", "mythri movie", "pushpa", "devara",
    "kalki", "rrr", "guntur kaaram", "hi nanna", "tillu", "hanuman", "salaar", "game changer",
    "daaku maharaaj", "thandel", "kubera", "court", "dude", "ranabaali", "jaabilamma",
    "premalo", "nuvvunte", "maate", "butta bomma", "srivalli", "oo antava", "naatu naatu",
    "samajavaragamana", "inkem inkem", "yeshanagula", "chuttamalle", "kasarla shyam",
    "ramajogayya sastry", "chandrabose", "sirivennela", "ananta sriram", "ramya behara",
)

_HINDI_HINTS = (
    "hindi", "bollywood", "arijit singh", "pritam", "a.r. rahman", "ar rahman",
    "vishal-shekhar", "vishal mishra", "sachin-jigar", "tanishk bagchi", "mithoon",
    "badshah", "yo yo honey singh", "jubin nautiyal", "atif aslam", "sonu nigam",
    "shaan", "mohit chauhan", "neha kakkar", "sunidhi chauhan", "kumar sanu", "udit narayan",
    "alka yagnik", "armaan malik", "darshan raval", "b praak", "jaani", "diljit dosanjh",
    "karan aujla", "ap dhillon", "anuv jain", "prateek kuhad", "t-series", "zee music",
    "yrf", "sony music india", "saregama music", "aashiqui", "brahmastra", "animal",
    "jawan", "pathaan", "stree", "saiyaara", "dhurandhar", "ishq", "pyaar", "dil", "tum", "tera", "meri",
)


def _upgrade_thumb_url(url: str) -> str:
    if not url:
        return ""
    u = url.strip()
    if u.startswith("//"):
        u = "https:" + u
    if "googleusercontent.com" in u or "ggpht.com" in u:
        u = _GOOGLE_WH_RE.sub("=w544-h544", u)
        u = _GOOGLE_S_RE.sub("=s544", u)
    elif "i.ytimg.com/vi/" in u or "img.youtube.com/vi/" in u:
        u = _YTIMG_LOW_RE.sub("/hqdefault.jpg", u)
    return u


def _normalize_title_key(title: str) -> str:
    cleaned = _TITLE_NOISE_RE.sub("", title or "").lower()
    return re.sub(r"[^a-z0-9\u0c00-\u0c7f\u0900-\u097f]+", " ", cleaned).strip()


def _detect_language(track: Dict[str, Any]) -> str:
    text = f"{track.get('title', '')} {track.get('artist', '')} {track.get('album', '')}".lower()
    if any("\u0c00" <= ch <= "\u0c7f" for ch in text):
        return "telugu"
    if any("\u0900" <= ch <= "\u097f" for ch in text):
        return "hindi"
    t_hits = sum(1 for h in _TELUGU_HINTS if h in text)
    h_hits = sum(1 for h in _HINDI_HINTS if h in text)
    if t_hits > 0 and t_hits >= h_hits:
        return "telugu"
    if h_hits > 0:
        return "hindi"
    return "other"


def _deduplicate_tracks(tracks: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    seen_ids = set()
    seen_titles = set()
    out: List[Dict[str, Any]] = []
    for tr in tracks:
        vid = tr.get("video_id")
        if not vid or vid in seen_ids:
            continue
        tkey = _normalize_title_key(tr.get("title", ""))
        if tkey and tkey in seen_titles:
            continue
        seen_ids.add(vid)
        if tkey:
            seen_titles.add(tkey)
        out.append(tr)
    return out


def _cache_get(key: str, max_age: float = 300.0) -> Optional[Any]:
    item = _ttl_cache.get(key)
    if not item:
        return None
    ts, val = item
    if time.time() - ts > max_age:
        _ttl_cache.pop(key, None)
        return None
    return val


def _cache_set(key: str, val: Any) -> Any:
    _ttl_cache[key] = (time.time(), val)
    return val


def _pick_thumb(thumbs: Any, fallback_vid: str = "") -> str:
    if isinstance(thumbs, list) and thumbs:
        best = max(thumbs, key=lambda t: (t.get("width", 0) or 0) * (t.get("height", 0) or 0))
        url = best.get("url", "")
        if url:
            return _upgrade_thumb_url(url)
    if isinstance(thumbs, str) and thumbs:
        return _upgrade_thumb_url(thumbs)
    if fallback_vid:
        return f"https://i.ytimg.com/vi/{fallback_vid}/hqdefault.jpg"
    return ""


def _parse_duration_sec(dur: Any) -> int:
    if isinstance(dur, (int, float)):
        return int(dur)
    if not dur or not isinstance(dur, str):
        return 0
    parts = [p for p in dur.strip().split(":") if p.isdigit()]
    if not parts:
        return 0
    sec = 0
    for p in parts:
        sec = sec * 60 + int(p)
    return sec


def _format_duration(sec: int) -> str:
    if not sec or sec <= 0:
        return ""
    h, rem = divmod(int(sec), 3600)
    m, s = divmod(rem, 60)
    if h:
        return f"{h}:{m:02d}:{s:02d}"
    return f"{m}:{s:02d}"


def _extract_artists(artists_raw: Any) -> Tuple[str, str]:
    if isinstance(artists_raw, list) and artists_raw:
        names = [a.get("name", "") for a in artists_raw if isinstance(a, dict) and a.get("name")]
        first_id = next((a.get("id", "") for a in artists_raw if isinstance(a, dict) and a.get("id")), "")
        return (", ".join(names) or "Unknown Artist", first_id or "")
    if isinstance(artists_raw, str) and artists_raw:
        return artists_raw, ""
    return "Unknown Artist", ""


def normalize_track(raw: Dict[str, Any], default_album: str = "", default_album_id: str = "", default_thumb: str = "") -> Optional[Dict[str, Any]]:
    vid = raw.get("videoId") or raw.get("id")
    if not vid:
        return None
    artist_name, artist_id = _extract_artists(raw.get("artists") or raw.get("artist"))
    album_obj = raw.get("album")
    if isinstance(album_obj, dict):
        album_name = album_obj.get("name", default_album)
        album_id = album_obj.get("id", default_album_id)
    elif isinstance(album_obj, str):
        album_name = album_obj
        album_id = default_album_id
    else:
        album_name = default_album
        album_id = default_album_id

    dur_sec = raw.get("duration_seconds") or _parse_duration_sec(raw.get("duration") or raw.get("length"))
    dur_str = raw.get("duration") or raw.get("length") or _format_duration(dur_sec)
    thumb = _pick_thumb(raw.get("thumbnails") or raw.get("thumbnail"), vid) or default_thumb

    return {
        "video_id": vid,
        "title": raw.get("title", "Unknown Track"),
        "artist": artist_name,
        "artist_id": artist_id,
        "album": album_name,
        "album_id": album_id or "",
        "duration": dur_str,
        "duration_sec": int(dur_sec or 0),
        "thumbnail": thumb,
        "is_explicit": bool(raw.get("isExplicit", False)),
        "views": raw.get("views", ""),
        "video_type": raw.get("videoType", ""),
    }


def _normalize_card(raw: Dict[str, Any], kind: str) -> Dict[str, Any]:
    thumbs = raw.get("thumbnails") or raw.get("thumbnail")
    if kind == "artist":
        return {
            "kind": "artist",
            "artist_id": raw.get("browseId") or raw.get("id") or "",
            "name": raw.get("artist") or raw.get("title") or raw.get("name") or "Artist",
            "subscribers": raw.get("subscribers", ""),
            "thumbnail": _pick_thumb(thumbs),
        }
    if kind == "album":
        artist_name, artist_id = _extract_artists(raw.get("artists"))
        return {
            "kind": "album",
            "album_id": raw.get("browseId") or raw.get("id") or "",
            "title": raw.get("title", "Album"),
            "artist": artist_name,
            "artist_id": artist_id,
            "year": str(raw.get("year", "")),
            "type": raw.get("type", "Album"),
            "thumbnail": _pick_thumb(thumbs),
        }
    # playlist
    author = ""
    if isinstance(raw.get("author"), list):
        author = ", ".join(a.get("name", "") for a in raw["author"] if a.get("name"))
    elif isinstance(raw.get("author"), str):
        author = raw["author"]
    elif raw.get("description"):
        author = raw["description"]
    return {
        "kind": "playlist",
        "browse_id": raw.get("playlistId") or raw.get("browseId") or "",
        "title": raw.get("title", "Playlist"),
        "author": author or "YouTube Music",
        "track_count": str(raw.get("itemCount") or ""),
        "thumbnail": _pick_thumb(thumbs),
    }


def get_search_suggestions(query: str) -> List[str]:
    if not query.strip():
        return []
    try:
        return _ytm.get_search_suggestions(query, detailed_runs=False) or []
    except Exception:
        return []


def search_youtube_music(query: str, filter_type: str = "all", limit: int = 20) -> Dict[str, Any]:
    q = query.strip()
    if not q:
        return {"songs": [], "videos": [], "albums": [], "artists": [], "playlists": [], "top_result": None}

    cache_key = f"search:{filter_type}:{limit}:{q.lower()}"
    cached = _cache_get(cache_key, max_age=180)
    if cached:
        return cached

    if filter_type == "youtube":
        # Direct raw YouTube search via yt-dlp (great for covers, live sessions, remixes, podcasts)
        tracks = search_raw_youtube(q, limit=limit)
        return _cache_set(cache_key, {"songs": tracks, "videos": tracks, "albums": [], "artists": [], "playlists": [], "top_result": tracks[0] if tracks else None})

    songs: List[Dict[str, Any]] = []
    videos: List[Dict[str, Any]] = []
    albums: List[Dict[str, Any]] = []
    artists: List[Dict[str, Any]] = []
    playlists: List[Dict[str, Any]] = []
    top_result: Optional[Dict[str, Any]] = None

    try:
        if filter_type == "all":
            raw_all = _ytm.search(q, limit=30)
            for item in raw_all:
                cat = (item.get("category") or "").lower()
                rtype = (item.get("resultType") or "").lower()
                if cat == "top result" and top_result is None:
                    if rtype in ("song", "video") and item.get("videoId"):
                        top_result = {"kind": "song", **(normalize_track(item) or {})}
                    elif rtype == "artist" and item.get("browseId"):
                        top_result = _normalize_card(item, "artist")
                    elif rtype == "album" and item.get("browseId"):
                        top_result = _normalize_card(item, "album")
                    elif rtype == "playlist" and (item.get("browseId") or item.get("playlistId")):
                        top_result = _normalize_card(item, "playlist")

                if rtype == "song":
                    t = normalize_track(item)
                    if t:
                        songs.append(t)
                elif rtype == "video":
                    t = normalize_track(item)
                    if t:
                        videos.append(t)
                elif rtype == "album":
                    albums.append(_normalize_card(item, "album"))
                elif rtype == "artist":
                    artists.append(_normalize_card(item, "artist"))
                elif rtype == "playlist":
                    playlists.append(_normalize_card(item, "playlist"))

            # Ensure rich results across categories
            if len(songs) < 8:
                for s in _ytm.search(q, filter="songs", limit=12):
                    t = normalize_track(s)
                    if t and all(x["video_id"] != t["video_id"] for x in songs):
                        songs.append(t)
            if len(albums) < 6:
                for a in _ytm.search(q, filter="albums", limit=8):
                    c = _normalize_card(a, "album")
                    if c["album_id"] and all(x["album_id"] != c["album_id"] for x in albums):
                        albums.append(c)
            if len(artists) < 6:
                for ar in _ytm.search(q, filter="artists", limit=8):
                    c = _normalize_card(ar, "artist")
                    if c["artist_id"] and all(x["artist_id"] != c["artist_id"] for x in artists):
                        artists.append(c)
            if len(playlists) < 6:
                for pl in _ytm.search(q, filter="community_playlists", limit=8):
                    c = _normalize_card(pl, "playlist")
                    if c["browse_id"] and all(x["browse_id"] != c["browse_id"] for x in playlists):
                        playlists.append(c)
            if top_result is None and songs:
                top_result = {"kind": "song", **songs[0]}
        else:
            ytm_filter = {
                "songs": "songs",
                "videos": "videos",
                "albums": "albums",
                "artists": "artists",
                "playlists": "community_playlists",
            }.get(filter_type, "songs")
            raw = _ytm.search(q, filter=ytm_filter, limit=limit)
            for item in raw:
                if filter_type == "songs":
                    t = normalize_track(item)
                    if t:
                        songs.append(t)
                elif filter_type == "videos":
                    t = normalize_track(item)
                    if t:
                        videos.append(t)
                elif filter_type == "albums":
                    albums.append(_normalize_card(item, "album"))
                elif filter_type == "artists":
                    artists.append(_normalize_card(item, "artist"))
                elif filter_type == "playlists":
                    playlists.append(_normalize_card(item, "playlist"))
    except Exception:
        # Fallback to direct YouTube search
        fallback_tracks = search_raw_youtube(q, limit=limit)
        songs = fallback_tracks
        if songs and not top_result:
            top_result = {"kind": "song", **songs[0]}

    res = {
        "songs": songs[:limit],
        "videos": videos[:limit],
        "albums": albums[:limit],
        "artists": artists[:limit],
        "playlists": playlists[:limit],
        "top_result": top_result,
    }
    return _cache_set(cache_key, res)


def search_raw_youtube(query: str, limit: int = 15) -> List[Dict[str, Any]]:
    ydl_opts = {
        "quiet": True,
        "no_warnings": True,
        "extract_flat": True,
        "skip_download": True,
    }
    results: List[Dict[str, Any]] = []
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(f"ytsearch{limit}:{query}", download=False)
        for entry in (info or {}).get("entries", []) or []:
            vid = entry.get("id")
            if not vid:
                continue
            dur_sec = int(entry.get("duration") or 0)
            results.append(
                {
                    "video_id": vid,
                    "title": entry.get("title") or "YouTube Track",
                    "artist": entry.get("channel") or entry.get("uploader") or "YouTube",
                    "artist_id": entry.get("channel_id") or "",
                    "album": "YouTube",
                    "album_id": "",
                    "duration": _format_duration(dur_sec),
                    "duration_sec": dur_sec,
                    "thumbnail": _pick_thumb(entry.get("thumbnails"), vid),
                    "is_explicit": False,
                    "views": str(entry.get("view_count") or ""),
                    "video_type": "YOUTUBE_VIDEO",
                }
            )
    return results


def get_moods_and_genres() -> Dict[str, Any]:
    cached = _cache_get("moods_genres", max_age=3600)
    if cached:
        return cached
    try:
        raw = _ytm.get_mood_categories()
        return _cache_set("moods_genres", raw)
    except Exception:
        return {"Moods & moments": [], "Genres": []}


def get_mood_playlists(params: str) -> List[Dict[str, Any]]:
    cache_key = f"mood_pls:{params}"
    cached = _cache_get(cache_key, max_age=1800)
    if cached:
        return cached
    raw = _ytm.get_mood_playlists(params) or []
    res = [_normalize_card(p, "playlist") for p in raw if p.get("playlistId") or p.get("browseId")]
    return _cache_set(cache_key, res)


def get_regional_language_tracks(language_priority: str = "telugu_hindi") -> List[Dict[str, Any]]:
    cache_key = f"regional:{language_priority}"
    cached = _cache_get(cache_key, max_age=1200)
    if cached:
        return cached

    def _safe_pl(pid: str) -> List[Dict[str, Any]]:
        try:
            return get_playlist_detail(pid, limit=25).get("tracks", [])
        except Exception:
            return []

    def _safe_search_songs(q: str) -> List[Dict[str, Any]]:
        try:
            return search_youtube_music(q, "songs", limit=15).get("songs", [])
        except Exception:
            return []

    f_telugu_pl = _bg_pool.submit(_safe_pl, TELUGU_CHART_PLAYLIST_ID)
    f_telugu_s = _bg_pool.submit(_safe_search_songs, "Latest Telugu Hit Songs")
    f_hindi_pl = _bg_pool.submit(_safe_pl, HINDI_CHART_PLAYLIST_ID) if language_priority != "telugu_only" else None

    telugu_clean = _deduplicate_tracks(f_telugu_pl.result() + f_telugu_s.result())
    hindi_clean = _deduplicate_tracks(f_hindi_pl.result()) if f_hindi_pl else []

    if language_priority == "telugu_only":
        combined = telugu_clean[:25]
    elif language_priority == "hindi_telugu":
        combined = _deduplicate_tracks(hindi_clean[:15] + telugu_clean[:10])
    else:
        combined = _deduplicate_tracks(telugu_clean[:16] + hindi_clean[:8])

    if combined:
        _cache_set(cache_key, combined)
    return combined


def get_charts(country: str = "IN", language_priority: str = "telugu_hindi") -> Dict[str, Any]:
    cache_key = f"charts:{country}:{language_priority}"
    cached = _cache_get(cache_key, max_age=900)
    if cached:
        return cached
    raw = _ytm.get_charts(country=country)
    chart_video_playlists = [_normalize_card(v, "playlist") for v in raw.get("videos", []) or [] if v.get("playlistId")]
    language_playlists = [_normalize_card(v, "playlist") for v in raw.get("languages", []) or [] if v.get("playlistId")]
    genres = [_normalize_card(g, "playlist") for g in raw.get("genres", []) or []]
    all_playlists = chart_video_playlists + language_playlists + genres

    if country == "IN" or language_priority != "region":
        telugu_pls = [p for p in all_playlists if "telugu" in p["title"].lower() or p.get("browse_id") == TELUGU_CHART_PLAYLIST_ID]
        hindi_pls = [p for p in all_playlists if "hindi" in p["title"].lower() or p.get("browse_id") == HINDI_CHART_PLAYLIST_ID]
        other_pls = [p for p in all_playlists if p not in telugu_pls and p not in hindi_pls]
        all_playlists = telugu_pls + hindi_pls + other_pls

    tracks: List[Dict[str, Any]] = []
    if language_priority != "region" and (country == "IN" or language_priority in ("telugu_hindi", "telugu_only", "hindi_telugu")):
        tracks = get_regional_language_tracks(language_priority)

    if not tracks:
        preferred = next(
            (p for p in chart_video_playlists if "top 100" in p["title"].lower() and "live" not in p["title"].lower()),
            chart_video_playlists[-1] if chart_video_playlists else None,
        )
        if preferred and preferred.get("browse_id"):
            try:
                pl_detail = get_playlist_detail(preferred["browse_id"], limit=30)
                tracks = pl_detail.get("tracks", [])
            except Exception:
                tracks = []
        if not tracks:
            tracks = [t for t in (normalize_track(v) for v in raw.get("videos", []) or []) if t]

    tracks = _deduplicate_tracks(tracks)
    artists = [_normalize_card(a, "artist") for a in raw.get("artists", []) or []]
    countries = raw.get("countries", {}).get("options", [])
    res = {
        "country": country,
        "countries": countries,
        "tracks": tracks,
        "artists": artists,
        "playlists": all_playlists,
    }
    return _cache_set(cache_key, res)


def get_artist_detail(artist_id: str) -> Dict[str, Any]:
    cache_key = f"artist:{artist_id}"
    cached = _cache_get(cache_key, max_age=600)
    if cached:
        return cached
    raw = _ytm.get_artist(artist_id)
    top_songs = [t for t in (normalize_track(s) for s in raw.get("songs", {}).get("results", []) or []) if t]
    albums = [_normalize_card(a, "album") for a in raw.get("albums", {}).get("results", []) or []]
    singles = [_normalize_card(a, "album") for a in raw.get("singles", {}).get("results", []) or []]
    videos = [t for t in (normalize_track(v) for v in raw.get("videos", {}).get("results", []) or []) if t]
    related = [_normalize_card(r, "artist") for r in raw.get("related", {}).get("results", []) or []]
    res = {
        "artist_id": raw.get("channelId") or artist_id,
        "name": raw.get("name", "Artist"),
        "description": raw.get("description", ""),
        "subscribers": raw.get("subscribers", ""),
        "monthly_listeners": raw.get("monthlyListeners", ""),
        "views": raw.get("views", ""),
        "thumbnail": _pick_thumb(raw.get("thumbnails")),
        "shuffle_id": raw.get("shuffleId", ""),
        "radio_id": raw.get("radioId", ""),
        "songs_browse_id": raw.get("songs", {}).get("browseId", ""),
        "top_songs": top_songs,
        "albums": albums,
        "singles": singles,
        "videos": videos,
        "related_artists": related,
    }
    return _cache_set(cache_key, res)


def get_album_detail(album_id: str) -> Dict[str, Any]:
    cache_key = f"album:{album_id}"
    cached = _cache_get(cache_key, max_age=900)
    if cached:
        return cached
    raw = _ytm.get_album(album_id)
    album_title = raw.get("title", "Album")
    album_thumb = _pick_thumb(raw.get("thumbnails"))
    artist_name, artist_id = _extract_artists(raw.get("artists"))
    tracks = []
    for t in raw.get("tracks", []) or []:
        nt = normalize_track(t, default_album=album_title, default_album_id=album_id, default_thumb=album_thumb)
        if nt:
            if not nt["artist"] or nt["artist"] == "Unknown Artist":
                nt["artist"] = artist_name
                nt["artist_id"] = artist_id
            tracks.append(nt)
    related = [_normalize_card(r, "album") for r in raw.get("related_recommendations", []) or []]
    res = {
        "album_id": album_id,
        "title": album_title,
        "type": raw.get("type", "Album"),
        "artist": artist_name,
        "artist_id": artist_id,
        "year": str(raw.get("year", "")),
        "description": raw.get("description", ""),
        "track_count": raw.get("trackCount", len(tracks)),
        "duration": raw.get("duration", ""),
        "duration_seconds": raw.get("duration_seconds", 0),
        "thumbnail": album_thumb,
        "is_explicit": bool(raw.get("isExplicit", False)),
        "tracks": tracks,
        "related_albums": related,
    }
    return _cache_set(cache_key, res)


def get_playlist_detail(browse_id: str, limit: int = 100) -> Dict[str, Any]:
    clean_id = browse_id.removeprefix("VL") if browse_id.startswith("VL") else browse_id
    cache_key = f"playlist:{clean_id}:{limit}"
    cached = _cache_get(cache_key, max_age=600)
    if cached:
        return cached
    raw = _ytm.get_playlist(clean_id, limit=limit)
    author = ""
    if isinstance(raw.get("author"), list):
        author = ", ".join(a.get("name", "") for a in raw["author"] if a.get("name"))
    elif isinstance(raw.get("author"), dict):
        author = raw["author"].get("name", "")
    elif isinstance(raw.get("author"), str):
        author = raw["author"]
    tracks = [t for t in (normalize_track(tr) for tr in raw.get("tracks", []) or []) if t]
    related = [_normalize_card(r, "playlist") for r in raw.get("related", []) or []]
    res = {
        "browse_id": clean_id,
        "title": raw.get("title", "Playlist"),
        "description": raw.get("description", "") or "",
        "author": author or "YouTube Music",
        "year": str(raw.get("year", "") or ""),
        "views": raw.get("views", ""),
        "track_count": raw.get("trackCount", len(tracks)),
        "duration": raw.get("duration", ""),
        "duration_seconds": raw.get("duration_seconds", 0),
        "thumbnail": _pick_thumb(raw.get("thumbnails")),
        "tracks": tracks,
        "related_playlists": related,
    }
    return _cache_set(cache_key, res)


def get_radio_tracks(video_id: str, limit: int = 25) -> List[Dict[str, Any]]:
    cache_key = f"radio:{video_id}:{limit}"
    cached = _cache_get(cache_key, max_age=300)
    if cached:
        return cached
    try:
        watch = _ytm.get_watch_playlist(videoId=video_id, limit=limit)
        tracks = [t for t in (normalize_track(tr) for tr in watch.get("tracks", []) or []) if t]
        return _cache_set(cache_key, tracks)
    except Exception:
        return []


def _tokenize_vibe(text: str) -> set:
    stop = {"the", "from", "song", "songs", "video", "audio", "official", "full", "lyrical", "with", "and", "feat"}
    return {w for w in re.split(r"[^a-z0-9]+", text.lower()) if len(w) >= 3 and w not in stop}


def get_smart_next_tracks(video_id: str, learning_ctx: Dict[str, Any], limit: int = 25) -> List[Dict[str, Any]]:
    """
    Spotify-style multi-stage recommender combining:
    1) Current track Watch Radio + taste-profile radio seeded from user's listening history
    2) Time-decayed listening history, completions, likes, followed artists, and playlist adds
    3) Language priority (Telugu #1, Hindi #2) modulated by user's recent listening shift
    4) Track-to-track Markov transition weights + vibe token similarity
    5) Skip penalties, strong recent-play exclusion, deduplication, and artist diversity spacing
    """
    candidates: Dict[str, Tuple[Dict[str, Any], float]] = {}

    track_scores = learning_ctx.get("track_scores") or {}
    transitions = learning_ctx.get("transitions") or {}
    artist_scores = learning_ctx.get("artist_scores") or {}
    recent_ids = learning_ctx.get("recent_ids") or []
    very_recent_set = set(recent_ids[:14])
    recent_set = set(recent_ids)
    liked_ids = learning_ctx.get("liked_ids") or set()
    followed_artists = learning_ctx.get("followed_artists") or set()
    history_boosts = learning_ctx.get("history_track_boosts") or {}
    top_seeds = learning_ctx.get("top_affinity_seeds") or []
    recent_meta = learning_ctx.get("recent_tracks_meta") or []
    lang_priority = learning_ctx.get("language_priority") or "telugu_hindi"

    f_main = _bg_pool.submit(get_radio_tracks, video_id, 28)
    seed_futs = [_bg_pool.submit(get_radio_tracks, s, 12) for s in top_seeds[:2]]
    f_regional = _bg_pool.submit(get_regional_language_tracks, lang_priority)

    main_radio = f_main.result()
    for idx, t in enumerate(main_radio):
        vid = t.get("video_id")
        if vid and vid != video_id:
            candidates[vid] = (t, max(1.5, 13.0 - idx * 0.35))

    for s_idx, fut in enumerate(seed_futs):
        seed_weight = 8.0 if s_idx == 0 else 6.5
        try:
            seed_list = fut.result()
        except Exception:
            seed_list = []
        for idx, t in enumerate(seed_list):
            vid = t.get("video_id")
            if not vid or vid == video_id:
                continue
            rel = max(1.0, seed_weight - idx * 0.35)
            if vid not in candidates:
                candidates[vid] = (t, rel)
            else:
                tr0, sc0 = candidates[vid]
                candidates[vid] = (tr0, sc0 + rel * 0.45)

    for vid, sig in track_scores.items():
        if vid == video_id or vid in very_recent_set or vid in candidates:
            continue
        if (float(sig.get("affinity_score", 0)) > 1.0 or vid in liked_ids) and sig.get("title"):
            candidates[vid] = (
                {
                    "video_id": vid,
                    "title": sig["title"],
                    "artist": sig.get("artist", "Unknown Artist"),
                    "artist_id": sig.get("artist_id", ""),
                    "album": sig.get("album", ""),
                    "album_id": sig.get("album_id", ""),
                    "duration": sig.get("duration", ""),
                    "duration_sec": sig.get("duration_sec", 0),
                    "thumbnail": _upgrade_thumb_url(sig.get("thumbnail", "")),
                    "is_explicit": False,
                    "views": "",
                    "video_type": "",
                },
                3.5,
            )

    try:
        regional_tracks = f_regional.result()
        for idx, tr in enumerate(regional_tracks[:14]):
            vid = tr.get("video_id")
            if vid and vid != video_id and vid not in very_recent_set:
                if vid not in candidates:
                    candidates[vid] = (tr, max(1.5, 5.2 - idx * 0.2))
                else:
                    tr0, sc0 = candidates[vid]
                    candidates[vid] = (tr0, sc0 + 1.2)
    except Exception:
        pass

    recent_telugu = sum(1 for m in recent_meta if _detect_language(m) == "telugu")
    recent_hindi = sum(1 for m in recent_meta if _detect_language(m) == "hindi")
    recent_vibe_tokens = set()
    for m in recent_meta:
        recent_vibe_tokens |= _tokenize_vibe(f"{m.get('title', '')} {m.get('artist', '')}")
    main_seed_lang = _detect_language(main_radio[0]) if main_radio else "other"

    scored: List[Tuple[float, Dict[str, Any]]] = []
    for vid, (track, base_score) in candidates.items():
        artists = [
            a.strip().lower()
            for a in re.split(r",|&|feat\.|ft\.", track.get("artist") or "", flags=re.IGNORECASE)
            if a.strip()
        ]
        a_aff = 0.0
        followed_bonus = 0.0
        for idx, art in enumerate(artists):
            w = 0.75 if idx == 0 else 0.45
            a_aff += float(artist_scores.get(art, 0.0)) * w
            if art in followed_artists:
                followed_bonus = 4.0

        t_sig = track_scores.get(vid) or {}
        t_aff = float(t_sig.get("affinity_score", 0.0)) * 0.75
        comp = int(t_sig.get("completions", 0))
        skips = int(t_sig.get("skips", 0))
        comp_bonus = ((comp / (comp + skips)) - 0.5) * 4.0 if (comp + skips) > 0 else 0.0
        skip_pen = skips * 4.5
        like_bonus = 3.5 if vid in liked_ids else 0.0
        hist_boost = min(5.0, float(history_boosts.get(vid, 0.0)) * 1.4)
        trans_boost = float(transitions.get(vid, 0.0)) * 1.8

        lang = _detect_language(track)
        if lang_priority == "telugu_only":
            lang_boost = 6.0 if lang == "telugu" else -3.0
        elif lang_priority == "hindi_telugu":
            if lang == "hindi":
                lang_boost = 4.2 + min(2.0, recent_hindi * 0.35)
            elif lang == "telugu":
                lang_boost = 2.4 + min(1.5, recent_telugu * 0.25)
            else:
                lang_boost = 0.0
        elif lang_priority == "region":
            lang_boost = 0.0
        else:
            if lang == "telugu":
                lang_boost = 4.8 + min(2.5, recent_telugu * 0.35)
            elif lang == "hindi":
                lang_boost = 2.2 + min(1.8, recent_hindi * 0.25)
            else:
                lang_boost = 1.5 if main_seed_lang == "other" else -0.5

        cand_tokens = _tokenize_vibe(f"{track.get('title', '')} {track.get('artist', '')}")
        vibe_boost = min(3.0, len(cand_tokens & recent_vibe_tokens) * 0.8)
        recent_pen = 28.0 if vid in very_recent_set else (9.0 if vid in recent_set else 0.0)
        novelty = 1.8 if (vid not in track_scores and vid not in recent_set) else 0.0

        final_score = (
            base_score + a_aff + followed_bonus + t_aff + comp_bonus
            + like_bonus + hist_boost + trans_boost + lang_boost + vibe_boost
            + novelty - skip_pen - recent_pen
        )
        scored.append((final_score, track))

    scored.sort(key=lambda x: x[0], reverse=True)

    ordered: List[Dict[str, Any]] = []
    deferred: List[Dict[str, Any]] = []
    seen_titles = set()
    artist_counts: Dict[str, int] = {}
    last_artist = ""

    for _, tr in scored:
        tkey = _normalize_title_key(tr.get("title", ""))
        if tkey and tkey in seen_titles:
            continue
        if tkey:
            seen_titles.add(tkey)
        art = (tr.get("artist") or "").split(",")[0].strip().lower()
        cnt = artist_counts.get(art, 0)
        if art and (art == last_artist or cnt >= 3):
            deferred.append(tr)
            continue
        ordered.append(tr)
        if art:
            last_artist = art
            artist_counts[art] = cnt + 1
        if len(ordered) >= limit:
            break
    for tr in deferred:
        if len(ordered) >= limit:
            break
        ordered.append(tr)
    return ordered[:limit]


def get_home_feed(
    country: str = "IN",
    recent_history: Optional[List[Dict[str, Any]]] = None,
    learning_ctx: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    lang_priority = (learning_ctx or {}).get("language_priority", "telugu_hindi")

    f_charts = _bg_pool.submit(get_charts, country, lang_priority)
    f_moods = _bg_pool.submit(get_moods_and_genres)
    f_regional = _bg_pool.submit(get_regional_language_tracks, lang_priority) if (lang_priority != "region" or country == "IN") else None
    f_tel_pls = _bg_pool.submit(search_youtube_music, "Telugu Hit Songs Playlist", "playlists", 6) if (lang_priority != "region" or country == "IN") else None
    f_hin_pls = _bg_pool.submit(search_youtube_music, "Hindi Hit Songs Playlist", "playlists", 4) if (lang_priority != "region" and lang_priority != "telugu_only") else None

    charts = f_charts.result()
    moods = f_moods.result()
    regional = f_regional.result() if f_regional else []

    tracks = _deduplicate_tracks(regional + (charts.get("tracks") or []))

    # Featured Playlists: Telugu first, Hindi next, then Mood playlists
    featured_playlists: List[Dict[str, Any]] = []
    seen_ids = set()

    def _add_pl(p: Dict[str, Any]):
        bid = p.get("browse_id")
        if bid and bid not in seen_ids:
            seen_ids.add(bid)
            featured_playlists.append(p)

    for p in charts.get("playlists") or []:
        if "telugu" in p.get("title", "").lower():
            _add_pl(p)
    if f_tel_pls:
        try:
            for p in f_tel_pls.result().get("playlists", [])[:5]:
                _add_pl(p)
        except Exception:
            pass
    for p in charts.get("playlists") or []:
        if "hindi" in p.get("title", "").lower():
            _add_pl(p)
    if f_hin_pls:
        try:
            for p in f_hin_pls.result().get("playlists", [])[:3]:
                _add_pl(p)
        except Exception:
            pass

    mood_list = (moods.get("Moods & moments") or [])[:2] + (moods.get("Genres") or [])[:2]
    for m in mood_list:
        params = m.get("params")
        if not params:
            continue
        try:
            for p in get_mood_playlists(params)[:3]:
                _add_pl(p)
        except Exception:
            continue

    seed_vid = recent_history[0]["video_id"] if recent_history else (tracks[0]["video_id"] if tracks else "5NV6Rdv1a3I")
    made_for_you: List[Dict[str, Any]] = []
    if seed_vid:
        made_for_you = get_smart_next_tracks(seed_vid, learning_ctx or {}, limit=12)

    trending_ids = {t["video_id"] for t in tracks}
    recent_ids = {r["video_id"] for r in (recent_history or [])}
    trending_suggestions: List[Dict[str, Any]] = []
    seen_sugg = set(trending_ids | recent_ids)
    seen_sugg_titles = set()
    radio_futs = [_bg_pool.submit(get_radio_tracks, seed_tr["video_id"], 10) for seed_tr in tracks[:3]]
    for fut in radio_futs:
        try:
            cands = fut.result()
        except Exception:
            cands = []
        for cand in cands:
            vid = cand["video_id"]
            tkey = _normalize_title_key(cand.get("title", ""))
            if vid not in seen_sugg and (not tkey or tkey not in seen_sugg_titles):
                seen_sugg.add(vid)
                if tkey:
                    seen_sugg_titles.add(tkey)
                trending_suggestions.append(cand)
            if len(trending_suggestions) >= 12:
                break
        if len(trending_suggestions) >= 12:
            break

    return {
        "quick_picks": tracks[:6],
        "trending_tracks": tracks[:15],
        "trending_suggestions": trending_suggestions[:12],
        "top_artists": charts["artists"][:12],
        "chart_playlists": charts["playlists"][:10],
        "featured_playlists": featured_playlists[:16],
        "made_for_you": made_for_you[:12],
        "moods": moods,
        "countries": charts.get("countries", []),
    }


def _parse_lrc(lrc_text: str) -> List[Dict[str, Any]]:
    lines: List[Dict[str, Any]] = []
    pattern = re.compile(r"\[(\d{1,2}):(\d{2})(?:\.(\d{1,3}))?\](.*)")
    for raw_line in lrc_text.splitlines():
        matches = list(pattern.finditer(raw_line))
        if not matches:
            continue
        text = matches[-1].group(4).strip()
        for m in matches:
            mins = int(m.group(1))
            secs = int(m.group(2))
            ms_str = m.group(3) or "0"
            ms = int(ms_str.ljust(3, "0")[:3])
            timestamp = mins * 60 + secs + ms / 1000.0
            lines.append({"time": round(timestamp, 2), "text": text})
    lines.sort(key=lambda x: x["time"])
    return lines


def get_track_lyrics(video_id: str, title: str = "", artist: str = "") -> Dict[str, Any]:
    cache_key = f"lyrics:{video_id}"
    cached = _cache_get(cache_key, max_age=3600)
    if cached:
        return cached

    synced_lines: List[Dict[str, Any]] = []
    plain_text = ""
    source = ""

    # Try syncedlyrics first for time-synced karaoke highlighting
    clean_title = re.sub(r"\(.*?\)|\[.*?\]", "", title or "").strip()
    clean_artist = (artist or "").split(",")[0].strip()
    query = f"{clean_title} {clean_artist}".strip()
    if query:
        try:
            lrc = syncedlyrics.search(query, synced_only=True)
            if lrc:
                synced_lines = _parse_lrc(lrc)
                if synced_lines:
                    source = "Synced LRC"
                    plain_text = "\n".join(line["text"] for line in synced_lines if line["text"])
        except Exception:
            pass

    # Fallback to YouTube Music lyrics if no synced LRC
    if not plain_text and video_id:
        try:
            watch = _ytm.get_watch_playlist(videoId=video_id, limit=1)
            lyrics_id = watch.get("lyrics")
            if lyrics_id:
                lyr = _ytm.get_lyrics(lyrics_id)
                plain_text = (lyr or {}).get("lyrics", "") or ""
                if plain_text:
                    source = (lyr or {}).get("source", "YouTube Music")
        except Exception:
            pass

    if not plain_text and query:
        try:
            lrc_plain = syncedlyrics.search(query, plain_only=True)
            if lrc_plain:
                plain_text = lrc_plain
                source = "Lyrics"
        except Exception:
            pass

    res = {
        "video_id": video_id,
        "synced": bool(synced_lines),
        "lines": synced_lines,
        "plain": plain_text,
        "source": source,
    }
    return _cache_set(cache_key, res)


def extract_stream_info(video_id: str, quality: str = "high", video_mode: bool = False) -> Dict[str, Any]:
    cache_key = f"{video_id}:{quality}:{'vid' if video_mode else 'aud'}"
    cached = _stream_cache.get(cache_key)
    if cached and (time.time() - cached[0]) < 3600:
        return cached[1]

    if video_mode:
        fmt = "best[height<=720][ext=mp4]/best[ext=mp4]/best"
    elif quality == "low":
        fmt = "worstaudio[ext=m4a]/worstaudio/bestaudio"
    elif quality == "medium":
        fmt = "bestaudio[abr<=128]/bestaudio[ext=m4a]/bestaudio"
    else:
        fmt = "bestaudio[ext=m4a]/bestaudio[ext=webm]/bestaudio"

    ydl_opts = {
        "quiet": True,
        "no_warnings": True,
        "format": fmt,
        "noplaylist": True,
        "skip_download": True,
    }
    url = f"https://www.youtube.com/watch?v={video_id}"
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(url, download=False)
        stream_url = info.get("url")
        if not stream_url and info.get("requested_formats"):
            stream_url = info["requested_formats"][0].get("url")
        if not stream_url:
            raise RuntimeError(f"Could not resolve stream URL for {video_id}")

        ext = info.get("ext", "m4a")
        mime_map = {
            "m4a": "audio/mp4",
            "mp4": "video/mp4" if video_mode else "audio/mp4",
            "webm": "video/webm" if video_mode else "audio/webm",
            "opus": "audio/opus",
            "mp3": "audio/mpeg",
        }
        data = {
            "video_id": video_id,
            "stream_url": stream_url,
            "mime_type": mime_map.get(ext, "audio/mp4"),
            "ext": ext,
            "abr": info.get("abr") or 0,
            "filesize": info.get("filesize") or info.get("filesize_approx") or 0,
            "http_headers": info.get("http_headers") or {},
            "duration": int(info.get("duration") or 0),
            "title": info.get("title") or "",
        }
        _stream_cache[cache_key] = (time.time(), data)
        return data


def download_track_audio(video_id: str) -> Dict[str, Any]:
    DOWNLOADS_DIR.mkdir(parents=True, exist_ok=True)
    info = extract_stream_info(video_id, quality="high", video_mode=False)
    ext = info.get("ext") or "m4a"
    file_path = DOWNLOADS_DIR / f"{video_id}.{ext}"
    headers = {
        k: v
        for k, v in (info.get("http_headers") or {}).items()
        if k.lower() in ("user-agent", "referer", "origin")
    }
    chunk_size = 512 * 1024
    offset = 0
    total_size = int(info.get("filesize") or 0)

    with httpx.Client(follow_redirects=True, timeout=30.0) as client, open(file_path, "wb") as f:
        while True:
            end = offset + chunk_size - 1
            resp = client.get(info["stream_url"], headers={**headers, "Range": f"bytes={offset}-{end}"})
            if resp.status_code not in (200, 206):
                raise RuntimeError(f"Upstream download failed with HTTP {resp.status_code}")
            data = resp.content
            if not data:
                break
            f.write(data)
            offset += len(data)
            if resp.status_code == 200:
                break
            cr = resp.headers.get("content-range", "")
            if "/" in cr:
                try:
                    total_size = int(cr.split("/")[-1])
                except ValueError:
                    pass
            if total_size and offset >= total_size:
                break
            if len(data) < chunk_size:
                break

    return {
        "file_path": str(file_path),
        "mime_type": info.get("mime_type") or "audio/mp4",
        "file_size": file_path.stat().st_size,
    }
