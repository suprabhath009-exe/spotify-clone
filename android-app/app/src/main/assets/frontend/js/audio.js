import { api } from "./api.js";
import { EQ_FREQUENCIES, emit, state } from "./state.js";
import { upgradeThumb } from "./views.js";

class DualDeckAudioEngine {
  constructor() {
    this.deckA = document.getElementById("audio-deck-a");
    this.deckB = document.getElementById("audio-deck-b");
    this.activeKey = "A";
    this.ctx = null;
    this.gains = { A: null, B: null };
    this.masterGain = null;
    this.eqFilters = [];
    this.analyser = null;
    this.freqData = null;
    this.crossfading = false;
    this.sleepInterval = null;
    this.sleepOnTrackEnd = false;
    this._onTrackEndHandler = null;
    this.loadedVideoId = null;
    this.pendingResumeTime = 0;
    this.isAndroid = typeof window.AndroidPlayer !== "undefined";
    if (this.isAndroid) {
      this._setupAndroidCallbacks();
    } else {
      this._setupDeckListeners(this.deckA, "A");
      this._setupDeckListeners(this.deckB, "B");
    }
  }

  syncAndroidQueue() {
    if (!this.isAndroid || !window.AndroidPlayer?.syncQueue) return;
    try {
      const s = state.profile.settings || {};
      const curIdx = Number.isInteger(state.contextIndex) ? state.contextIndex : -1;
      const beforeAndCurrent = curIdx >= 0 ? (state.contextQueue || []).slice(0, curIdx + 1) : [];
      const afterCurrent = (state.contextQueue || []).slice(Math.max(0, curIdx + 1));
      const combined = [...beforeAndCurrent, ...(state.userQueue || []), ...afterCurrent];
      window.AndroidPlayer.syncQueue(
        JSON.stringify(combined),
        curIdx >= 0 ? curIdx : -1,
        state.repeatMode || "off",
        s.autoplay !== false,
        s.audio_quality || "high"
      );
    } catch (_) {}
  }

  syncAndroidModes() {
    if (!this.isAndroid || !window.AndroidPlayer?.setPlaybackModes) return;
    try {
      const s = state.profile.settings || {};
      window.AndroidPlayer.setPlaybackModes(
        state.repeatMode || "off",
        s.autoplay !== false,
        s.audio_quality || "high"
      );
    } catch (_) {}
  }

  _setupAndroidCallbacks() {
    window.__onAndroidTime = (posSec, durSec) => {
      state.currentTime = posSec || 0;
      if (durSec > 0) state.duration = durSec;
      emit("time");
    };
    window.__onAndroidPlayback = (isPlaying, isBuffering, posSec, durSec) => {
      state.isPlaying = !!isPlaying;
      state.isBuffering = !!isBuffering;
      if (posSec >= 0) state.currentTime = posSec;
      if (durSec > 0) state.duration = durSec;
      emit("playback");
      emit("time");
    };
    window.__onAndroidTrackEnded = () => {
      if (this.sleepOnTrackEnd) {
        this.sleepOnTrackEnd = false;
        state.sleepTimerLabel = "";
        state.isPlaying = false;
        emit("playback");
        return;
      }
      if (state.repeatMode === "one" && state.currentTrack) {
        this.seek(0);
        window.AndroidPlayer.togglePlayPause();
        return;
      }
      if (this._onTrackEndHandler) {
        this._onTrackEndHandler(false);
      }
    };
  }

  get activeDeck() {
    return this.activeKey === "A" ? this.deckA : this.deckB;
  }

  get inactiveDeck() {
    return this.activeKey === "A" ? this.deckB : this.deckA;
  }

  setOnTrackEnd(fn) {
    this._onTrackEndHandler = fn;
  }

  ensureAudioGraph() {
    if (this.ctx) {
      if (this.ctx.state === "suspended") {
        this.ctx.resume().catch(() => {});
      }
      return;
    }
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) return;

    this.ctx = new AudioCtx();
    const srcA = this.ctx.createMediaElementSource(this.deckA);
    const srcB = this.ctx.createMediaElementSource(this.deckB);

    this.gains.A = this.ctx.createGain();
    this.gains.B = this.ctx.createGain();
    this.gains.A.gain.value = 1;
    this.gains.B.gain.value = 0;

    // 10-band Graphic Equalizer
    this.eqFilters = EQ_FREQUENCIES.map((freq, idx) => {
      const f = this.ctx.createBiquadFilter();
      f.type = idx === 0 ? "lowshelf" : idx === EQ_FREQUENCIES.length - 1 ? "highshelf" : "peaking";
      f.frequency.value = freq;
      f.Q.value = 1.4;
      f.gain.value = 0;
      return f;
    });

    this.masterGain = this.ctx.createGain();
    this.analyser = this.ctx.createAnalyser();
    this.analyser.fftSize = 128;
    this.analyser.smoothingTimeConstant = 0.8;
    this.freqData = new Uint8Array(this.analyser.frequencyBinCount);

    srcA.connect(this.gains.A);
    srcB.connect(this.gains.B);

    let chainNode = this.eqFilters[0];
    this.gains.A.connect(chainNode);
    this.gains.B.connect(chainNode);

    for (let i = 0; i < this.eqFilters.length - 1; i++) {
      this.eqFilters[i].connect(this.eqFilters[i + 1]);
    }
    this.eqFilters[this.eqFilters.length - 1].connect(this.masterGain);
    this.masterGain.connect(this.analyser);
    this.analyser.connect(this.ctx.destination);

    this.applySettings();
  }

  applySettings() {
    const s = state.profile.settings || {};
    const vol = state.muted ? 0 : state.volume;
    const normFactor = s.normalize_volume ? 0.92 : 1.0;

    if (this.isAndroid) {
      window.AndroidPlayer.setVolume(vol * normFactor);
      window.AndroidPlayer.setSpeed(Number(s.playback_speed || 1.0));
      window.AndroidPlayer.applyEqualizer(!!s.eq_enabled, JSON.stringify(s.eq_bands || []));
      this.syncAndroidModes();
      return;
    }

    if (this.masterGain && this.ctx) {
      this.masterGain.gain.setTargetAtTime(vol * normFactor, this.ctx.currentTime, 0.03);
    } else {
      this.deckA.volume = vol;
      this.deckB.volume = vol;
    }

    const speed = Number(s.playback_speed || 1.0);
    this.deckA.playbackRate = speed;
    this.deckB.playbackRate = speed;

    if (this.eqFilters.length && this.ctx) {
      const bands = s.eq_bands || [];
      this.eqFilters.forEach((filter, idx) => {
        const db = s.eq_enabled ? Number(bands[idx] || 0) : 0;
        filter.gain.setTargetAtTime(db, this.ctx.currentTime, 0.03);
      });
    }
  }

  _setupDeckListeners(deck, key) {
    deck.addEventListener("timeupdate", () => {
      if (this.activeKey !== key) return;
      state.currentTime = deck.currentTime || 0;
      state.duration = Number.isFinite(deck.duration) ? deck.duration : state.currentTrack?.duration_sec || 0;
      emit("time");

      // Crossfade check
      const cf = Number(state.profile.settings?.crossfade_seconds || 0);
      if (
        cf > 0 &&
        !this.crossfading &&
        state.repeatMode !== "one" &&
        Number.isFinite(deck.duration) &&
        deck.duration > cf + 2 &&
        deck.duration - deck.currentTime <= cf
      ) {
        if (this._onTrackEndHandler) {
          this.crossfading = true;
          this._onTrackEndHandler(true);
        }
      }
    });

    deck.addEventListener("waiting", () => {
      if (this.activeKey === key) {
        state.isBuffering = true;
        emit("playback");
      }
    });

    deck.addEventListener("playing", () => {
      if (this.activeKey === key) {
        state.isBuffering = false;
        state.isPlaying = true;
        emit("playback");
      }
    });

    deck.addEventListener("pause", () => {
      if (this.activeKey === key && !this.crossfading) {
        state.isPlaying = false;
        emit("playback");
      }
    });

    deck.addEventListener("ended", () => {
      if (this.activeKey !== key) return;
      if (this.sleepOnTrackEnd) {
        this.sleepOnTrackEnd = false;
        state.sleepTimerLabel = "";
        state.isPlaying = false;
        emit("playback");
        return;
      }
      if (state.repeatMode === "one") {
        deck.currentTime = 0;
        deck.play().catch(() => {});
        return;
      }
      if (this._onTrackEndHandler && !this.crossfading) {
        this._onTrackEndHandler(false);
      }
    });

    deck.addEventListener("error", () => {
      if (this.activeKey !== key) return;
      state.isBuffering = false;
      if (state.profile.settings?.autoplay !== false && this._onTrackEndHandler && !this.crossfading) {
        this._onTrackEndHandler(false);
      }
    });
  }

  buildStreamUrl(videoId) {
    const quality = state.profile.settings?.audio_quality || "high";
    return `/api/stream/${encodeURIComponent(videoId)}?quality=${encodeURIComponent(quality)}`;
  }

  async playTrack(track, { useCrossfade = false, contextType = "", contextId = "", resumeFromSec = 0 } = {}) {
    if (!track || !track.video_id) return;
    if (track.thumbnail) track.thumbnail = upgradeThumb(track.thumbnail);
    this.loadedVideoId = track.video_id;
    this.pendingResumeTime = 0;

    if (this.isAndroid) {
      state.currentTrack = track;
      state.currentTime = resumeFromSec > 3 ? resumeFromSec : 0;
      state.duration = track.duration_sec || 0;
      state.isBuffering = true;
      state.isPlaying = true;
      emit("track");
      emit("playback");
      const src = this.buildStreamUrl(track.video_id);
      this.syncAndroidQueue();
      window.AndroidPlayer.playTrack(JSON.stringify(track), src);
      if (resumeFromSec > 3) {
        setTimeout(() => {
          if (state.currentTrack?.video_id === track.video_id) {
            window.AndroidPlayer.seekTo(resumeFromSec);
          }
        }, 350);
      }
      this.applySettings();
      api.recordHistory(track, contextType, contextId).catch(() => {});
      state.lyrics = null;
      emit("lyrics");
      api
        .getLyrics(track.video_id, track.title, track.artist)
        .then((lyr) => {
          if (state.currentTrack?.video_id === track.video_id) {
            state.lyrics = lyr;
            emit("lyrics");
          }
        })
        .catch(() => {});
      return;
    }

    this.ensureAudioGraph();

    const prevKey = this.activeKey;
    const prevDeck = this.activeDeck;
    const nextKey = useCrossfade ? (prevKey === "A" ? "B" : "A") : prevKey;
    const nextDeck = nextKey === "A" ? this.deckA : this.deckB;

    if (!useCrossfade) {
      this.crossfading = false;
      this.inactiveDeck.pause();
      this.inactiveDeck.removeAttribute("src");
    }

    this.activeKey = nextKey;
    state.currentTrack = track;
    state.currentTime = 0;
    state.duration = track.duration_sec || 0;
    state.isBuffering = true;
    state.isPlaying = true;
    emit("track");
    emit("playback");

    const src = this.buildStreamUrl(track.video_id);
    nextDeck.src = src;
    nextDeck.playbackRate = Number(state.profile.settings?.playback_speed || 1.0);

    if (this.ctx && this.gains.A && this.gains.B) {
      const now = this.ctx.currentTime;
      const cf = useCrossfade ? Number(state.profile.settings?.crossfade_seconds || 3) : 0;
      if (useCrossfade && cf > 0) {
        this.gains[nextKey].gain.setValueAtTime(0.01, now);
        this.gains[nextKey].gain.linearRampToValueAtTime(1.0, now + cf);
        this.gains[prevKey].gain.setValueAtTime(this.gains[prevKey].gain.value, now);
        this.gains[prevKey].gain.linearRampToValueAtTime(0.0, now + cf);
        setTimeout(() => {
          prevDeck.pause();
          prevDeck.removeAttribute("src");
          this.crossfading = false;
        }, cf * 1000 + 150);
      } else {
        this.gains[nextKey].gain.setValueAtTime(1.0, now);
        this.gains[prevKey === "A" ? "B" : "A"].gain.setValueAtTime(0.0, now);
      }
    }

    try {
      await nextDeck.play();
      if (resumeFromSec > 3) {
        nextDeck.currentTime = resumeFromSec;
      }
      state.isBuffering = false;
      state.isPlaying = true;
    } catch (err) {
      state.isBuffering = false;
      state.isPlaying = false;
      console.warn("Audio playback failed:", err);
    }

    this.updateMediaSession(track);
    emit("playback");

    // Record history & fetch lyrics asynchronously
    api.recordHistory(track, contextType, contextId).catch(() => {});
    state.lyrics = null;
    emit("lyrics");
    api
      .getLyrics(track.video_id, track.title, track.artist)
      .then((lyr) => {
        if (state.currentTrack?.video_id === track.video_id) {
          state.lyrics = lyr;
          emit("lyrics");
        }
      })
      .catch(() => {});
  }

  togglePlayPause() {
    if (!state.currentTrack) return;
    if (this.loadedVideoId !== state.currentTrack.video_id) {
      const resumeAt = this.pendingResumeTime || state.currentTime || 0;
      this.playTrack(state.currentTrack, {
        contextType: state.contextMeta?.type || "",
        contextId: state.contextMeta?.id || "",
        resumeFromSec: resumeAt > 3 ? resumeAt : 0,
      });
      return;
    }
    if (this.isAndroid) {
      window.AndroidPlayer.togglePlayPause();
      return;
    }
    this.ensureAudioGraph();
    if (this.activeDeck.paused) {
      this.activeDeck.play().catch(() => {});
      state.isPlaying = true;
    } else {
      this.activeDeck.pause();
      state.isPlaying = false;
    }
    emit("playback");
  }

  seek(seconds) {
    if (!Number.isFinite(seconds)) return;
    if (this.isAndroid) {
      window.AndroidPlayer.seekTo(Math.max(0, seconds));
      state.currentTime = Math.max(0, seconds);
      emit("time");
      return;
    }
    if (!this.activeDeck) return;
    this.activeDeck.currentTime = Math.max(0, Math.min(seconds, this.activeDeck.duration || seconds));
    state.currentTime = this.activeDeck.currentTime;
    emit("time");
  }

  setVolume(val) {
    state.volume = Math.max(0, Math.min(1, val));
    if (state.volume > 0) state.muted = false;
    this.applySettings();
    emit("volume");
  }

  toggleMute() {
    state.muted = !state.muted;
    this.applySettings();
    emit("volume");
  }

  getFrequencyData() {
    if (!this.analyser || !this.freqData) return null;
    this.analyser.getByteFrequencyData(this.freqData);
    return this.freqData;
  }

  setSleepTimer(minutesOrMode) {
    if (this.sleepInterval) {
      clearInterval(this.sleepInterval);
      this.sleepInterval = null;
    }
    this.sleepOnTrackEnd = false;
    state.sleepTimerEnd = null;
    state.sleepTimerLabel = "";
    if (this.isAndroid && window.AndroidPlayer?.setSleepOnTrackEnd) {
      window.AndroidPlayer.setSleepOnTrackEnd(false);
    }

    if (minutesOrMode === "off") {
      emit("sleep");
      return;
    }
    if (minutesOrMode === "end") {
      this.sleepOnTrackEnd = true;
      if (this.isAndroid && window.AndroidPlayer?.setSleepOnTrackEnd) {
        window.AndroidPlayer.setSleepOnTrackEnd(true);
      }
      state.sleepTimerLabel = "End of track";
      emit("sleep");
      return;
    }
    const mins = Number(minutesOrMode);
    if (mins > 0) {
      state.sleepTimerEnd = Date.now() + mins * 60000;
      const updateLabel = () => {
        const rem = Math.max(0, state.sleepTimerEnd - Date.now());
        if (rem <= 0) {
          clearInterval(this.sleepInterval);
          this.sleepInterval = null;
          state.sleepTimerEnd = null;
          state.sleepTimerLabel = "";
          if (this.isAndroid && window.AndroidPlayer?.pausePlayback) {
            window.AndroidPlayer.pausePlayback();
          } else if (!this.activeDeck.paused) {
            this.activeDeck.pause();
          }
          state.isPlaying = false;
          emit("playback");
          emit("sleep");
          return;
        }
        const m = Math.ceil(rem / 60000);
        state.sleepTimerLabel = `${m}m left`;
        emit("sleep");
      };
      updateLabel();
      this.sleepInterval = setInterval(updateLabel, 10000);
    }
  }

  updateMediaSession(track) {
    if (!("mediaSession" in navigator)) return;
    try {
      navigator.mediaSession.metadata = new MediaMetadata({
        title: track.title,
        artist: track.artist,
        album: track.album || "YouTube Music",
        artwork: track.thumbnail ? [{ src: track.thumbnail, sizes: "512x512", type: "image/jpeg" }] : [],
      });
    } catch (_) {}
  }
}

export const audioEngine = new DualDeckAudioEngine();
