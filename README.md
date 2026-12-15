# Spotify Clone (YouTube Audio Engine + Android APK)

A full-featured **Spotify Music** clone for both **Desktop/Web** and **Android (Standalone APK)** where every Spotify feature works seamlessly while songs are searched, extracted, and streamed directly from YouTube in the background.

---

## 📱 Download & Install the Android APK on Your Phone

You do **not** need a PC or external server to use the APK—YouTube extraction, search, background playback, SQLite library, and the smart recommendation engine all run natively on your phone.

### Step-by-step Download & Installation

1. **Open the GitHub Releases page** on your Android phone:
   - Go to **`https://github.com/suprabhath009-exe/spotify-clone/releases`** (or tap **Releases** on the right/bottom of this repository page).
2. **Download the APK**:
   - Under the latest release (**`v1.0.0`**), open **Assets** and tap **`SpotifyClone-v1.0.0.apk`** to download it to your phone.
3. **Allow APK Installation (first time only)**:
   - Open the downloaded `.apk` file from your browser's **Downloads** or your phone's **Files** app.
   - If Android asks *"For your security, your phone is not allowed to install unknown apps from this source"*, tap **Settings** → toggle on **Allow from this source**, then go back.
4. **Install & Open**:
   - Tap **Install**, then **Open** the **Spotify** app.
   - Grant the notification permission when prompted so lockscreen and background playback controls appear cleanly.

> **Alternative:** You can also download the APK directly from the **`apk/`** folder in this repository (`apk/SpotifyClone-v1.0.0.apk` → **View raw** / **Download**).

---

## ✨ Features

- **Every Core Spotify Feature**:
  - **Home Feed**: Time-of-day greeting, Quick Picks, Made For You mix, Recently Played, Trending Charts, Popular Artists, Featured Moods & Genres.
  - **Search & Browse**: Instant search suggestions, Top Result hero card, Songs, Artists, Albums, Playlists, Music Videos, Raw YouTube search, and colorful Browse Categories.
  - **Your Library**: Custom Playlists (create, edit cover/title/description, folders, pin, drag-and-drop track reorder, inline filter, JSON export, inline recommended tracks), Liked Songs, Saved Albums, Followed Artists, Saved Playlists, and Offline Downloads.
  - **Playback Engine**: Shuffle, Repeat (`Off` / `All` / `One`), Queue management (`Add to queue`, `Next from...`), Synced LRC Karaoke Lyrics (click any line to seek), 10-Band Graphic Equalizer with presets, Playback Speed (`0.75x–2.0x`), Sleep Timer, Volume Normalization, Crossfade (web), and Music Video (`MV`) toggle.
  - **Listening Stats ("Your Wrapped")**: Total streams, minutes listened, Top Artists, and Top Tracks.
- **Zero-Delay Playback & Background Service**:
  - **Android APK**: Uses **Media3 ExoPlayer** foreground `MediaSessionService` (keeps playing with screen off, lockscreen & Bluetooth controls), **512 MB LRU disk cache** (`SimpleCache`), and **NewPipeExtractor** on-device stream extraction with **background pre-fetching** of upcoming tracks so the next song plays with zero delay.
- **Smart "Next Song" Learning Algorithm**:
  - Continuously learns from your listening behavior: **completions** (`+2.5`), **likes** (`+4.5`), **playlist adds** (`+3.5`), **replays** (`+3.0`), and **early skips** (`-3.0`), plus **track-to-track transition weights** and artist diversity clamping so Autoplay / Smart Radio queues the songs you actually want next.

---

## 💻 Run on Desktop / Web (Optional)

```bash
cd spotify-clone
python3 -m venv .venv
./.venv/bin/pip install fastapi uvicorn yt-dlp ytmusicapi syncedlyrics httpx
./run.sh
```

Then open `http://localhost:8080`.

---

## 🛠️ Build the Android APK Yourself (Optional)

Requirements: JDK 17 + Android SDK 34 (`android-app/local.properties` pointing `sdk.dir` to your Android SDK).

```bash
cd android-app
gradle assembleRelease
```

The signed APK is generated at `android-app/app/build/outputs/apk/release/app-release.apk`.
