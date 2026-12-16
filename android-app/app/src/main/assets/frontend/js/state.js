export const EQ_FREQUENCIES = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];

export const EQ_PRESETS = {
  Flat: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
  "Bass Boost": [6, 5, 4, 2, 0, 0, 0, 1, 2, 2],
  Electronic: [5, 4, 2, 0, -2, 1, 2, 3, 4, 5],
  "Hip-Hop": [5, 5, 3, 1, -1, -1, 1, 2, 3, 3],
  Pop: [-1, 1, 3, 4, 3, 0, -1, 1, 2, 3],
  Rock: [4, 3, 2, 0, -1, 0, 2, 3, 4, 4],
  Acoustic: [3, 2, 1, 1, 2, 1, 2, 3, 3, 2],
  "Vocal Booster": [-2, -2, 0, 2, 4, 5, 4, 2, 0, -1],
  "Late Night": [3, 2, 1, 0, 0, 1, 2, 1, 0, -1],
};

const listeners = new Set();

export const state = {
  // Navigation history stack
  navStack: [{ route: "home", params: {} }],
  navIndex: 0,

  // Library snapshot
  profile: {
    display_name: "Suprabhath",
    avatar_color: "#1DB954",
    plan_name: "Premium",
    settings: {
      audio_quality: "high",
      crossfade_seconds: 0,
      gapless: true,
      autoplay: true,
      normalize_volume: true,
      eq_enabled: false,
      eq_preset: "Flat",
      eq_bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
      playback_speed: 1.0,
      compact_library: false,
      country: "IN",
      language_priority: "telugu_hindi",
    },
  },
  lastPlayed: null,
  lastPlayback: null,
  playlists: [],
  likedTracks: [],
  likedIds: new Set(),
  savedAlbums: [],
  followedArtists: [],
  savedPlaylists: [],
  downloads: [],
  downloadedIds: new Set(),

  // Library UI state
  libFilter: "all",
  libSearch: "",
  libSort: "recents",

  // Playback Queue & State
  currentTrack: null,
  isPlaying: false,
  isBuffering: false,
  currentTime: 0,
  duration: 0,
  showRemainingTime: false,
  volume: 0.85,
  muted: false,
  shuffle: false,
  repeatMode: "off", // 'off' | 'all' | 'one'
  videoMode: false,

  userQueue: [], // tracks explicitly queued via "Add to queue"
  contextQueue: [], // remaining tracks from current playlist/album/search
  originalContextTracks: [],
  contextIndex: -1,
  playHistoryStack: [], // previous tracks in session
  contextMeta: { type: "", id: "", label: "YOUTUBE MUSIC" },

  // Lyrics & Sleep Timer
  lyrics: null,
  sleepTimerEnd: null,
  sleepTimerLabel: "",
  activeDevice: "This Web Browser (YouTube Audio)",

  // UI Panels
  rightOpen: true,
  rightTab: "now-playing", // 'now-playing' | 'queue' | 'devices'
  fullscreenOpen: false,
  miniPlayerOpen: false,
  homeFilter: "all",
  searchQuery: "",
  searchFilter: "all",
};

export function subscribe(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

export function emit(event = "change") {
  for (const fn of listeners) {
    try {
      fn(event, state);
    } catch (err) {
      console.error("State subscriber error:", err);
    }
  }
}

export function applyLibrarySnapshot(snap) {
  if (!snap) return;
  if (snap.profile) state.profile = snap.profile;
  state.playlists = snap.playlists || [];
  state.likedTracks = snap.liked_tracks || [];
  state.likedIds = new Set(snap.liked_ids || []);
  state.savedAlbums = snap.saved_albums || [];
  state.followedArtists = snap.followed_artists || [];
  state.savedPlaylists = snap.saved_playlists || [];
  state.downloads = snap.downloads || [];
  state.downloadedIds = new Set(snap.downloaded_ids || []);
  state.lastPlayed = snap.last_played || null;
  state.lastPlayback = snap.last_playback || null;
  emit("library");
}

export function currentRoute() {
  return state.navStack[state.navIndex] || { route: "home", params: {} };
}

export function navigate(route, params = {}, replace = false) {
  document.body.classList.remove("mobile-lib-open");
  const entry = { route, params };
  if (replace) {
    state.navStack[state.navIndex] = entry;
  } else {
    state.navStack = state.navStack.slice(0, state.navIndex + 1);
    state.navStack.push(entry);
    state.navIndex = state.navStack.length - 1;
  }
  emit("route");
}

export function navBack() {
  if (state.navIndex > 0) {
    state.navIndex -= 1;
    emit("route");
  }
}

export function navForward() {
  if (state.navIndex < state.navStack.length - 1) {
    state.navIndex += 1;
    emit("route");
  }
}

export function formatTime(sec) {
  if (!Number.isFinite(sec) || sec < 0) return "0:00";
  const total = Math.floor(sec);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  return `${m}:${String(s).padStart(2, "0")}`;
}
