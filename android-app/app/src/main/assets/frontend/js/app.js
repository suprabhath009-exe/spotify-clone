import { api } from "./api.js";
import { audioEngine } from "./audio.js";
import {
  applyLibrarySnapshot,
  currentRoute,
  emit,
  formatTime,
  navBack,
  navForward,
  navigate,
  state,
  subscribe,
} from "./state.js";
import {
  esc,
  openEqualizerModal,
  renderLibrarySidebar,
  renderLyricsView,
  renderRightPanel,
  renderRoute,
  renderTrackTable,
  setAmbientColorFromImage,
  showToast,
  upgradeThumb,
} from "./views.js";

let searchDebounce = null;
let suggestDebounce = null;
let dragEntryId = null;
let dragPlaylistId = null;
let lastSavedSnapAt = 0;
let lastDbSnapAt = 0;

const LAST_PLAYBACK_KEY = "spotify_last_playback_v1";

function savePlaybackSnapshot(force = false) {
  if (!state.currentTrack) return;
  const now = Date.now();
  if (!force && now - lastSavedSnapAt < 3500) return;
  lastSavedSnapAt = now;
  const trackCopy = { ...state.currentTrack, thumbnail: upgradeThumb(state.currentTrack.thumbnail) };
  const curTime = Number(state.currentTime || 0);
  const dur = Number(state.duration || state.currentTrack.duration_sec || 0);
  try {
    const startSlice = Math.max(0, state.contextIndex);
    const sliceQueue = (state.contextQueue || []).slice(startSlice, startSlice + 25);
    const payload = {
      track: trackCopy,
      currentTime: curTime,
      duration: dur,
      contextMeta: state.contextMeta,
      contextQueue: sliceQueue,
      contextIndex: 0,
      shuffle: state.shuffle,
      repeatMode: state.repeatMode,
      updatedAt: now,
    };
    localStorage.setItem(LAST_PLAYBACK_KEY, JSON.stringify(payload));
  } catch (_) {}

  if (force || now - lastDbSnapAt >= 10000) {
    lastDbSnapAt = now;
    const dbPayload = {
      track: trackCopy,
      currentTime: curTime,
      duration: dur,
      contextMeta: state.contextMeta || {},
    };
    api.savePlaybackState(dbPayload).catch(() => {});
  }
}

function restoreLastPlayback() {
  // 1. Check if Android PlaybackService already has an active track loaded
  try {
    if (audioEngine.isAndroid && window.AndroidPlayer?.getPlaybackState) {
      const live = JSON.parse(window.AndroidPlayer.getPlaybackState() || "{}");
      if (live.hasLoaded && live.track && live.videoId) {
        const tr = { ...live.track, thumbnail: upgradeThumb(live.track.thumbnail) };
        state.currentTrack = tr;
        state.isPlaying = !!live.isPlaying;
        state.isBuffering = !!live.isBuffering;
        state.currentTime = Number(live.posSec || 0);
        state.duration = Number(live.durSec || tr.duration_sec || 0);
        audioEngine.loadedVideoId = live.videoId;
        audioEngine.pendingResumeTime = 0;
        setAmbientColorFromImage(tr.thumbnail);
        emit("track");
        emit("playback");
        emit("time");
        renderRightPanel();
        updateTrackRowsPlayingState();
        return;
      }
    }
  } catch (_) {}

  // 2. Restore from localStorage, or SQLite playback_state (state.lastPlayback), or play_history (state.lastPlayed)
  try {
    let localSnap = null;
    try {
      const raw = localStorage.getItem(LAST_PLAYBACK_KEY);
      if (raw) localSnap = JSON.parse(raw);
    } catch (_) {}

    const dbSnap = state.lastPlayback;
    const snap =
      localSnap?.track && dbSnap?.track
        ? Number(localSnap.updatedAt || 0) >= Number(dbSnap.updatedAt || 0) * 1000
          ? localSnap
          : dbSnap
        : localSnap?.track
        ? localSnap
        : dbSnap?.track
        ? dbSnap
        : null;

    const track = snap?.track || state.lastPlayed;
    if (!track || !track.video_id) return;

    const restoredTrack = { ...track, thumbnail: upgradeThumb(track.thumbnail) };
    const dur = Number(snap?.duration || restoredTrack.duration_sec || 0);
    let pos = Number(snap?.currentTime || 0);
    if (dur > 0 && pos >= dur - 5) pos = 0;

    state.currentTrack = restoredTrack;
    state.isPlaying = false;
    state.isBuffering = false;
    state.duration = dur;
    state.currentTime = pos;
    state.contextMeta =
      snap?.contextMeta && snap.contextMeta.label
        ? snap.contextMeta
        : { type: "history", id: "", label: "Recently Played" };
    state.contextQueue = Array.isArray(snap?.contextQueue) && snap.contextQueue.length ? snap.contextQueue : [restoredTrack];
    state.contextIndex = Number.isInteger(snap?.contextIndex) ? snap.contextIndex : 0;
    state.shuffle = !!snap?.shuffle;
    state.repeatMode = snap?.repeatMode || "off";

    audioEngine.loadedVideoId = null;
    audioEngine.pendingResumeTime = pos;
    audioEngine.syncAndroidQueue();

    setAmbientColorFromImage(restoredTrack.thumbnail);
    emit("track");
    emit("playback");
    emit("time");
    renderRightPanel();
    updateTrackRowsPlayingState();

    // Prefetch restored track in background so tapping Play starts instantly
    const quality = state.profile.settings?.audio_quality || "high";
    api.prefetchTrack(restoredTrack.video_id, quality).catch(() => {});
  } catch (_) {}
}

// -------------------- Playback Queue Controller --------------------

function shuffleArray(arr) {
  const copy = [...arr];
  for (let i = copy.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [copy[i], copy[j]] = [copy[j], copy[i]];
  }
  return copy;
}

async function playTracks(tracks, startIndex = 0, contextMeta = { type: "list", id: "", label: "YOUTUBE MUSIC" }) {
  if (!tracks || !tracks.length) {
    showToast("No playable tracks found", "error");
    return;
  }
  state.originalContextTracks = [...tracks];
  state.contextMeta = contextMeta;
  const chosen = tracks[startIndex] || tracks[0];

  if (state.shuffle) {
    const others = tracks.filter((_, idx) => idx !== startIndex);
    state.contextQueue = [chosen, ...shuffleArray(others)];
    state.contextIndex = 0;
  } else {
    state.contextQueue = [...tracks];
    state.contextIndex = startIndex;
  }

  await startTrack(chosen, false);
}

async function prefetchUpcoming(currentTrack) {
  try {
    const quality = state.profile.settings?.audio_quality || "high";
    const remainingCtx = state.contextQueue.slice(state.contextIndex + 1);
    const totalUpcoming = state.userQueue.length + remainingCtx.length;

    if (totalUpcoming < 2 && currentTrack?.video_id && state.profile.settings?.autoplay !== false) {
      const radio = await api.getRadio(currentTrack.video_id, 18);
      const seen = new Set(state.contextQueue.map((t) => t.video_id));
      const fresh = (radio.tracks || []).filter((t) => !seen.has(t.video_id));
      if (fresh.length) {
        state.contextQueue.push(...fresh);
        renderRightPanel();
      }
    }

    audioEngine.syncAndroidQueue();

    const upcoming = [...state.userQueue, ...state.contextQueue.slice(state.contextIndex + 1)];
    for (const nextTr of upcoming.slice(0, 2)) {
      if (nextTr?.video_id) {
        api.prefetchTrack(nextTr.video_id, quality).catch(() => {});
      }
    }
  } catch (_) {}
}

async function startTrack(track, useCrossfade = false, { skipImplicitFeedback = false } = {}) {
  if (!track) return;
  const prevTrack = state.currentTrack;
  if (prevTrack && prevTrack.video_id !== track.video_id) {
    if (!skipImplicitFeedback && audioEngine.loadedVideoId === prevTrack.video_id && state.currentTime > 1) {
      const playedRatio = state.duration > 0 ? state.currentTime / state.duration : 0;
      const sig = playedRatio >= 0.75 ? "complete" : state.currentTime < 25 ? "skip" : "play";
      if (sig === "complete" || sig === "skip") {
        api.learnSignal(prevTrack, sig, "").catch(() => {});
      }
    }
    state.playHistoryStack.push(prevTrack);
    if (state.playHistoryStack.length > 50) state.playHistoryStack.shift();
  }
  setAmbientColorFromImage(track.thumbnail);
  await audioEngine.playTrack(track, {
    useCrossfade,
    contextType: state.contextMeta.type,
    contextId: state.contextMeta.id,
  });
  api.learnSignal(track, "play", prevTrack?.video_id || "").catch(() => {});
  savePlaybackSnapshot(true);
  renderRightPanel();
  updateTrackRowsPlayingState();
  prefetchUpcoming(track);
}

async function playNext(useCrossfade = false, isAutoEnd = false) {
  const prevTrack = state.currentTrack;
  if (prevTrack) {
    const playedRatio = state.duration > 0 ? state.currentTime / state.duration : 0;
    const signal = isAutoEnd || playedRatio >= 0.75 ? "complete" : state.currentTime < 25 ? "skip" : "play";
    api.learnSignal(prevTrack, signal, "").catch(() => {});
  }

  if (state.userQueue.length > 0) {
    const nextTrack = state.userQueue.shift();
    emit("queue");
    await startTrack(nextTrack, useCrossfade, { skipImplicitFeedback: true });
    return;
  }

  if (state.contextIndex + 1 < state.contextQueue.length) {
    state.contextIndex += 1;
    await startTrack(state.contextQueue[state.contextIndex], useCrossfade, { skipImplicitFeedback: true });
    return;
  }

  if (state.repeatMode === "all" && state.contextQueue.length > 0) {
    state.contextIndex = 0;
    await startTrack(state.contextQueue[0], useCrossfade, { skipImplicitFeedback: true });
    return;
  }

  // Autoplay Radio continuation when queue ends (powered by smart learning algorithm)
  if (state.profile.settings?.autoplay !== false && state.currentTrack?.video_id) {
    try {
      const radio = await api.getRadio(state.currentTrack.video_id, 20);
      const seen = new Set(state.contextQueue.map((t) => t.video_id));
      let fresh = (radio.tracks || []).filter((t) => !seen.has(t.video_id));
      if (!fresh.length) {
        const home = await api.getHome(state.profile.settings?.country || "IN").catch(() => null);
        fresh = (home?.trending_tracks || []).filter((t) => !seen.has(t.video_id));
      }
      if (fresh.length) {
        state.contextQueue.push(...fresh);
        state.contextIndex += 1;
        state.contextMeta = { type: "radio", id: state.currentTrack.video_id, label: "Smart Radio" };
        await startTrack(state.contextQueue[state.contextIndex], useCrossfade, { skipImplicitFeedback: true });
        return;
      }
    } catch (_) {}
  }

  state.isPlaying = false;
  emit("playback");
}

async function playPrev() {
  if (state.currentTime > 3) {
    audioEngine.seek(0);
    return;
  }
  if (state.contextIndex > 0) {
    state.contextIndex -= 1;
    await startTrack(state.contextQueue[state.contextIndex], false);
    return;
  }
  if (state.playHistoryStack.length > 0) {
    const prev = state.playHistoryStack.pop();
    await startTrack(prev, false);
    return;
  }
  audioEngine.seek(0);
}

function toggleShuffle() {
  state.shuffle = !state.shuffle;
  if (state.contextQueue.length > 1 && state.currentTrack) {
    const cur = state.currentTrack;
    if (state.shuffle) {
      const rest = state.contextQueue.filter((t, i) => i !== state.contextIndex);
      state.contextQueue = [cur, ...shuffleArray(rest)];
      state.contextIndex = 0;
    } else {
      state.contextQueue = [...state.originalContextTracks];
      const idx = state.contextQueue.findIndex((t) => t.video_id === cur.video_id);
      state.contextIndex = idx >= 0 ? idx : 0;
    }
  }
  emit("playback");
  audioEngine.syncAndroidQueue();
  savePlaybackSnapshot(true);
  renderRightPanel();
}

function cycleRepeat() {
  const order = ["off", "all", "one"];
  state.repeatMode = order[(order.indexOf(state.repeatMode) + 1) % order.length];
  audioEngine.syncAndroidModes();
  savePlaybackSnapshot(true);
  emit("playback");
}

function addToQueue(track) {
  state.userQueue.push(track);
  audioEngine.syncAndroidQueue();
  showToast(`Added "${track.title}" to queue`);
  renderRightPanel();
}

async function refreshLibrary() {
  const snap = await api.getLibrary();
  applyLibrarySnapshot(snap);
  updateProfileUi();
}

// -------------------- UI Sync Functions --------------------

function updateTrackRowsPlayingState() {
  const curId = state.currentTrack?.video_id;
  document.querySelectorAll(".track-row").forEach((row) => {
    const isPlaying = row.dataset.videoId === curId;
    row.classList.toggle("playing", isPlaying);
  });
}

function updateProfileUi() {
  const name = state.profile.display_name || "S";
  document.getElementById("profile-avatar-letter").textContent = name[0].toUpperCase();
  document.getElementById("profile-avatar-letter").style.background = state.profile.avatar_color || "#1DB954";
  document.getElementById("dropdown-user-name").textContent = name;
  document.getElementById("workspace").classList.toggle("compact-left", !!state.profile.settings?.compact_library);
}

function updatePlayerBar() {
  const t = state.currentTrack;
  document.body.classList.toggle("has-track", !!t);
  const thumb = document.getElementById("player-thumb");
  const placeholder = document.getElementById("player-art-placeholder");
  const titleEl = document.getElementById("player-title");
  const artistEl = document.getElementById("player-artist");
  const likeBtn = document.getElementById("btn-player-like");
  const offlineBadge = document.getElementById("player-offline-badge");

  if (t) {
    const hdThumb = upgradeThumb(t.thumbnail || "");
    if (thumb.dataset.lastVid !== t.video_id) {
      thumb.dataset.lastVid = t.video_id;
      delete thumb.dataset.thumbStage;
      thumb.removeAttribute("src");
    }
    thumb.dataset.vid = t.video_id || "";
    thumb.src = hdThumb;
    thumb.classList.toggle("hidden", !hdThumb);
    placeholder.classList.toggle("hidden", !!hdThumb);
    titleEl.textContent = t.title;
    artistEl.innerHTML = t.artist_id
      ? `<a href="#" data-open-artist="${esc(t.artist_id)}">${esc(t.artist)}</a>`
      : esc(t.artist);
    const liked = state.likedIds.has(t.video_id);
    likeBtn.classList.toggle("liked", liked);
    document.getElementById("fs-btn-like")?.classList.toggle("liked", liked);
    const dlBtnFs = document.getElementById("fs-btn-download");
    if (dlBtnFs) dlBtnFs.textContent = state.downloadedIds.has(t.video_id) ? "Downloaded ✓" : "Download";
    offlineBadge.classList.toggle("hidden", !state.downloadedIds.has(t.video_id));
    document.title = state.isPlaying ? `${t.title} • ${t.artist}` : "Spotify — Web Player";

    // Fullscreen & Mini player sync
    const fsArt = document.getElementById("fs-art");
    delete fsArt.dataset.thumbStage;
    fsArt.dataset.vid = t.video_id || "";
    fsArt.src = hdThumb;
    document.getElementById("fs-bg").style.backgroundImage = hdThumb ? `url('${hdThumb}')` : "none";
    document.getElementById("fs-title").textContent = t.title;
    document.getElementById("fs-artist").textContent = t.artist;
    document.getElementById("fs-context-label").textContent = `PLAYING FROM ${(state.contextMeta.label || "YOUTUBE MUSIC").toUpperCase()}`;

    const miniArt = document.getElementById("mini-art");
    delete miniArt.dataset.thumbStage;
    miniArt.dataset.vid = t.video_id || "";
    miniArt.src = hdThumb;
    document.getElementById("mini-title").textContent = t.title;
    document.getElementById("mini-artist").textContent = t.artist;
  }

  document.getElementById("icon-play").classList.toggle("hidden", state.isPlaying);
  document.getElementById("icon-pause").classList.toggle("hidden", !state.isPlaying);
  document.getElementById("fs-icon-play")?.classList.toggle("hidden", state.isPlaying);
  document.getElementById("fs-icon-pause")?.classList.toggle("hidden", !state.isPlaying);
  document.getElementById("mini-play").textContent = state.isPlaying ? "⏸" : "▶";

  document.getElementById("btn-shuffle").classList.toggle("active", state.shuffle);
  document.getElementById("fs-btn-shuffle").classList.toggle("active", state.shuffle);
  const repBtn = document.getElementById("btn-repeat");
  repBtn.classList.toggle("active", state.repeatMode !== "off");
  document.getElementById("repeat-one-badge").classList.toggle("hidden", state.repeatMode !== "one");
  document.getElementById("fs-btn-repeat").classList.toggle("active", state.repeatMode !== "off");
  document.getElementById("fs-repeat-one-badge")?.classList.toggle("hidden", state.repeatMode !== "one");
  document.getElementById("btn-video-mode").classList.toggle("active", state.videoMode);
}

function updateProgressUi() {
  const dur = state.duration || 0;
  const cur = state.currentTime || 0;
  const pct = dur > 0 ? Math.min(100, (cur / dur) * 100) : 0;

  document.getElementById("time-elapsed").textContent = formatTime(cur);
  document.getElementById("time-total").textContent = state.showRemainingTime ? `-${formatTime(Math.max(0, dur - cur))}` : formatTime(dur);
  document.getElementById("seek-fill").style.width = `${pct}%`;
  const seekSlider = document.getElementById("seek-slider");
  if (document.activeElement !== seekSlider) {
    seekSlider.value = Math.round(pct * 10);
  }

  document.getElementById("fs-elapsed").textContent = formatTime(cur);
  document.getElementById("fs-total").textContent = formatTime(dur);
  document.getElementById("fs-seek-fill").style.width = `${pct}%`;
  const mobProg = document.getElementById("mob-player-progress-fill");
  if (mobProg) mobProg.style.width = `${pct}%`;
  const fsSlider = document.getElementById("fs-seek-slider");
  if (document.activeElement !== fsSlider) {
    fsSlider.value = Math.round(pct * 10);
  }

  // Update active synced lyric line if lyrics view or fullscreen is open
  if (state.lyrics?.synced && state.lyrics.lines?.length) {
    const lines = state.lyrics.lines;
    let activeIdx = -1;
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].time <= cur + 0.15) activeIdx = i;
      else break;
    }
    const route = currentRoute();
    if (route.route === "lyrics") {
      document.querySelectorAll("#lyrics-lines-wrap .lyrics-line").forEach((el, idx) => {
        el.classList.toggle("active", idx === activeIdx);
        el.classList.toggle("passed", idx < activeIdx);
      });
    }
    if (state.fullscreenOpen) {
      document.querySelectorAll("#fs-lyrics-col .lyrics-line").forEach((el, idx) => {
        const wasActive = el.classList.contains("active");
        el.classList.toggle("active", idx === activeIdx);
        el.classList.toggle("passed", idx < activeIdx);
        if (idx === activeIdx && !wasActive) {
          el.scrollIntoView({ block: "center", behavior: "smooth" });
        }
      });
    }
  }
}

function updateFullscreenLyrics() {
  const box = document.getElementById("fs-lyrics-col");
  if (!box) return;
  const lyr = state.lyrics;
  if (!lyr) {
    box.innerHTML = `<div class="fs-lyrics-empty" style="color:var(--text-subdued);font-size:20px;">Loading lyrics...</div>`;
    return;
  }
  if (lyr.synced && lyr.lines?.length) {
    box.innerHTML = lyr.lines
      .map((l) => `<div class="lyrics-line" data-seek-time="${l.time}">${esc(l.text || "♪")}</div>`)
      .join("");
  } else if (lyr.plain) {
    box.innerHTML = `<div style="font-size:22px;font-weight:700;line-height:1.65;white-space:pre-line;">${esc(lyr.plain)}</div>`;
  } else {
    box.innerHTML = `<div style="color:var(--text-subdued);font-size:20px;">No lyrics available for this track.</div>`;
  }
}

function updateNavButtons() {
  document.getElementById("btn-nav-back").disabled = state.navIndex <= 0;
  document.getElementById("btn-nav-forward").disabled = state.navIndex >= state.navStack.length - 1;
  const route = currentRoute().route;
  document.getElementById("btn-home").classList.toggle("active", route === "home");
  document.getElementById("btn-lyrics").classList.toggle("active", route === "lyrics");

  const libOpen = document.body.classList.contains("mobile-lib-open");
  const activeMob = libOpen
    ? "library"
    : route === "search" || route === "mood"
    ? "search"
    : route === "liked"
    ? "favorites"
    : "home";
  document.querySelectorAll("[data-mob-nav]").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.mobNav === activeMob);
  });
}

function updateVolumeUi() {
  const pct = state.muted ? 0 : Math.round(state.volume * 100);
  document.getElementById("volume-slider").value = pct;
  document.getElementById("volume-fill").style.width = `${pct}%`;
  document.getElementById("icon-vol-high").classList.toggle("hidden", pct === 0);
  document.getElementById("icon-vol-muted").classList.toggle("hidden", pct > 0);
}

// -------------------- Visualizer Animation Loop --------------------

function drawVisualizerLoop() {
  const freq = audioEngine.getFrequencyData();
  const canvases = [document.getElementById("np-visualizer"), document.getElementById("fs-visualizer")];
  for (const canvas of canvases) {
    if (!canvas || canvas.offsetParent === null) continue;
    const ctx = canvas.getContext("2d");
    const w = canvas.width;
    const h = canvas.height;
    ctx.clearRect(0, 0, w, h);
    if (!freq) continue;
    const barCount = 36;
    const barW = w / barCount;
    for (let i = 0; i < barCount; i++) {
      const val = freq[i] || 0;
      const bh = Math.max(3, (val / 255) * h);
      ctx.fillStyle = state.isPlaying ? "#1ed760" : "rgba(255,255,255,0.25)";
      ctx.fillRect(i * barW + 1, h - bh, Math.max(2, barW - 3), bh);
    }
  }
  requestAnimationFrame(drawVisualizerLoop);
}

// -------------------- Modals & Context Menus --------------------

function openModal(html) {
  const backdrop = document.getElementById("modal-backdrop");
  const card = document.getElementById("modal-card");
  card.innerHTML = html;
  backdrop.classList.remove("hidden");
  card.querySelectorAll("[data-close-modal]").forEach((btn) => {
    btn.onclick = () => backdrop.classList.add("hidden");
  });
  return card;
}

function openCreateOrEditPlaylistModal(existing = null) {
  const isEdit = !!existing;
  const card = openModal(`
    <div class="modal-header">
      <h2>${isEdit ? "Edit Playlist Details" : "Create Playlist"}</h2>
      <button class="icon-btn-subtle" data-close-modal="1">✕</button>
    </div>
    <form id="playlist-form">
      <div class="form-field">
        <label>Title</label>
        <input type="text" id="pl-title" value="${esc(existing?.title || "")}" placeholder="My Awesome Mix" required />
      </div>
      <div class="form-field">
        <label>Description</label>
        <textarea id="pl-desc" rows="3" placeholder="Add an optional description">${esc(existing?.description || "")}</textarea>
      </div>
      <div class="form-field">
        <label>Folder Name (optional)</label>
        <input type="text" id="pl-folder" value="${esc(existing?.folder_name || "")}" placeholder="e.g., Workout, Coding, Chill" />
      </div>
      <div class="form-field">
        <label>Custom Cover Image URL (optional)</label>
        <input type="url" id="pl-cover" value="${esc(existing?.custom_cover_url || "")}" placeholder="https://..." />
      </div>
      <div style="display:flex;justify-content:flex-end;gap:10px;">
        <button type="button" class="btn-outline-pill" data-close-modal="1">Cancel</button>
        <button type="submit" class="btn-green-pill">${isEdit ? "Save" : "Create"}</button>
      </div>
    </form>
  `);

  card.querySelector("#playlist-form").onsubmit = async (e) => {
    e.preventDefault();
    const payload = {
      title: card.querySelector("#pl-title").value,
      description: card.querySelector("#pl-desc").value,
      folder_name: card.querySelector("#pl-folder").value,
      cover_url: card.querySelector("#pl-cover").value,
    };
    try {
      if (isEdit) {
        await api.updatePlaylist(existing.id, payload);
        showToast("Playlist updated", "success");
      } else {
        const created = await api.createPlaylist(payload);
        showToast("Playlist created", "success");
        navigate("playlist", { id: created.id });
      }
      document.getElementById("modal-backdrop").classList.add("hidden");
      await refreshLibrary();
      renderRoute(document.getElementById("view-root"));
    } catch (err) {
      showToast(err.message, "error");
    }
  };
}

function openAddToPlaylistModal(track) {
  const card = openModal(`
    <div class="modal-header">
      <h2>Add to Playlist</h2>
      <button class="icon-btn-subtle" data-close-modal="1">✕</button>
    </div>
    <div style="margin-bottom:14px;color:var(--text-subdued);font-size:13px;">
      Track: <strong>${esc(track.title)}</strong>
    </div>
    <div style="display:flex;flex-direction:column;gap:6px;margin-bottom:16px;">
      ${
        state.playlists.length
          ? state.playlists
              .map(
                (p) => `
          <button class="dropdown-item" data-pick-pl="${esc(p.id)}" style="background:#303030;display:flex;justify-content:space-between;">
            <span>${esc(p.title)}</span>
            <span style="color:var(--text-subdued);">${p.track_count} songs</span>
          </button>
        `
              )
              .join("")
          : `<p style="color:var(--text-subdued);">No custom playlists yet.</p>`
      }
    </div>
    <button id="btn-new-pl-for-track" class="btn-green-pill">+ New Playlist with this Song</button>
  `);

  card.querySelectorAll("[data-pick-pl]").forEach((btn) => {
    btn.onclick = async () => {
      try {
        await api.addTrackToPlaylist(btn.dataset.pickPl, track);
        api.learnSignal(track, "playlist_add", "").catch(() => {});
        showToast("Added to playlist", "success");
        document.getElementById("modal-backdrop").classList.add("hidden");
        await refreshLibrary();
      } catch (err) {
        showToast(err.message, "error");
      }
    };
  });

  card.querySelector("#btn-new-pl-for-track").onclick = async () => {
    const created = await api.createPlaylist({ title: `${track.title} Mix` });
    await api.addTrackToPlaylist(created.id, track);
    showToast(`Created "${created.title}"`, "success");
    document.getElementById("modal-backdrop").classList.add("hidden");
    await refreshLibrary();
    navigate("playlist", { id: created.id });
  };
}

function openProfileModal() {
  const s = state.profile.settings || {};
  const card = openModal(`
    <div class="modal-header">
      <h2>Profile & Preferences</h2>
      <button class="icon-btn-subtle" data-close-modal="1">✕</button>
    </div>
    <form id="profile-form">
      <div class="form-field">
        <label>Display Name</label>
        <input type="text" id="prof-name" value="${esc(state.profile.display_name)}" required />
      </div>
      <div class="form-field">
        <label>Avatar Accent Color</label>
        <input type="color" id="prof-color" value="${esc(state.profile.avatar_color || "#1DB954")}" style="height:40px;width:80px;background:none;border:none;" />
      </div>
      <div class="form-field">
        <label>Music Language Priority</label>
        <select id="prof-lang-priority">
          <option value="telugu_hindi" ${(s.language_priority || "telugu_hindi") === "telugu_hindi" ? "selected" : ""}>Telugu First, Hindi Next (Recommended)</option>
          <option value="hindi_telugu" ${s.language_priority === "hindi_telugu" ? "selected" : ""}>Hindi First, Telugu Next</option>
          <option value="telugu_only" ${s.language_priority === "telugu_only" ? "selected" : ""}>Telugu Top Priority Only</option>
          <option value="region" ${s.language_priority === "region" ? "selected" : ""}>Region Default</option>
        </select>
      </div>
      <div class="form-field">
        <label>Charts & Home Region</label>
        <select id="prof-country">
          ${["IN", "US", "GB", "CA", "AU", "JP", "KR", "DE", "FR", "BR", "ZZ"]
            .map((c) => `<option value="${c}" ${(s.country || "IN") === c ? "selected" : ""}>${c === "ZZ" ? "Global" : c}</option>`)
            .join("")}
        </select>
      </div>
      <div style="display:flex;justify-content:flex-end;gap:10px;">
        <button type="button" class="btn-outline-pill" data-close-modal="1">Cancel</button>
        <button type="submit" class="btn-green-pill">Save</button>
      </div>
    </form>
  `);

  card.querySelector("#profile-form").onsubmit = async (e) => {
    e.preventDefault();
    const updated = await api.updateProfile({
      display_name: card.querySelector("#prof-name").value,
      avatar_color: card.querySelector("#prof-color").value,
      settings: {
        ...state.profile.settings,
        country: card.querySelector("#prof-country").value,
        language_priority: card.querySelector("#prof-lang-priority").value,
      },
    });
    state.profile = updated;
    updateProfileUi();
    document.getElementById("modal-backdrop").classList.add("hidden");
    showToast("Profile updated", "success");
    renderRoute(document.getElementById("view-root"));
  };
}

function openShortcutsModal() {
  openModal(`
    <div class="modal-header">
      <h2>Keyboard Shortcuts</h2>
      <button class="icon-btn-subtle" data-close-modal="1">✕</button>
    </div>
    <div style="display:grid;grid-template-columns:1fr auto;gap:10px 24px;font-size:13.5px;">
      <span>Play / Pause</span><strong>Space</strong>
      <span>Focus Search</span><strong>/ or Ctrl+K</strong>
      <span>Next Track</span><strong>Shift + →</strong>
      <span>Previous Track</span><strong>Shift + ←</strong>
      <span>Seek Forward / Back 5s</span><strong>→ / ←</strong>
      <span>Toggle Shuffle</span><strong>S</strong>
      <span>Cycle Repeat (Off / All / One)</span><strong>R</strong>
      <span>Like Current Song</span><strong>L</strong>
      <span>Mute / Unmute</span><strong>M</strong>
      <span>Fullscreen Now Playing</span><strong>F</strong>
      <span>Show Shortcuts</span><strong>?</strong>
    </div>
  `);
}

function showTrackContextMenu(x, y, track, extra = {}) {
  const menu = document.getElementById("context-menu");
  const liked = state.likedIds.has(track.video_id);
  const downloaded = state.downloadedIds.has(track.video_id);

  menu.innerHTML = `
    <button class="ctx-item" data-ctx-action="queue">Add to queue</button>
    <button class="ctx-item" data-ctx-action="radio">Go to song radio</button>
    <button class="ctx-item" data-ctx-action="like">${liked ? "Remove from Liked Songs" : "Save to Liked Songs"}</button>
    <button class="ctx-item" data-ctx-action="add-pl">Add to playlist...</button>
    ${extra.entryId && extra.playlistId ? `<button class="ctx-item" data-ctx-action="remove-from-pl" style="color:#ff6b78;">Remove from this playlist</button>` : ""}
    <div class="ctx-divider"></div>
    ${track.artist_id ? `<button class="ctx-item" data-ctx-action="artist">Go to artist</button>` : ""}
    ${track.album_id ? `<button class="ctx-item" data-ctx-action="album">Go to album</button>` : ""}
    <button class="ctx-item" data-ctx-action="download">${downloaded ? "Remove offline download" : "Download for offline"}</button>
    <button class="ctx-item" data-ctx-action="copy-yt">Copy YouTube link</button>
  `;

  menu.style.left = `${Math.min(x, window.innerWidth - 230)}px`;
  menu.style.top = `${Math.min(y, window.innerHeight - 310)}px`;
  menu.classList.remove("hidden");

  menu.querySelectorAll("[data-ctx-action]").forEach((btn) => {
    btn.onclick = async () => {
      menu.classList.add("hidden");
      const act = btn.dataset.ctxAction;
      if (act === "queue") addToQueue(track);
      else if (act === "radio") startSongRadio(track.video_id, `${track.title} Radio`);
      else if (act === "like") await toggleLike(track);
      else if (act === "add-pl") openAddToPlaylistModal(track);
      else if (act === "remove-from-pl") {
        await api.removeTrackFromPlaylist(extra.playlistId, extra.entryId);
        showToast("Removed from playlist");
        await refreshLibrary();
        renderRoute(document.getElementById("view-root"));
      } else if (act === "artist") navigate("artist", { id: track.artist_id });
      else if (act === "album") navigate("album", { id: track.album_id });
      else if (act === "download") await toggleDownload(track);
      else if (act === "copy-yt") {
        navigator.clipboard?.writeText(`https://www.youtube.com/watch?v=${track.video_id}`);
        showToast("YouTube link copied to clipboard", "success");
      }
    };
  });
}

// -------------------- Actions --------------------

async function toggleLike(track) {
  try {
    const res = await api.toggleLike(track);
    api.learnSignal(track, res.liked ? "like" : "unlike", "").catch(() => {});
    showToast(res.liked ? "Added to Liked Songs" : "Removed from Liked Songs", res.liked ? "success" : "info");
    await refreshLibrary();
    updatePlayerBar();
    document.querySelectorAll(`.row-like-btn`).forEach((btn) => {
      const t = JSON.parse(btn.dataset.likeTrack || "{}");
      if (t.video_id === track.video_id) {
        btn.classList.toggle("liked", res.liked);
      }
    });
    if (currentRoute().route === "liked") {
      renderRoute(document.getElementById("view-root"));
    }
    renderRightPanel();
  } catch (err) {
    showToast(err.message, "error");
  }
}

async function toggleDownload(track) {
  const isDl = state.downloadedIds.has(track.video_id);
  try {
    if (isDl) {
      await api.deleteDownload(track.video_id);
      showToast("Removed offline download");
    } else {
      showToast(`Extracting audio for "${track.title}"...`);
      await api.downloadTrack(track);
      showToast(`Downloaded "${track.title}" for offline playback`, "success");
    }
    await refreshLibrary();
    updatePlayerBar();
    renderRightPanel();
    if (currentRoute().route === "downloads") renderRoute(document.getElementById("view-root"));
  } catch (err) {
    showToast(`Download failed: ${err.message}`, "error");
  }
}

async function startSongRadio(videoId, label = "Song Radio") {
  showToast(`Starting ${label}...`);
  try {
    const res = await api.getRadio(videoId, 25);
    if (res.tracks?.length) {
      await playTracks(res.tracks, 0, { type: "radio", id: videoId, label });
    }
  } catch (err) {
    showToast(err.message, "error");
  }
}

// -------------------- Event Delegation & Init --------------------

function bindGlobalEvents() {
  audioEngine.setOnTrackEnd((isCrossfade) => playNext(isCrossfade, true));

  subscribe((event) => {
    if (event === "route") {
      updateNavButtons();
      renderLibrarySidebar();
      renderRoute(document.getElementById("view-root"));
    } else if (event === "library") {
      renderLibrarySidebar();
    } else if (event === "track") {
      updatePlayerBar();
      savePlaybackSnapshot(true);
    } else if (event === "playback") {
      updatePlayerBar();
      updateTrackRowsPlayingState();
      savePlaybackSnapshot(true);
    } else if (event === "time") {
      updateProgressUi();
      savePlaybackSnapshot(false);
    } else if (event === "volume") {
      updateVolumeUi();
    } else if (event === "lyrics") {
      updateFullscreenLyrics();
      renderRightPanel();
      if (currentRoute().route === "lyrics") renderLyricsView(document.getElementById("view-root"));
    } else if (event === "sleep") {
      if (state.rightTab === "devices") renderRightPanel();
    }
  });

  // Topbar controls
  document.getElementById("btn-logo-home").onclick = () => navigate("home");
  document.getElementById("btn-home").onclick = () => navigate("home");
  document.getElementById("btn-nav-back").onclick = navBack;
  document.getElementById("btn-nav-forward").onclick = navForward;
  document.getElementById("btn-browse").onclick = () => {
    state.searchQuery = "";
    document.getElementById("global-search-input").value = "";
    navigate("search", { q: "" });
  };
  document.getElementById("btn-charts").onclick = () => navigate("charts");
  document.getElementById("btn-stats").onclick = () => navigate("stats");
  document.getElementById("btn-eq-top").onclick = openEqualizerModal;
  document.getElementById("btn-shortcuts").onclick = openShortcutsModal;

  // Profile dropdown
  const profBtn = document.getElementById("btn-profile");
  const profDrop = document.getElementById("profile-dropdown");
  profBtn.onclick = (e) => {
    e.stopPropagation();
    profDrop.classList.toggle("hidden");
  };
  profDrop.querySelectorAll("[data-action]").forEach((btn) => {
    btn.onclick = () => {
      profDrop.classList.add("hidden");
      const act = btn.dataset.action;
      if (act === "open-profile-modal") openProfileModal();
      else if (act === "open-eq") openEqualizerModal();
      else if (act === "open-stats") navigate("stats");
      else if (act === "open-downloads") navigate("downloads");
      else if (act === "open-shortcuts") openShortcutsModal();
    };
  });

  // Search Input + Suggestions
  const searchInput = document.getElementById("global-search-input");
  const clearSearchBtn = document.getElementById("btn-clear-search");
  const suggestBox = document.getElementById("search-suggestions");

  searchInput.addEventListener("input", () => {
    const val = searchInput.value;
    clearSearchBtn.classList.toggle("hidden", !val);
    clearTimeout(suggestDebounce);
    clearTimeout(searchDebounce);
    if (!val.trim()) {
      suggestBox.classList.add("hidden");
      return;
    }
    suggestDebounce = setTimeout(async () => {
      try {
        const res = await api.getSearchSuggestions(val);
        if (!res.suggestions?.length || document.activeElement !== searchInput) {
          suggestBox.classList.add("hidden");
          return;
        }
        suggestBox.innerHTML = res.suggestions
          .slice(0, 8)
          .map((s) => `<button class="suggestion-item" data-suggest="${esc(s)}">🔍 <span>${esc(s)}</span></button>`)
          .join("");
        suggestBox.classList.remove("hidden");
      } catch (_) {}
    }, 180);

    searchDebounce = setTimeout(() => {
      navigate("search", { q: val, filter: state.searchFilter });
    }, 450);
  });

  searchInput.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      suggestBox.classList.add("hidden");
      navigate("search", { q: searchInput.value, filter: state.searchFilter });
    }
  });

  clearSearchBtn.onclick = () => {
    searchInput.value = "";
    clearSearchBtn.classList.add("hidden");
    suggestBox.classList.add("hidden");
    navigate("search", { q: "" });
  };

  // Left Library Controls
  document.getElementById("btn-create-playlist").onclick = () => openCreateOrEditPlaylistModal(null);
  document.getElementById("btn-toggle-compact").onclick = async () => {
    const compact = !state.profile.settings?.compact_library;
    state.profile.settings = { ...state.profile.settings, compact_library: compact };
    updateProfileUi();
    await api.updateProfile({ settings: state.profile.settings }).catch(() => {});
  };
  document.querySelectorAll("[data-lib-filter]").forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll("[data-lib-filter]").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      state.libFilter = btn.dataset.libFilter;
      renderLibrarySidebar();
    };
  });
  document.getElementById("lib-search-input").oninput = (e) => {
    state.libSearch = e.target.value;
    renderLibrarySidebar();
  };
  document.getElementById("lib-sort-select").onchange = (e) => {
    state.libSort = e.target.value;
    renderLibrarySidebar();
  };

  // Resizable Left Sidebar
  const resizer = document.getElementById("left-resizer");
  let resizing = false;
  resizer.addEventListener("mousedown", () => {
    resizing = true;
    document.body.style.cursor = "col-resize";
  });
  window.addEventListener("mousemove", (e) => {
    if (!resizing) return;
    const w = Math.max(220, Math.min(460, e.clientX - 8));
    document.documentElement.style.setProperty("--sidebar-w", `${w}px`);
  });
  window.addEventListener("mouseup", () => {
    if (resizing) {
      resizing = false;
      document.body.style.cursor = "";
    }
  });

  // Right Sidebar Tabs & Toggle
  const openRightTab = (tab) => {
    state.rightOpen = true;
    state.rightTab = tab;
    document.getElementById("workspace").classList.remove("no-right");
    document.querySelectorAll("[data-right-tab]").forEach((b) => b.classList.toggle("active", b.dataset.rightTab === tab));
    renderRightPanel();
  };
  document.querySelectorAll("[data-right-tab]").forEach((btn) => {
    btn.onclick = () => openRightTab(btn.dataset.rightTab);
  });
  document.getElementById("btn-close-right").onclick = () => {
    state.rightOpen = false;
    document.getElementById("workspace").classList.add("no-right");
  };
  document.getElementById("btn-toggle-np-panel").onclick = () => {
    if (state.rightOpen && state.rightTab === "now-playing") {
      document.getElementById("btn-close-right").click();
    } else {
      openRightTab("now-playing");
    }
  };
  document.getElementById("btn-queue").onclick = () => {
    if (state.rightOpen && state.rightTab === "queue") {
      document.getElementById("btn-close-right").click();
    } else {
      openRightTab("queue");
    }
  };
  document.getElementById("btn-devices").onclick = () => openRightTab("devices");

  // Bottom Player Controls
  document.getElementById("btn-play-pause").onclick = () => audioEngine.togglePlayPause();
  document.getElementById("btn-next").onclick = () => playNext(false);
  document.getElementById("btn-prev").onclick = () => playPrev();
  document.getElementById("btn-shuffle").onclick = toggleShuffle;
  document.getElementById("btn-repeat").onclick = cycleRepeat;
  document.getElementById("btn-mute").onclick = () => audioEngine.toggleMute();
  document.getElementById("volume-slider").oninput = (e) => audioEngine.setVolume(Number(e.target.value) / 100);
  document.getElementById("time-total").onclick = () => {
    state.showRemainingTime = !state.showRemainingTime;
    updateProgressUi();
  };
  document.getElementById("btn-player-like").onclick = () => {
    if (state.currentTrack) toggleLike(state.currentTrack);
  };
  document.getElementById("btn-player-add-pl").onclick = () => {
    if (state.currentTrack) openAddToPlaylistModal(state.currentTrack);
  };
  document.getElementById("btn-lyrics").onclick = () => {
    if (currentRoute().route === "lyrics") navBack();
    else navigate("lyrics");
  };
  document.getElementById("btn-video-mode").onclick = () => {
    state.videoMode = !state.videoMode;
    if (state.videoMode) openRightTab("now-playing");
    else renderRightPanel();
    updatePlayerBar();
  };

  // Seek sliders
  const bindSeek = (sliderId) => {
    const el = document.getElementById(sliderId);
    el.addEventListener("change", () => {
      const target = (Number(el.value) / 1000) * (state.duration || 0);
      audioEngine.seek(target);
    });
  };
  bindSeek("seek-slider");
  bindSeek("fs-seek-slider");

  // Fullscreen & Mini Player
  const toggleFullscreen = (open) => {
    state.fullscreenOpen = open;
    document.getElementById("fullscreen-overlay").classList.toggle("hidden", !open);
    if (open) updateFullscreenLyrics();
  };
  document.getElementById("btn-fullscreen").onclick = () => toggleFullscreen(true);
  document.getElementById("player-art-wrap").onclick = () => toggleFullscreen(true);
  document.getElementById("btn-exit-fullscreen").onclick = () => toggleFullscreen(false);
  document.getElementById("fs-btn-play").onclick = () => audioEngine.togglePlayPause();
  document.getElementById("fs-btn-next").onclick = () => playNext(false);
  document.getElementById("fs-btn-prev").onclick = () => playPrev();
  document.getElementById("fs-btn-shuffle").onclick = toggleShuffle;
  document.getElementById("fs-btn-repeat").onclick = cycleRepeat;
  document.getElementById("fs-btn-like").onclick = () => {
    if (state.currentTrack) toggleLike(state.currentTrack);
  };
  document.getElementById("fs-btn-add-pl").onclick = () => {
    if (state.currentTrack) openAddToPlaylistModal(state.currentTrack);
  };
  document.getElementById("fs-btn-eq").onclick = openEqualizerModal;
  document.getElementById("fs-btn-toggle-lyrics").onclick = () => {
    const ov = document.getElementById("fullscreen-overlay");
    const active = ov.classList.toggle("show-mob-lyrics");
    document.getElementById("fs-btn-toggle-lyrics").classList.toggle("active", active);
  };
  document.getElementById("fs-btn-radio").onclick = () => {
    if (state.currentTrack) startSongRadio(state.currentTrack.video_id, `${state.currentTrack.title} Radio`);
  };
  document.getElementById("fs-btn-download").onclick = () => {
    if (state.currentTrack) toggleDownload(state.currentTrack);
  };

  document.getElementById("btn-mini-player").onclick = () => {
    state.miniPlayerOpen = !state.miniPlayerOpen;
    document.getElementById("mini-player").classList.toggle("hidden", !state.miniPlayerOpen);
  };
  document.getElementById("btn-close-mini").onclick = () => {
    state.miniPlayerOpen = false;
    document.getElementById("mini-player").classList.add("hidden");
  };
  document.getElementById("mini-play").onclick = () => audioEngine.togglePlayPause();
  document.getElementById("mini-next").onclick = () => playNext(false);
  document.getElementById("mini-prev").onclick = () => playPrev();

  // Close menus & modals on backdrop click
  document.addEventListener("click", (e) => {
    if (!e.target.closest(".profile-menu-wrap")) profDrop.classList.add("hidden");
    if (!e.target.closest("#context-menu")) document.getElementById("context-menu").classList.add("hidden");
    if (!e.target.closest("#global-search-wrap")) suggestBox.classList.add("hidden");
  });
  document.getElementById("modal-backdrop").addEventListener("click", (e) => {
    if (e.target.id === "modal-backdrop") e.target.classList.add("hidden");
  });

  // Delegated Click Handling across whole app
  document.addEventListener("click", async (e) => {
    const target = e.target;

    // Suggestion click
    const sug = target.closest("[data-suggest]");
    if (sug) {
      const q = sug.dataset.suggest;
      searchInput.value = q;
      suggestBox.classList.add("hidden");
      navigate("search", { q, filter: state.searchFilter });
      return;
    }

    // Like track button
    const likeBtn = target.closest("[data-like-track]");
    if (likeBtn) {
      e.stopPropagation();
      await toggleLike(JSON.parse(likeBtn.dataset.likeTrack));
      return;
    }

    // Track row "..." menu button
    const moreBtn = target.closest("[data-open-track-menu]");
    if (moreBtn) {
      e.stopPropagation();
      const row = moreBtn.closest(".track-row");
      const rect = moreBtn.getBoundingClientRect();
      showTrackContextMenu(rect.left - 160, rect.bottom + 4, JSON.parse(moreBtn.dataset.openTrackMenu), {
        entryId: row?.dataset.entryId ? Number(row.dataset.entryId) : null,
        playlistId: row?.dataset.playlistId || "",
      });
      return;
    }

    // Artist / Album / Playlist / Route links
    const artistEl = target.closest("[data-open-artist]");
    if (artistEl && !target.closest("[data-play-artist]")) {
      e.stopPropagation();
      navigate("artist", { id: artistEl.dataset.openArtist });
      return;
    }
    const albumEl = target.closest("[data-open-album]");
    if (albumEl && !target.closest("[data-play-album]")) {
      e.stopPropagation();
      navigate("album", { id: albumEl.dataset.openAlbum });
      return;
    }
    const ytplEl = target.closest("[data-open-ytpl]");
    if (ytplEl && !target.closest("[data-play-ytpl]")) {
      e.stopPropagation();
      navigate("yt-playlist", { id: ytplEl.dataset.openYtpl });
      return;
    }
    const plEl = target.closest("[data-open-playlist]");
    if (plEl) {
      navigate("playlist", { id: plEl.dataset.openPlaylist });
      return;
    }
    const moodEl = target.closest("[data-open-mood]");
    if (moodEl) {
      navigate("mood", { params: moodEl.dataset.openMood, title: moodEl.dataset.moodTitle });
      return;
    }
    const routeEl = target.closest("[data-go-route]");
    if (routeEl && !target.closest("[data-play-liked]")) {
      navigate(routeEl.dataset.goRoute);
      return;
    }

    // Play FABs on cards
    const playArtistBtn = target.closest("[data-play-artist]");
    if (playArtistBtn) {
      e.stopPropagation();
      const art = await api.getArtist(playArtistBtn.dataset.playArtist);
      await playTracks(art.top_songs, 0, { type: "artist", id: art.artist_id, label: art.name });
      return;
    }
    const playAlbumBtn = target.closest("[data-play-album]");
    if (playAlbumBtn) {
      e.stopPropagation();
      const alb = await api.getAlbum(playAlbumBtn.dataset.playAlbum);
      await playTracks(alb.tracks, 0, { type: "album", id: alb.album_id, label: alb.title });
      return;
    }
    const playYtplBtn = target.closest("[data-play-ytpl]");
    if (playYtplBtn) {
      e.stopPropagation();
      const pl = await api.getYtPlaylist(playYtplBtn.dataset.playYtpl);
      await playTracks(pl.tracks, 0, { type: "yt-playlist", id: pl.browse_id, label: pl.title });
      return;
    }
    if (target.closest("[data-play-liked]")) {
      e.stopPropagation();
      await playTracks(state.likedTracks, 0, { type: "liked", id: "liked", label: "Liked Songs" });
      return;
    }

    // Single track card click
    const singleEl = target.closest("[data-play-single]");
    if (singleEl) {
      const tr = JSON.parse(singleEl.dataset.playSingle);
      await playTracks([tr], 0, { type: "single", id: tr.video_id, label: tr.title });
      return;
    }

    // Play list button
    const playListBtn = target.closest("[data-play-list]");
    if (playListBtn) {
      const tracks = JSON.parse(playListBtn.dataset.playList || "[]");
      await playTracks(tracks, 0, { type: "list", id: "", label: playListBtn.dataset.contextLabel || "Playlist" });
      return;
    }

    // Track table row click
    const trackRow = target.closest(".track-row");
    if (trackRow) {
      const table = trackRow.closest(".track-table");
      const allTracks = JSON.parse(table.dataset.tracksList || "[]");
      const idx = Number(trackRow.dataset.trackIndex || 0);
      await playTracks(allTracks, idx, {
        type: trackRow.dataset.contextType || "list",
        id: trackRow.dataset.contextId || "",
        label: trackRow.dataset.contextLabel || "Playlist",
      });
      return;
    }

    // Home / Search tabs
    const hf = target.closest("[data-home-filter]");
    if (hf) {
      state.homeFilter = hf.dataset.homeFilter;
      renderRoute(document.getElementById("view-root"));
      return;
    }
    const st = target.closest("[data-search-tab]");
    if (st) {
      navigate("search", { q: state.searchQuery, filter: st.dataset.searchTab }, true);
      return;
    }

    // Playlist actions
    const editPl = target.closest("[data-edit-playlist]");
    if (editPl) {
      const pl = await api.getPlaylist(editPl.dataset.editPlaylist);
      openCreateOrEditPlaylistModal(pl);
      return;
    }
    const pinPl = target.closest("[data-pin-playlist]");
    if (pinPl) {
      const isPinned = pinPl.dataset.pinned === "true";
      await api.updatePlaylist(pinPl.dataset.pinPlaylist, { is_pinned: !isPinned });
      await refreshLibrary();
      renderRoute(document.getElementById("view-root"));
      return;
    }
    const delPl = target.closest("[data-delete-playlist]");
    if (delPl) {
      if (confirm("Delete this playlist?")) {
        await api.deletePlaylist(delPl.dataset.deletePlaylist);
        showToast("Playlist deleted");
        await refreshLibrary();
        navigate("home");
      }
      return;
    }
    const expPl = target.closest("[data-export-playlist]");
    if (expPl) {
      window.open(`/api/playlists/${encodeURIComponent(expPl.dataset.exportPlaylist)}/export`, "_blank");
      return;
    }
    const quickAdd = target.closest("[data-quick-add-pl]");
    if (quickAdd) {
      const pid = quickAdd.dataset.quickAddPl;
      const tr = JSON.parse(quickAdd.dataset.trackJson);
      await api.addTrackToPlaylist(pid, tr);
      showToast(`Added "${tr.title}"`, "success");
      await refreshLibrary();
      renderRoute(document.getElementById("view-root"));
      return;
    }

    // Save Album / Follow Artist / Save YT Playlist
    const saveAlb = target.closest("[data-toggle-save-album]");
    if (saveAlb) {
      const res = await api.toggleSaveAlbum(JSON.parse(saveAlb.dataset.toggleSaveAlbum));
      showToast(res.saved ? "Saved album to Your Library" : "Removed album from Your Library");
      await refreshLibrary();
      renderRoute(document.getElementById("view-root"));
      return;
    }
    const folArt = target.closest("[data-toggle-follow-artist]");
    if (folArt) {
      const res = await api.toggleFollowArtist(JSON.parse(folArt.dataset.toggleFollowArtist));
      showToast(res.followed ? "Following artist" : "Unfollowed artist");
      await refreshLibrary();
      renderRoute(document.getElementById("view-root"));
      return;
    }
    const saveYtpl = target.closest("[data-toggle-save-ytpl]");
    if (saveYtpl) {
      const res = await api.toggleSavePlaylist(JSON.parse(saveYtpl.dataset.toggleSaveYtpl));
      showToast(res.saved ? "Saved playlist to Your Library" : "Removed playlist");
      await refreshLibrary();
      renderRoute(document.getElementById("view-root"));
      return;
    }

    // Start Radio / Download
    const radioBtn = target.closest("[data-start-radio]");
    if (radioBtn) {
      await startSongRadio(radioBtn.dataset.startRadio, radioBtn.dataset.radioTitle || "Radio");
      return;
    }
    const dlBtn = target.closest("[data-download-track]");
    if (dlBtn) {
      await toggleDownload(JSON.parse(dlBtn.dataset.downloadTrack));
      return;
    }
    const dlAllBtn = target.closest("[data-download-all]");
    if (dlAllBtn) {
      const tracks = JSON.parse(dlAllBtn.dataset.downloadAll || "[]");
      showToast(`Downloading ${tracks.length} tracks in background...`);
      for (const tr of tracks) {
        if (!state.downloadedIds.has(tr.video_id)) {
          await api.downloadTrack(tr).catch(() => {});
        }
      }
      await refreshLibrary();
      showToast("Offline downloads complete!", "success");
      return;
    }

    // Lyrics seek
    const lyrLine = target.closest("[data-seek-time]");
    if (lyrLine) {
      audioEngine.seek(Number(lyrLine.dataset.seekTime));
      return;
    }

    // Queue actions
    if (target.id === "btn-clear-user-queue") {
      state.userQueue = [];
      audioEngine.syncAndroidQueue();
      renderRightPanel();
      return;
    }
    const remUq = target.closest("[data-remove-user-q]");
    if (remUq) {
      e.stopPropagation();
      state.userQueue.splice(Number(remUq.dataset.removeUserQ), 1);
      audioEngine.syncAndroidQueue();
      renderRightPanel();
      return;
    }
    const playUq = target.closest("[data-play-user-q]");
    if (playUq) {
      const idx = Number(playUq.dataset.playUserQ);
      const [chosen] = state.userQueue.splice(idx, 1);
      await startTrack(chosen, false);
      return;
    }
    const jumpCtx = target.closest("[data-jump-ctx]");
    if (jumpCtx) {
      state.contextIndex = Number(jumpCtx.dataset.jumpCtx);
      await startTrack(state.contextQueue[state.contextIndex], false);
      return;
    }

    // Connect / Speed / Sleep timer
    const devBtn = target.closest("[data-select-device]");
    if (devBtn) {
      state.activeDevice = devBtn.dataset.selectDevice;
      showToast(`Playing on ${state.activeDevice}`, "success");
      renderRightPanel();
      return;
    }
    const spdBtn = target.closest("[data-set-speed]");
    if (spdBtn) {
      const spd = Number(spdBtn.dataset.setSpeed);
      state.profile.settings = { ...state.profile.settings, playback_speed: spd };
      audioEngine.applySettings();
      await api.updateProfile({ settings: state.profile.settings }).catch(() => {});
      renderRightPanel();
      return;
    }
    const slpBtn = target.closest("[data-sleep-timer]");
    if (slpBtn) {
      audioEngine.setSleepTimer(slpBtn.dataset.sleepTimer);
      showToast(slpBtn.dataset.sleepTimer === "off" ? "Sleep timer cancelled" : "Sleep timer updated");
      renderRightPanel();
      return;
    }
  });

  // Inline Filter in Playlist / Liked Songs + Country Selector
  document.addEventListener("input", (e) => {
    if (e.target.id === "inline-track-filter") {
      const q = e.target.value.trim().toLowerCase();
      document.querySelectorAll("#filtered-table-wrap .track-row").forEach((row) => {
        const text = row.textContent.toLowerCase();
        row.style.display = !q || text.includes(q) ? "" : "none";
      });
    }
  });

  document.addEventListener("change", (e) => {
    if (e.target.id === "charts-country-select") {
      navigate("charts", { country: e.target.value }, true);
    }
  });

  // Right-Click Context Menu on Track Rows
  document.addEventListener("contextmenu", (e) => {
    const row = e.target.closest(".track-row");
    if (row && row.dataset.trackJson) {
      e.preventDefault();
      showTrackContextMenu(e.clientX, e.clientY, JSON.parse(row.dataset.trackJson), {
        entryId: row.dataset.entryId ? Number(row.dataset.entryId) : null,
        playlistId: row.dataset.playlistId || "",
      });
    }
  });

  // Drag & Drop Reorder for User Playlists
  document.addEventListener("dragstart", (e) => {
    const row = e.target.closest(".track-row[draggable='true']");
    if (!row) return;
    dragEntryId = Number(row.dataset.entryId);
    dragPlaylistId = row.dataset.playlistId;
    row.classList.add("dragging");
  });
  document.addEventListener("dragover", (e) => {
    const row = e.target.closest(".track-row[draggable='true']");
    if (!row || row.dataset.playlistId !== dragPlaylistId) return;
    e.preventDefault();
    row.classList.add("drag-over");
  });
  document.addEventListener("dragleave", (e) => {
    const row = e.target.closest(".track-row[draggable='true']");
    if (row) row.classList.remove("drag-over");
  });
  document.addEventListener("drop", async (e) => {
    const row = e.target.closest(".track-row[draggable='true']");
    if (!row || row.dataset.playlistId !== dragPlaylistId) return;
    e.preventDefault();
    row.classList.remove("drag-over");
    const targetId = Number(row.dataset.entryId);
    if (!dragEntryId || dragEntryId === targetId) return;
    const rows = Array.from(row.closest("tbody").querySelectorAll(".track-row[draggable='true']"));
    const ids = rows.map((r) => Number(r.dataset.entryId));
    const fromIdx = ids.indexOf(dragEntryId);
    const toIdx = ids.indexOf(targetId);
    if (fromIdx < 0 || toIdx < 0) return;
    ids.splice(fromIdx, 1);
    ids.splice(toIdx, 0, dragEntryId);
    await api.reorderPlaylist(dragPlaylistId, ids);
    renderRoute(document.getElementById("view-root"));
  });
  document.addEventListener("dragend", () => {
    document.querySelectorAll(".track-row.dragging, .track-row.drag-over").forEach((r) => {
      r.classList.remove("dragging", "drag-over");
    });
    dragEntryId = null;
    dragPlaylistId = null;
  });

  // Global Keyboard Shortcuts
  document.addEventListener("keydown", (e) => {
    const tag = document.activeElement?.tagName;
    const inInput = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT";

    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k") {
      e.preventDefault();
      searchInput.focus();
      searchInput.select();
      return;
    }
    if (e.key === "Escape") {
      document.getElementById("modal-backdrop").classList.add("hidden");
      document.getElementById("context-menu").classList.add("hidden");
      if (state.fullscreenOpen) toggleFullscreen(false);
      return;
    }
    if (inInput) return;

    if (e.code === "Space") {
      e.preventDefault();
      audioEngine.togglePlayPause();
    } else if (e.key === "/") {
      e.preventDefault();
      searchInput.focus();
    } else if (e.key === "?") {
      openShortcutsModal();
    } else if (e.key.toLowerCase() === "s") {
      toggleShuffle();
    } else if (e.key.toLowerCase() === "r") {
      cycleRepeat();
    } else if (e.key.toLowerCase() === "m") {
      audioEngine.toggleMute();
    } else if (e.key.toLowerCase() === "l" && state.currentTrack) {
      toggleLike(state.currentTrack);
    } else if (e.key.toLowerCase() === "f") {
      toggleFullscreen(!state.fullscreenOpen);
    } else if (e.shiftKey && e.key === "ArrowRight") {
      playNext(false);
    } else if (e.shiftKey && e.key === "ArrowLeft") {
      playPrev();
    } else if (e.key === "ArrowRight") {
      audioEngine.seek(state.currentTime + 5);
    } else if (e.key === "ArrowLeft") {
      audioEngine.seek(state.currentTime - 5);
    } else if (e.altKey && e.key === "ArrowLeft") {
      navBack();
    } else if (e.altKey && e.key === "ArrowRight") {
      navForward();
    }
  });

  // OS Media Session handlers
  if ("mediaSession" in navigator) {
    try {
      navigator.mediaSession.setActionHandler("play", () => audioEngine.togglePlayPause());
      navigator.mediaSession.setActionHandler("pause", () => audioEngine.togglePlayPause());
      navigator.mediaSession.setActionHandler("previoustrack", () => playPrev());
      navigator.mediaSession.setActionHandler("nexttrack", () => playNext(false));
      navigator.mediaSession.setActionHandler("seekto", (d) => audioEngine.seek(d.seekTime));
    } catch (_) {}
  }

  // Native Android APK Media3 & Hardware Back handlers
  window.__onAndroidCommand = (cmd) => {
    if (cmd === "next") playNext(false);
    else if (cmd === "prev") playPrev();
  };
  window.__onAndroidAutoAdvanced = (trackJsonStr, queueJsonStr, newIndex) => {
    try {
      const nextTrack = JSON.parse(trackJsonStr);
      if (!nextTrack || !nextTrack.video_id) return;
      nextTrack.thumbnail = upgradeThumb(nextTrack.thumbnail || "");
      const prevTrack = state.currentTrack;
      if (prevTrack && prevTrack.video_id !== nextTrack.video_id) {
        state.playHistoryStack.push(prevTrack);
        if (state.playHistoryStack.length > 50) state.playHistoryStack.shift();
      }
      if (state.userQueue.length && state.userQueue[0].video_id === nextTrack.video_id) {
        state.userQueue.shift();
      } else if (queueJsonStr) {
        const parsedQ = JSON.parse(queueJsonStr);
        if (Array.isArray(parsedQ) && parsedQ.length) {
          state.contextQueue = parsedQ;
        }
        if (Number.isInteger(newIndex) && newIndex >= 0) {
          state.contextIndex = newIndex;
        }
      }
      state.currentTrack = nextTrack;
      state.currentTime = 0;
      state.duration = nextTrack.duration_sec || 0;
      state.isPlaying = true;
      state.isBuffering = true;
      audioEngine.loadedVideoId = nextTrack.video_id;
      audioEngine.pendingResumeTime = 0;
      setAmbientColorFromImage(nextTrack.thumbnail);
      emit("track");
      emit("playback");
      renderRightPanel();
      updateTrackRowsPlayingState();
      savePlaybackSnapshot(true);
      state.lyrics = null;
      emit("lyrics");
      api
        .getLyrics(nextTrack.video_id, nextTrack.title, nextTrack.artist)
        .then((lyr) => {
          if (state.currentTrack?.video_id === nextTrack.video_id) {
            state.lyrics = lyr;
            emit("lyrics");
          }
        })
        .catch(() => {});
    } catch (_) {}
  };
  window.addEventListener("pagehide", () => savePlaybackSnapshot(true));
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "hidden") savePlaybackSnapshot(true);
  });
  // Bulletproof thumbnail fallback: direct CDN -> local /api/img proxy (with 429/res fallback & disk cache) -> ytimg -> SVG placeholder
  const FALLBACK_ART_SVG =
    "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 120 120'%3E%3Crect width='120' height='120' fill='%23282828'/%3E%3Cpath fill='%23727272' d='M52 34v36.5a11 11 0 1 0 7 10.2V48h17V34H52z'/%3E%3C/svg%3E";
  document.addEventListener(
    "error",
    (e) => {
      const img = e.target;
      if (!img || img.tagName !== "IMG") return;
      const src = img.getAttribute("src") || "";
      if (!src || src.startsWith("data:")) return;
      const vid = img.dataset.vid || "";
      const stage = img.dataset.thumbStage || "";
      if (!stage && src.startsWith("http")) {
        img.dataset.thumbStage = "proxy";
        img.src = `/api/img?u=${encodeURIComponent(src)}&vid=${encodeURIComponent(vid)}`;
      } else if (stage === "proxy" && vid) {
        img.dataset.thumbStage = "ytimg";
        img.src = `https://i.ytimg.com/vi/${encodeURIComponent(vid)}/hqdefault.jpg`;
      } else if (stage !== "done") {
        img.dataset.thumbStage = "done";
        img.src = FALLBACK_ART_SVG;
      }
    },
    true
  );
  window.__onAndroidBack = () => {
    if (state.fullscreenOpen) {
      toggleFullscreen(false);
      return true;
    }
    const backdrop = document.getElementById("modal-backdrop");
    if (!backdrop.classList.contains("hidden")) {
      backdrop.classList.add("hidden");
      return true;
    }
    if (state.navIndex > 0) {
      navBack();
      return true;
    }
    return false;
  };

  // Mobile floating bottom tab bar (Home, Search, Library, Favorites)
  document.querySelectorAll("[data-mob-nav]").forEach((btn) => {
    btn.onclick = () => {
      const target = btn.dataset.mobNav;
      if (target === "library") {
        document.body.classList.toggle("mobile-lib-open");
        updateNavButtons();
        return;
      }
      document.body.classList.remove("mobile-lib-open");
      if (target === "home") navigate("home");
      else if (target === "search") {
        navigate("search", { q: state.searchQuery });
        setTimeout(() => document.getElementById("mobile-search-input")?.focus(), 120);
      } else if (target === "favorites") {
        navigate("liked");
      }
      updateNavButtons();
    };
  });

  // Mobile Search input inside Search view
  let mobSearchTimer = null;
  document.addEventListener("input", (e) => {
    if (e.target.id === "mobile-search-input") {
      const val = e.target.value;
      clearTimeout(mobSearchTimer);
      mobSearchTimer = setTimeout(() => {
        navigate("search", { q: val, filter: state.searchFilter }, true);
      }, 420);
    }
  });
  document.addEventListener("keydown", (e) => {
    if (e.target.id === "mobile-search-input" && e.key === "Enter") {
      clearTimeout(mobSearchTimer);
      navigate("search", { q: e.target.value, filter: state.searchFilter }, true);
    }
  });
  document.addEventListener("click", (e) => {
    if (e.target.id === "btn-mob-clear-search") {
      state.searchQuery = "";
      navigate("search", { q: "" }, true);
    }
  });

  // Touch drag & swipe on floating mini player bar (tap/swipe-up = fullscreen, swipe-left/right = next/prev)
  const playerBar = document.querySelector(".player-bar");
  if (playerBar) {
    let sx = 0, sy = 0, dx = 0, dy = 0, tracking = false;
    playerBar.addEventListener("touchstart", (e) => {
      if (window.innerWidth > 768 || e.target.closest("button") || e.target.closest("input")) return;
      sx = e.touches[0].clientX;
      sy = e.touches[0].clientY;
      dx = 0;
      dy = 0;
      tracking = true;
      playerBar.style.transition = "none";
    }, { passive: true });
    playerBar.addEventListener("touchmove", (e) => {
      if (!tracking) return;
      dx = e.touches[0].clientX - sx;
      dy = e.touches[0].clientY - sy;
      if (Math.abs(dx) > Math.abs(dy)) {
        playerBar.style.transform = `translateX(${Math.max(-90, Math.min(90, dx))}px)`;
      } else if (dy < 0) {
        playerBar.style.transform = `translateY(${Math.max(-50, dy * 0.5)}px)`;
      }
    }, { passive: true });
    playerBar.addEventListener("touchend", () => {
      if (!tracking) return;
      tracking = false;
      playerBar.style.transition = "transform 0.2s ease";
      playerBar.style.transform = "";
      if (dx < -55) playNext(false);
      else if (dx > 55) playPrev();
      else if (dy < -42) toggleFullscreen(true);
      else if (Math.abs(dx) < 10 && Math.abs(dy) < 10 && state.currentTrack) toggleFullscreen(true);
    });
  }

  // Drag down to close Fullscreen Now Playing overlay
  const fsOverlay = document.getElementById("fullscreen-overlay");
  if (fsOverlay) {
    let fsy = 0, fdy = 0, fsDragging = false;
    fsOverlay.addEventListener("touchstart", (e) => {
      if (e.target.closest("#fs-lyrics-col") || e.target.closest("input") || e.target.closest("button")) return;
      fsy = e.touches[0].clientY;
      fdy = 0;
      fsDragging = true;
      fsOverlay.style.transition = "none";
    }, { passive: true });
    fsOverlay.addEventListener("touchmove", (e) => {
      if (!fsDragging) return;
      fdy = e.touches[0].clientY - fsy;
      if (fdy > 0) {
        fsOverlay.style.transform = `translateY(${fdy}px)`;
      }
    }, { passive: true });
    fsOverlay.addEventListener("touchend", () => {
      if (!fsDragging) return;
      fsDragging = false;
      fsOverlay.style.transition = "transform 0.22s ease";
      if (fdy > 90) {
        fsOverlay.style.transform = "";
        toggleFullscreen(false);
      } else {
        fsOverlay.style.transform = "";
      }
    });
  }

  // Smooth horizontal mouse-drag scroll on carousels
  let dragScrollTarget = null, dragStartX = 0, dragScrollLeft = 0;
  document.addEventListener("mousedown", (e) => {
    const grid = e.target.closest(".card-grid");
    if (!grid || window.innerWidth > 768) return;
    dragScrollTarget = grid;
    dragStartX = e.pageX - grid.offsetLeft;
    dragScrollLeft = grid.scrollLeft;
  });
  document.addEventListener("mousemove", (e) => {
    if (!dragScrollTarget) return;
    const x = e.pageX - dragScrollTarget.offsetLeft;
    dragScrollTarget.scrollLeft = dragScrollLeft - (x - dragStartX) * 1.3;
  });
  document.addEventListener("mouseup", () => {
    dragScrollTarget = null;
  });
}

async function init() {
  bindGlobalEvents();
  updateVolumeUi();
  await refreshLibrary();
  restoreLastPlayback();
  updateNavButtons();
  renderRightPanel();
  await renderRoute(document.getElementById("view-root"));
  requestAnimationFrame(drawVisualizerLoop);
}

init();
