import re
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import httpx
import syncedlyrics
import yt_dlp
from ytmusicapi import YTMusic

from .db import DOWNLOADS_DIR

_ytm = YTMusic()
_ttl_cache: Dict[str, Tuple[float, Any]] = {}
_stream_cache: Dict[str, Tuple[float, Dict[str, Any]]] = {}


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
            return url
    if isinstance(thumbs, str) and thumbs:
        return thumbs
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


def get_charts(country: str = "US") -> Dict[str, Any]:
    cache_key = f"charts:{country}"
    cached = _cache_get(cache_key, max_age=900)
    if cached:
        return cached
    raw = _ytm.get_charts(country=country)
    chart_video_playlists = [_normalize_card(v, "playlist") for v in raw.get("videos", []) or [] if v.get("playlistId")]
    tracks: List[Dict[str, Any]] = []
    # Fetch actual top tracks from the Top 100 / Daily Top chart playlist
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

    artists = [_normalize_card(a, "artist") for a in raw.get("artists", []) or []]
    genres = [_normalize_card(g, "playlist") for g in raw.get("genres", []) or []]
    countries = raw.get("countries", {}).get("options", [])
    res = {
        "country": country,
        "countries": countries,
        "tracks": tracks,
        "artists": artists,
        "playlists": chart_video_playlists + genres,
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


def get_smart_next_tracks(video_id: str, learning_ctx: Dict[str, Any], limit: int = 25) -> List[Dict[str, Any]]:
    """
    Smart next-song recommender combining:
    1) YouTube Music Watch/Radio candidates for the current track
    2) Positive-affinity artist & track signals learned from completions, likes, and playlist adds
    3) Transition co-occurrence weights (what the user enjoys right after this song)
    4) Penalties for recent plays and early skips + artist-streak diversity clamping
    """
    candidates: Dict[str, Tuple[Dict[str, Any], float]] = {}

    # 1. Watch radio from current track (ordered by YT relevance)
    radio = get_radio_tracks(video_id, limit=30)
    for idx, t in enumerate(radio):
        if t["video_id"] == video_id:
            continue
        base_rel = max(1.0, 12.0 - idx * 0.35)
        candidates[t["video_id"]] = (t, base_rel)

    # 2. Blend in candidates from user's top-affinity tracks/artists
    track_scores = learning_ctx.get("track_scores") or {}
    transitions = learning_ctx.get("transitions") or {}
    artist_scores = learning_ctx.get("artist_scores") or {}
    recent_ids = learning_ctx.get("recent_ids") or []
    recent_set = set(recent_ids[:10])

    # Add positive-affinity learned tracks as candidate pool
    for vid, sig in track_scores.items():
        if vid == video_id or sig.get("affinity_score", 0) <= 0.5:
            continue
        if vid not in candidates and sig.get("title"):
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
                    "thumbnail": sig.get("thumbnail", ""),
                    "is_explicit": False,
                    "views": "",
                    "video_type": "",
                },
                3.0,
            )

    # 3. Blend in fresh discovery tracks from current trending charts so next songs stay new
    try:
        chart_tracks = get_charts("US").get("tracks", [])
        for tr in chart_tracks[:6]:
            vid = tr.get("video_id")
            if vid and vid != video_id and vid not in candidates and vid not in recent_set:
                candidates[vid] = (tr, 4.2)
    except Exception:
        pass

    # Score all candidates
    scored: List[Tuple[float, Dict[str, Any]]] = []
    for vid, (track, base_score) in candidates.items():
        primary_artist = (track.get("artist") or "").split(",")[0].strip().lower()
        a_aff = float(artist_scores.get(primary_artist, 0.0)) * 0.65
        t_sig = track_scores.get(vid) or {}
        t_aff = float(t_sig.get("affinity_score", 0.0)) * 0.75
        skip_pen = float(t_sig.get("skips", 0)) * 3.0
        trans_boost = float(transitions.get(vid, 0.0)) * 1.4
        recent_pen = 18.0 if vid in recent_set else 0.0
        novelty = 1.5 if vid not in track_scores else 0.0
        final_score = base_score + a_aff + t_aff + trans_boost + novelty - skip_pen - recent_pen
        scored.append((final_score, track))

    scored.sort(key=lambda x: x[0], reverse=True)

    # Diversity pass: avoid 3+ consecutive tracks from the exact same artist
    ordered: List[Dict[str, Any]] = []
    deferred: List[Dict[str, Any]] = []
    last_artists: List[str] = []
    for _, tr in scored:
        art = (tr.get("artist") or "").split(",")[0].strip().lower()
        if len(last_artists) >= 2 and last_artists[-1] == art and last_artists[-2] == art:
            deferred.append(tr)
            continue
        ordered.append(tr)
        last_artists.append(art)
        if len(ordered) >= limit:
            break
    for tr in deferred:
        if len(ordered) >= limit:
            break
        ordered.append(tr)
    return ordered[:limit]


def get_home_feed(country: str = "US", recent_history: Optional[List[Dict[str, Any]]] = None) -> Dict[str, Any]:
    charts = get_charts(country=country)
    moods = get_moods_and_genres()

    # Fetch featured playlists from top mood categories (cached)
    featured_playlists: List[Dict[str, Any]] = []
    mood_list = (moods.get("Moods & moments") or [])[:3] + (moods.get("Genres") or [])[:3]
    for m in mood_list:
        params = m.get("params")
        if not params:
            continue
        try:
            pls = get_mood_playlists(params)[:4]
            featured_playlists.extend(pls)
        except Exception:
            continue

    # Deduplicate featured playlists
    seen_ids = set()
    unique_featured = []
    for p in featured_playlists:
        bid = p.get("browse_id")
        if bid and bid not in seen_ids:
            seen_ids.add(bid)
            unique_featured.append(p)

    # Personalized "Made For You" radio recommendations from most recent track
    made_for_you: List[Dict[str, Any]] = []
    seed_vid = recent_history[0]["video_id"] if recent_history else (charts["tracks"][0]["video_id"] if charts["tracks"] else "5NV6Rdv1a3I")
    if seed_vid:
        made_for_you = get_radio_tracks(seed_vid, limit=14)

    # Fresh new song suggestions seeded from current Trending tracks (excluding already-trending & recently played)
    trending_ids = {t["video_id"] for t in charts["tracks"]}
    recent_ids = {r["video_id"] for r in (recent_history or [])}
    trending_suggestions: List[Dict[str, Any]] = []
    seen_sugg = set(trending_ids | recent_ids)
    for seed_tr in charts["tracks"][:3]:
        for cand in get_radio_tracks(seed_tr["video_id"], limit=10):
            vid = cand["video_id"]
            if vid not in seen_sugg:
                seen_sugg.add(vid)
                trending_suggestions.append(cand)
            if len(trending_suggestions) >= 12:
                break
        if len(trending_suggestions) >= 12:
            break

    return {
        "quick_picks": charts["tracks"][:6],
        "trending_tracks": charts["tracks"][:15],
        "trending_suggestions": trending_suggestions[:12],
        "top_artists": charts["artists"][:12],
        "chart_playlists": charts["playlists"][:10],
        "featured_playlists": unique_featured[:16],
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
