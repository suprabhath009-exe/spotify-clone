import asyncio
import mimetypes
import os
import re
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Dict, List, Optional

import httpx
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from . import db, youtube_service as yt

FRONTEND_DIR = Path(__file__).resolve().parent.parent / "frontend"

_http_client: Optional[httpx.AsyncClient] = None


@asynccontextmanager
async def lifespan(app: FastAPI):
    global _http_client
    db.init_db()
    _http_client = httpx.AsyncClient(
        timeout=httpx.Timeout(30.0, read=60.0),
        follow_redirects=True,
        limits=httpx.Limits(max_connections=40, max_keepalive_connections=20),
    )
    yield
    if _http_client:
        await _http_client.aclose()


app = FastAPI(title="Spotify Clone (YouTube Audio Engine)", lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


# -------------------- Pydantic Models --------------------


class TrackPayload(BaseModel):
    video_id: str
    title: str
    artist: str = "Unknown Artist"
    artist_id: str = ""
    album: str = ""
    album_id: str = ""
    duration: str = ""
    duration_sec: int = 0
    thumbnail: str = ""


class PlaylistCreate(BaseModel):
    title: str = "My Playlist"
    description: str = ""
    cover_url: str = ""
    folder_name: str = ""


class PlaylistUpdate(BaseModel):
    title: Optional[str] = None
    description: Optional[str] = None
    cover_url: Optional[str] = None
    folder_name: Optional[str] = None
    is_pinned: Optional[bool] = None
    is_public: Optional[bool] = None


class PlaylistReorder(BaseModel):
    entry_ids: List[int] = Field(default_factory=list)


class AlbumTogglePayload(BaseModel):
    album_id: str
    title: str
    artist: str = ""
    artist_id: str = ""
    year: str = ""
    thumbnail: str = ""


class ArtistTogglePayload(BaseModel):
    artist_id: str
    name: str
    thumbnail: str = ""
    subscribers: str = ""


class SavedPlaylistPayload(BaseModel):
    browse_id: str
    title: str
    author: str = "YouTube Music"
    thumbnail: str = ""
    track_count: str = ""


class PlayHistoryPayload(BaseModel):
    track: TrackPayload
    context_type: str = ""
    context_id: str = ""


class LearningSignalPayload(BaseModel):
    track: TrackPayload
    signal_type: str = "play"
    prev_video_id: str = ""


class ProfileUpdatePayload(BaseModel):
    display_name: Optional[str] = None
    avatar_color: Optional[str] = None
    settings: Optional[Dict[str, Any]] = None


class PlaybackStatePayload(BaseModel):
    track: TrackPayload
    currentTime: float = 0.0
    duration: float = 0.0
    contextMeta: Optional[Dict[str, Any]] = None


# -------------------- Discovery & YouTube Music API --------------------


@app.get("/api/health")
async def health():
    return {"status": "ok"}


@app.get("/api/home")
async def api_home(country: str = Query("IN")):
    recent = db.get_recent_history(5)
    seed_vid = recent[0]["video_id"] if recent else ""
    ctx = db.get_learning_context(seed_vid)
    try:
        data = await asyncio.to_thread(yt.get_home_feed, country, recent, ctx)
        data["recently_played"] = db.get_recent_history(12)
        return data
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Failed to load home feed: {exc}")


@app.get("/api/search/suggestions")
async def api_search_suggestions(q: str = Query("")):
    suggestions = await asyncio.to_thread(yt.get_search_suggestions, q)
    return {"suggestions": suggestions}


@app.get("/api/search")
async def api_search(
    q: str = Query(""),
    filter: str = Query("all"),
    limit: int = Query(20, ge=1, le=50),
):
    if not q.strip():
        return {"songs": [], "videos": [], "albums": [], "artists": [], "playlists": [], "top_result": None}
    try:
        return await asyncio.to_thread(yt.search_youtube_music, q, filter, limit)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Search failed: {exc}")


@app.get("/api/moods")
async def api_moods():
    return await asyncio.to_thread(yt.get_moods_and_genres)


@app.get("/api/moods/playlists")
async def api_mood_playlists(params: str = Query(...)):
    try:
        items = await asyncio.to_thread(yt.get_mood_playlists, params)
        return {"playlists": items}
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc))


@app.get("/api/charts")
async def api_charts(country: str = Query("IN")):
    lang_priority = db.get_profile().get("settings", {}).get("language_priority", "telugu_hindi")
    try:
        return await asyncio.to_thread(yt.get_charts, country, lang_priority)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc))


@app.get("/api/artist/{artist_id}")
async def api_artist(artist_id: str):
    try:
        return await asyncio.to_thread(yt.get_artist_detail, artist_id)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Artist lookup failed: {exc}")


@app.get("/api/album/{album_id}")
async def api_album(album_id: str):
    try:
        return await asyncio.to_thread(yt.get_album_detail, album_id)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Album lookup failed: {exc}")


@app.get("/api/yt-playlist/{browse_id}")
async def api_yt_playlist(browse_id: str, limit: int = Query(100, ge=1, le=200)):
    try:
        return await asyncio.to_thread(yt.get_playlist_detail, browse_id, limit)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Playlist lookup failed: {exc}")


@app.get("/api/radio/{video_id}")
async def api_radio(video_id: str, limit: int = Query(25, ge=1, le=50)):
    ctx = db.get_learning_context(video_id)
    tracks = await asyncio.to_thread(yt.get_smart_next_tracks, video_id, ctx, limit)
    return {"tracks": tracks}


@app.post("/api/learn/signal")
async def api_learn_signal(payload: LearningSignalPayload):
    db.record_learning_signal(payload.track.model_dump(), payload.signal_type, payload.prev_video_id)
    return {"ok": True}


@app.post("/api/prefetch/{video_id}")
async def api_prefetch(video_id: str, quality: str = Query("high")):
    try:
        info = await asyncio.to_thread(yt.extract_stream_info, video_id, quality, False)
        return {"ok": True, "video_id": video_id, "mime_type": info.get("mime_type")}
    except Exception:
        return {"ok": False, "video_id": video_id}


@app.get("/api/lyrics/{video_id}")
async def api_lyrics(video_id: str, title: str = Query(""), artist: str = Query("")):
    return await asyncio.to_thread(yt.get_track_lyrics, video_id, title, artist)


@app.get("/api/img")
async def api_image_proxy(u: str = Query(""), vid: str = Query("")):
    candidates: List[str] = []
    if u.startswith("http"):
        u544 = yt._upgrade_thumb_url(u)
        if u544:
            candidates.append(u544)
        if u != u544:
            candidates.append(u)
        if "googleusercontent.com" in u or "ggpht.com" in u:
            candidates.append(re.sub(r"=s\d+(?=[-&?]|$)", "=s226", re.sub(r"=w\d+-h\d+", "=w226-h226", u)))
            candidates.append(re.sub(r"=s\d+(?=[-&?]|$)", "=s120", re.sub(r"=w\d+-h\d+", "=w120-h120", u)))
        if "ytimg.com/vi/" in u:
            candidates.append(re.sub(r"/(maxresdefault|sddefault)\.(jpg|webp)", "/hqdefault.jpg", u, flags=re.IGNORECASE))
    if vid:
        candidates.append(f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg")

    assert _http_client is not None
    seen = set()
    for cand in candidates:
        if not cand or cand in seen:
            continue
        seen.add(cand)
        try:
            resp = await _http_client.get(
                cand,
                headers={"User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"},
            )
            ctype = resp.headers.get("content-type", "")
            if resp.status_code == 200 and ctype.startswith("image/") and len(resp.content) > 100:
                return StreamingResponse(
                    iter([resp.content]),
                    media_type=ctype,
                    headers={"Cache-Control": "public, max-age=604800", "Access-Control-Allow-Origin": "*"},
                )
        except Exception:
            continue
    raise HTTPException(status_code=404, detail="Image not found")


# -------------------- Audio & Video Stream Proxy --------------------


@app.get("/api/stream/{video_id}")
async def api_stream(
    video_id: str,
    request: Request,
    quality: str = Query("high"),
    video: bool = Query(False),
):
    # 1. Serve offline downloaded file if available and not requesting video
    if not video:
        dl = db.get_download(video_id)
        if dl and os.path.exists(dl["file_path"]):
            return FileResponse(
                dl["file_path"],
                media_type=dl.get("mime_type") or "audio/mp4",
                filename=f"{video_id}{Path(dl['file_path']).suffix}",
            )

    # 2. Extract stream URL via yt-dlp
    try:
        info = await asyncio.to_thread(yt.extract_stream_info, video_id, quality, video)
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"YouTube extraction failed: {exc}")

    stream_url = info["stream_url"]
    mime_type = info["mime_type"]
    req_headers: Dict[str, str] = {}
    for k, v in (info.get("http_headers") or {}).items():
        if k.lower() in ("user-agent", "referer", "origin"):
            req_headers[k] = v

    range_header = request.headers.get("range")
    if range_header:
        req_headers["Range"] = range_header

    assert _http_client is not None

    async def open_upstream(url: str, headers: Dict[str, str]):
        req = _http_client.build_request("GET", url, headers=headers)
        return await _http_client.send(req, stream=True)

    resp = await open_upstream(stream_url, req_headers)
    if resp.status_code in (403, 404, 410):
        await resp.aclose()
        # Cached stream URL might have expired; refresh once
        cache_key = f"{video_id}:{quality}:{'vid' if video else 'aud'}"
        yt._stream_cache.pop(cache_key, None)
        info = await asyncio.to_thread(yt.extract_stream_info, video_id, quality, video)
        stream_url = info["stream_url"]
        resp = await open_upstream(stream_url, req_headers)

    if resp.status_code >= 400:
        await resp.aclose()
        raise HTTPException(status_code=502, detail=f"Upstream audio returned HTTP {resp.status_code}")

    passthrough_headers: Dict[str, str] = {
        "Accept-Ranges": "bytes",
        "Cache-Control": "no-cache",
    }
    for h in ("content-length", "content-range"):
        if h in resp.headers:
            passthrough_headers[h.title()] = resp.headers[h]

    content_type = resp.headers.get("content-type") or mime_type

    async def body_iter():
        try:
            async for chunk in resp.aiter_bytes(chunk_size=65536):
                yield chunk
        finally:
            await resp.aclose()

    return StreamingResponse(
        body_iter(),
        status_code=resp.status_code,
        media_type=content_type,
        headers=passthrough_headers,
    )


# -------------------- Library, Playlists, Likes, Downloads, History --------------------


@app.get("/api/library")
async def api_library():
    return db.get_library_snapshot()


@app.put("/api/profile")
async def api_update_profile(payload: ProfileUpdatePayload):
    return db.update_profile(
        display_name=payload.display_name,
        avatar_color=payload.avatar_color,
        settings=payload.settings,
    )


@app.get("/api/playlists")
async def api_list_playlists():
    return {"playlists": db.list_playlists()}


@app.post("/api/playlists")
async def api_create_playlist(payload: PlaylistCreate):
    return db.create_playlist(
        title=payload.title,
        description=payload.description,
        cover_url=payload.cover_url,
        folder_name=payload.folder_name,
    )


@app.get("/api/playlists/{playlist_id}")
async def api_get_playlist(playlist_id: str):
    pl = db.get_playlist(playlist_id)
    if not pl:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return pl


@app.patch("/api/playlists/{playlist_id}")
async def api_update_playlist(playlist_id: str, payload: PlaylistUpdate):
    pl = db.update_playlist(
        playlist_id,
        title=payload.title,
        description=payload.description,
        cover_url=payload.cover_url,
        folder_name=payload.folder_name,
        is_pinned=payload.is_pinned,
        is_public=payload.is_public,
    )
    if not pl:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return pl


@app.delete("/api/playlists/{playlist_id}")
async def api_delete_playlist(playlist_id: str):
    ok = db.delete_playlist(playlist_id)
    if not ok:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return {"deleted": True}


@app.post("/api/playlists/{playlist_id}/tracks")
async def api_add_track(playlist_id: str, track: TrackPayload):
    pl = db.add_track_to_playlist(playlist_id, track.model_dump())
    if not pl:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return pl


@app.delete("/api/playlists/{playlist_id}/tracks/{entry_id}")
async def api_remove_track(playlist_id: str, entry_id: int):
    pl = db.remove_track_from_playlist(playlist_id, entry_id)
    if not pl:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return pl


@app.put("/api/playlists/{playlist_id}/reorder")
async def api_reorder_playlist(playlist_id: str, payload: PlaylistReorder):
    pl = db.reorder_playlist_tracks(playlist_id, payload.entry_ids)
    if not pl:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return pl


@app.get("/api/playlists/{playlist_id}/export")
async def api_export_playlist(playlist_id: str):
    pl = db.get_playlist(playlist_id)
    if not pl:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return JSONResponse(
        content=pl,
        headers={"Content-Disposition": f'attachment; filename="{pl["title"]}.json"'},
    )


@app.post("/api/likes/toggle")
async def api_toggle_like(track: TrackPayload):
    return db.toggle_like_track(track.model_dump())


@app.post("/api/albums/toggle")
async def api_toggle_album(album: AlbumTogglePayload):
    return db.toggle_save_album(album.model_dump())


@app.post("/api/artists/toggle")
async def api_toggle_artist(artist: ArtistTogglePayload):
    return db.toggle_follow_artist(artist.model_dump())


@app.post("/api/saved-playlists/toggle")
async def api_toggle_saved_playlist(pl: SavedPlaylistPayload):
    return db.toggle_save_playlist(pl.model_dump())


@app.post("/api/playback-state")
async def api_save_playback_state(payload: PlaybackStatePayload):
    db.save_playback_state(
        payload.track.model_dump(),
        payload.currentTime,
        payload.duration,
        payload.contextMeta,
    )
    return {"ok": True}


@app.post("/api/history")
async def api_record_history(payload: PlayHistoryPayload):
    db.record_play(payload.track.model_dump(), payload.context_type, payload.context_id)
    return {"ok": True}


@app.get("/api/history")
async def api_get_history(limit: int = Query(30)):
    return {"recent": db.get_recent_history(limit)}


@app.get("/api/stats")
async def api_stats():
    return db.get_listening_stats()


@app.post("/api/downloads")
async def api_download_track(track: TrackPayload):
    existing = db.get_download(track.video_id)
    if existing:
        return existing
    try:
        res = await asyncio.to_thread(yt.download_track_audio, track.video_id)
        saved = db.save_download(
            track.model_dump(),
            file_path=res["file_path"],
            mime_type=res["mime_type"],
            file_size=res["file_size"],
        )
        return saved
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Offline download failed: {exc}")


@app.delete("/api/downloads/{video_id}")
async def api_delete_download(video_id: str):
    ok = db.delete_download(video_id)
    return {"deleted": ok}


@app.get("/api/downloads/{video_id}/file")
async def api_get_downloaded_file(video_id: str):
    dl = db.get_download(video_id)
    if not dl or not os.path.exists(dl["file_path"]):
        raise HTTPException(status_code=404, detail="Downloaded file not found")
    ext = Path(dl["file_path"]).suffix or ".m4a"
    safe_title = "".join(c for c in dl["title"] if c.isalnum() or c in (" ", "-", "_")).strip() or video_id
    return FileResponse(
        dl["file_path"],
        media_type=dl.get("mime_type") or mimetypes.guess_type(dl["file_path"])[0] or "audio/mp4",
        filename=f"{safe_title}{ext}",
    )


# -------------------- Static Frontend --------------------

if FRONTEND_DIR.exists():
    app.mount("/static", StaticFiles(directory=str(FRONTEND_DIR)), name="static")


@app.get("/{full_path:path}")
async def serve_spa(full_path: str):
    if full_path.startswith("api/"):
        raise HTTPException(status_code=404, detail="Not found")
    target = FRONTEND_DIR / full_path
    if full_path and target.is_file():
        return FileResponse(str(target))
    index = FRONTEND_DIR / "index.html"
    if index.exists():
        return FileResponse(str(index))
    return JSONResponse({"message": "Frontend not built yet"})
