async function request(url, options = {}) {
  const res = await fetch(url, {
    headers: { "Content-Type": "application/json", ...(options.headers || {}) },
    ...options,
  });
  if (!res.ok) {
    let detail = `HTTP ${res.status}`;
    try {
      const body = await res.json();
      detail = body.detail || detail;
    } catch (_) {}
    throw new Error(detail);
  }
  return res.json();
}

export const api = {
  getHome: (country = "IN") => request(`/api/home?country=${encodeURIComponent(country)}`),
  getSearchSuggestions: (q) => request(`/api/search/suggestions?q=${encodeURIComponent(q)}`),
  search: (q, filter = "all", limit = 20) =>
    request(`/api/search?q=${encodeURIComponent(q)}&filter=${encodeURIComponent(filter)}&limit=${limit}`),
  getMoods: () => request("/api/moods"),
  getMoodPlaylists: (params) => request(`/api/moods/playlists?params=${encodeURIComponent(params)}`),
  getCharts: (country = "IN") => request(`/api/charts?country=${encodeURIComponent(country)}`),
  getArtist: (id) => request(`/api/artist/${encodeURIComponent(id)}`),
  getAlbum: (id) => request(`/api/album/${encodeURIComponent(id)}`),
  getYtPlaylist: (id) => request(`/api/yt-playlist/${encodeURIComponent(id)}`),
  getRadio: (videoId, limit = 25) => request(`/api/radio/${encodeURIComponent(videoId)}?limit=${limit}`),
  learnSignal: (track, signalType, prevVideoId = "") =>
    request("/api/learn/signal", {
      method: "POST",
      body: JSON.stringify({ track, signal_type: signalType, prev_video_id: prevVideoId }),
    }),
  prefetchTrack: (videoId, quality = "high") =>
    request(`/api/prefetch/${encodeURIComponent(videoId)}?quality=${encodeURIComponent(quality)}`, { method: "POST" }),
  getLyrics: (videoId, title = "", artist = "") =>
    request(`/api/lyrics/${encodeURIComponent(videoId)}?title=${encodeURIComponent(title)}&artist=${encodeURIComponent(artist)}`),

  getLibrary: () => request("/api/library"),
  updateProfile: (payload) => request("/api/profile", { method: "PUT", body: JSON.stringify(payload) }),

  createPlaylist: (payload) => request("/api/playlists", { method: "POST", body: JSON.stringify(payload) }),
  getPlaylist: (id) => request(`/api/playlists/${encodeURIComponent(id)}`),
  updatePlaylist: (id, payload) =>
    request(`/api/playlists/${encodeURIComponent(id)}`, { method: "PATCH", body: JSON.stringify(payload) }),
  deletePlaylist: (id) => request(`/api/playlists/${encodeURIComponent(id)}`, { method: "DELETE" }),
  addTrackToPlaylist: (playlistId, track) =>
    request(`/api/playlists/${encodeURIComponent(playlistId)}/tracks`, { method: "POST", body: JSON.stringify(track) }),
  removeTrackFromPlaylist: (playlistId, entryId) =>
    request(`/api/playlists/${encodeURIComponent(playlistId)}/tracks/${entryId}`, { method: "DELETE" }),
  reorderPlaylist: (playlistId, entryIds) =>
    request(`/api/playlists/${encodeURIComponent(playlistId)}/reorder`, {
      method: "PUT",
      body: JSON.stringify({ entry_ids: entryIds }),
    }),

  toggleLike: (track) => request("/api/likes/toggle", { method: "POST", body: JSON.stringify(track) }),
  toggleSaveAlbum: (album) => request("/api/albums/toggle", { method: "POST", body: JSON.stringify(album) }),
  toggleFollowArtist: (artist) => request("/api/artists/toggle", { method: "POST", body: JSON.stringify(artist) }),
  toggleSavePlaylist: (pl) => request("/api/saved-playlists/toggle", { method: "POST", body: JSON.stringify(pl) }),

  savePlaybackState: (payload) =>
    request("/api/playback-state", {
      method: "POST",
      body: JSON.stringify(payload),
    }),
  recordHistory: (track, contextType = "", contextId = "") =>
    request("/api/history", {
      method: "POST",
      body: JSON.stringify({ track, context_type: contextType, context_id: contextId }),
    }),
  getHistory: (limit = 30) => request(`/api/history?limit=${limit}`),
  getStats: () => request("/api/stats"),

  downloadTrack: (track) => request("/api/downloads", { method: "POST", body: JSON.stringify(track) }),
  deleteDownload: (videoId) => request(`/api/downloads/${encodeURIComponent(videoId)}`, { method: "DELETE" }),
};
