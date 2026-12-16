import { api } from "./api.js";
import { audioEngine } from "./audio.js";
import { EQ_FREQUENCIES, EQ_PRESETS, emit, formatTime, navigate, state } from "./state.js";

const GENRE_COLORS = [
  "#e13300", "#1e3264", "#8d67ab", "#e8115b", "#148a08", "#bc5900",
  "#d84000", "#503750", "#006450", "#477d95", "#ba5d07", "#af2896",
  "#777777", "#537aa1", "#dc148c", "#0d73ec",
];

export function esc(str) {
  return String(str ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;");
}

export function showToast(msg, type = "info") {
  const container = document.getElementById("toast-container");
  const el = document.createElement("div");
  el.className = `toast ${type}`;
  el.textContent = msg;
  container.appendChild(el);
  setTimeout(() => {
    el.remove();
  }, 3200);
}

export function upgradeThumb(url) {
  if (!url) return "";
  let u = String(url).trim();
  if (u.startsWith("//")) u = "https:" + u;
  if (u.includes("googleusercontent.com") || u.includes("ggpht.com")) {
    u = u.replace(/=w\d+-h\d+/g, "=w544-h544").replace(/=s\d+(?=[-&?]|$)/g, "=s544");
  } else if (u.includes("i.ytimg.com/vi/") || u.includes("img.youtube.com/vi/")) {
    u = u.replace(/\/(default|mqdefault)\.(jpg|webp)$/i, "/hqdefault.jpg");
  }
  return u;
}

export function setAmbientColorFromImage(url) {
  const hdUrl = upgradeThumb(url);
  if (!hdUrl) {
    document.documentElement.style.setProperty("--ambient-rgb", "30, 70, 120");
    return;
  }
  const img = new Image();
  img.onload = () => {
    try {
      const c = document.createElement("canvas");
      c.width = 8;
      c.height = 8;
      const ctx = c.getContext("2d");
      ctx.drawImage(img, 0, 0, 8, 8);
      const data = ctx.getImageData(0, 0, 8, 8).data;
      let r = 0, g = 0, b = 0, count = 0;
      for (let i = 0; i < data.length; i += 4) {
        r += data[i];
        g += data[i + 1];
        b += data[i + 2];
        count++;
      }
      r = Math.min(200, Math.max(30, Math.round(r / count)));
      g = Math.min(200, Math.max(30, Math.round(g / count)));
      b = Math.min(200, Math.max(30, Math.round(b / count)));
      document.documentElement.style.setProperty("--ambient-rgb", `${r}, ${g}, ${b}`);
    } catch (_) {}
  };
  img.src = `/api/img?u=${encodeURIComponent(hdUrl)}`;
}

function getGreeting() {
  const h = new Date().getHours();
  if (h < 12) return "Good morning";
  if (h < 18) return "Good afternoon";
  return "Good evening";
}

function playIconSvg(size = 16) {
  return `<svg viewBox="0 0 16 16" width="${size}" height="${size}"><path fill="currentColor" d="M3 1.713a.7.7 0 0 1 1.05-.607l10.89 6.288a.7.7 0 0 1 0 1.212L4.05 14.894A.7.7 0 0 1 3 14.288V1.713z"/></svg>`;
}

function heartIcon(liked) {
  if (liked) {
    return `<svg viewBox="0 0 16 16" width="16" height="16"><path fill="currentColor" d="M15.724 4.22A4.313 4.313 0 0 0 12.192.814a4.269 4.269 0 0 0-3.622 1.13.837.837 0 0 1-1.14 0 4.272 4.272 0 0 0-6.21 5.855l5.916 7.05a1.128 1.128 0 0 0 1.727 0l5.916-7.05a4.228 4.228 0 0 0 .945-3.577z"/></svg>`;
  }
  return `<svg viewBox="0 0 16 16" width="16" height="16"><path fill="currentColor" d="M1.69 2A4.582 4.582 0 0 1 8 2.023 4.583 4.583 0 0 1 11.88.817h.002a4.618 4.618 0 0 1 3.782 3.65v.003a4.543 4.543 0 0 1-1.011 3.84L9.35 14.629a1.765 1.765 0 0 1-2.093.464 1.762 1.762 0 0 1-.605-.463L1.348 8.309A4.582 4.582 0 0 1 1.689 2zm3.158.256a3.082 3.082 0 0 0-2.753 1.545 3.073 3.073 0 0 0 .354 3.553l5.304 6.319a.262.262 0 0 0 .203.093.265.265 0 0 0 .202-.093l5.305-6.32a3.058 3.058 0 0 0 .672-2.587 3.118 3.118 0 0 0-2.55-2.463 3.081 3.081 0 0 0-2.752 1.017l-.002.002-.384.426a.75.75 0 0 1-1.116 0l-.386-.428a3.08 3.08 0 0 0-2.087-.972z"/></svg>`;
}

export function renderMediaCard(item) {
  const thumb = upgradeThumb(item.thumbnail || "");
  if (item.kind === "artist") {
    return `
      <div class="media-card" data-open-artist="${esc(item.artist_id)}" data-ctx-type="artist" data-ctx-json="${esc(JSON.stringify(item))}">
        <div class="media-card-art round">
          <img src="${esc(thumb)}" alt="${esc(item.name)}" loading="lazy" />
          <button class="card-play-fab" data-play-artist="${esc(item.artist_id)}" title="Play Artist">${playIconSvg(20)}</button>
        </div>
        <div class="media-card-title">${esc(item.name)}</div>
        <div class="media-card-sub">Artist${item.subscribers ? " • " + esc(item.subscribers) : ""}</div>
      </div>
    `;
  }
  if (item.kind === "album") {
    return `
      <div class="media-card" data-open-album="${esc(item.album_id)}" data-ctx-type="album" data-ctx-json="${esc(JSON.stringify(item))}">
        <div class="media-card-art">
          <img src="${esc(thumb)}" alt="${esc(item.title)}" loading="lazy" />
          <button class="card-play-fab" data-play-album="${esc(item.album_id)}" title="Play Album">${playIconSvg(20)}</button>
        </div>
        <div class="media-card-title">${esc(item.title)}</div>
        <div class="media-card-sub">${esc(item.year ? item.year + " • " : "")}${esc(item.artist || "Album")}</div>
      </div>
    `;
  }
  if (item.kind === "playlist") {
    return `
      <div class="media-card" data-open-ytpl="${esc(item.browse_id)}">
        <div class="media-card-art">
          <img src="${esc(thumb)}" alt="${esc(item.title)}" loading="lazy" />
          <button class="card-play-fab" data-play-ytpl="${esc(item.browse_id)}" title="Play Playlist">${playIconSvg(20)}</button>
        </div>
        <div class="media-card-title">${esc(item.title)}</div>
        <div class="media-card-sub">${esc(item.author || "Playlist")}</div>
      </div>
    `;
  }
  // Track card
  return `
    <div class="media-card track-card" data-play-single="${esc(JSON.stringify(item))}" data-ctx-type="track" data-ctx-json="${esc(JSON.stringify(item))}">
      <div class="media-card-art">
        <img src="${esc(thumb)}" data-vid="${esc(item.video_id || "")}" alt="${esc(item.title)}" loading="lazy" />
        <button class="card-play-fab" title="Play">${playIconSvg(20)}</button>
      </div>
      <div class="media-card-title">${esc(item.title)}</div>
      <div class="media-card-sub">${esc(item.artist)}</div>
    </div>
  `;
}

export function renderTrackTable(tracks, {
  showAlbum = true,
  showIndex = true,
  draggable = false,
  playlistId = "",
  contextType = "list",
  contextId = "",
  contextLabel = "PLAYLIST",
} = {}) {
  if (!tracks || !tracks.length) {
    return `<div style="padding:36px 0; color:var(--text-subdued); text-align:center;">No tracks here yet.</div>`;
  }
  const currentVid = state.currentTrack?.video_id;

  const rowsHtml = tracks
    .map((t, idx) => {
      const isPlaying = currentVid === t.video_id;
      const liked = state.likedIds.has(t.video_id);
      const downloaded = state.downloadedIds.has(t.video_id);
      const trackJson = esc(JSON.stringify(t));
      return `
        <tr class="track-row ${isPlaying ? "playing" : ""}"
            data-track-index="${idx}"
            data-video-id="${esc(t.video_id)}"
            data-track-json="${trackJson}"
            data-ctx-type="track"
            data-ctx-json="${trackJson}"
            data-context-type="${esc(contextType)}"
            data-context-id="${esc(contextId)}"
            data-context-label="${esc(contextLabel)}"
            ${draggable ? `draggable="true" data-entry-id="${t.id || ""}" data-playlist-id="${esc(playlistId)}"` : ""}>
          <td>
            <div class="track-index-wrap">
              <span class="row-num">${isPlaying && state.isPlaying ? `<span class="eq-bars"><span></span><span></span><span></span></span>` : showIndex ? idx + 1 : ""}</span>
              <span class="row-play-icon">${playIconSvg(14)}</span>
            </div>
          </td>
          <td>
            <div class="track-main-cell">
              <img class="track-thumb" src="${esc(upgradeThumb(t.thumbnail || ""))}" data-vid="${esc(t.video_id || "")}" alt="" loading="lazy" />
              <div class="track-title-col">
                <div class="row-title">${esc(t.title)}</div>
                <div class="row-sub">
                  ${t.is_explicit ? `<span class="explicit-tag">E</span>` : ""}
                  ${downloaded ? `<span class="offline-pill">OFFLINE</span>` : ""}
                  ${
                    t.artist_id
                      ? `<span class="row-link" data-open-artist="${esc(t.artist_id)}">${esc(t.artist)}</span>`
                      : `<span>${esc(t.artist)}</span>`
                  }
                </div>
              </div>
            </div>
          </td>
          ${
            showAlbum
              ? `<td><span class="row-sub ${t.album_id ? "row-link" : ""}" ${t.album_id ? `data-open-album="${esc(t.album_id)}"` : ""}>${esc(t.album || "—")}</span></td>`
              : ""
          }
          <td>
            <span class="row-actions ${liked ? "has-active" : ""}">
              <button class="like-circle-btn row-like-btn ${liked ? "liked" : ""}" data-like-track="${trackJson}" title="${liked ? "Remove from Liked Songs" : "Save to Liked Songs"}">
                ${heartIcon(liked)}
              </button>
              <button class="icon-btn-subtle row-more-btn" data-open-track-menu="${trackJson}" title="More options">•••</button>
            </span>
            <span>${esc(t.duration || formatTime(t.duration_sec || 0))}</span>
          </td>
        </tr>
      `;
    })
    .join("");

  return `
    <table class="track-table" data-tracks-list="${esc(JSON.stringify(tracks))}">
      <thead>
        <tr>
          <th style="width:44px; text-align:center;">#</th>
          <th>Title</th>
          ${showAlbum ? `<th>Album</th>` : ""}
          <th class="col-dur">Duration</th>
        </tr>
      </thead>
      <tbody>${rowsHtml}</tbody>
    </table>
  `;
}

export async function renderRoute(root) {
  const { route, params } = state.navStack[state.navIndex] || { route: "home", params: {} };

  if (route === "home") return renderHomeView(root);
  if (route === "search") return renderSearchView(root, params);
  if (route === "playlist") return renderUserPlaylistView(root, params.id);
  if (route === "liked") return renderLikedView(root);
  if (route === "yt-playlist") return renderYtPlaylistView(root, params.id);
  if (route === "album") return renderAlbumView(root, params.id);
  if (route === "artist") return renderArtistView(root, params.id);
  if (route === "mood") return renderMoodView(root, params);
  if (route === "charts") return renderChartsView(root, params);
  if (route === "lyrics") return renderLyricsView(root);
  if (route === "downloads") return renderDownloadsView(root);
  if (route === "stats") return renderStatsView(root);
  return renderHomeView(root);
}

async function renderHomeView(root) {
  root.innerHTML = `
    <div class="chip-row">
      <button class="filter-pill ${state.homeFilter === "all" ? "active" : ""}" data-home-filter="all">All</button>
      <button class="filter-pill ${state.homeFilter === "music" ? "active" : ""}" data-home-filter="music">Music</button>
      <button class="filter-pill ${state.homeFilter === "charts" ? "active" : ""}" data-home-filter="charts">Top Charts</button>
      <button class="filter-pill ${state.homeFilter === "moods" ? "active" : ""}" data-home-filter="moods">Moods & Genres</button>
    </div>
    <h1 class="greeting-title">${getGreeting()}</h1>
    <div class="quick-picks-grid">
      ${Array(6).fill('<div class="skeleton" style="height:60px;"></div>').join("")}
    </div>
    <div class="card-grid">
      ${Array(6).fill('<div class="skeleton" style="height:240px;"></div>').join("")}
    </div>
  `;

  try {
    const country = state.profile.settings?.country || "IN";
    const quality = state.profile.settings?.audio_quality || "high";
    const data = await api.getHome(country);

    if (data.quick_picks?.[0]?.thumbnail) {
      setAmbientColorFromImage(data.quick_picks[0].thumbnail);
    }
    (data.quick_picks || []).slice(0, 2).forEach((qp) => {
      if (qp?.video_id) api.prefetchTrack(qp.video_id, quality).catch(() => {});
    });

    const quickItems = [
      { type: "liked", title: "Liked Songs", thumb: "", tracks: state.likedTracks },
      ...data.quick_picks.slice(0, 5).map((t) => ({ type: "track", title: t.title, thumb: upgradeThumb(t.thumbnail), track: t })),
    ];

    const quickHtml = quickItems
      .map((q) => {
        if (q.type === "liked") {
          return `
            <div class="quick-card" data-go-route="liked">
              <div class="lib-thumb liked-grad" style="width:60px;height:60px;border-radius:0;">♥</div>
              <div class="quick-card-title">Liked Songs</div>
              <button class="quick-play-fab" data-play-liked="1">${playIconSvg(16)}</button>
            </div>
          `;
        }
        return `
          <div class="quick-card" data-play-single="${esc(JSON.stringify(q.track))}">
            <img src="${esc(q.thumb)}" data-vid="${esc(q.track?.video_id || "")}" alt="" />
            <div class="quick-card-title">${esc(q.title)}</div>
            <button class="quick-play-fab">${playIconSvg(16)}</button>
          </div>
        `;
      })
      .join("");

    const recentHtml =
      data.recently_played?.length && (state.homeFilter === "all" || state.homeFilter === "music")
        ? `
          <div class="section-header">
            <h2 class="section-title">Recently Played</h2>
          </div>
          <div class="card-grid">${data.recently_played.slice(0, 6).map((t) => renderMediaCard(t)).join("")}</div>
        `
        : "";

    const madeForYouHtml =
      data.made_for_you?.length && (state.homeFilter === "all" || state.homeFilter === "music")
        ? `
          <div class="section-header">
            <h2 class="section-title">Made For ${esc(state.profile.display_name)}</h2>
            <span class="section-link" style="cursor:pointer;" data-play-list="${esc(JSON.stringify(data.made_for_you))}">Play Mix</span>
          </div>
          <div class="card-grid">${data.made_for_you.slice(0, 6).map((t) => renderMediaCard(t)).join("")}</div>
        `
        : "";

    const chartsHtml =
      state.homeFilter === "all" || state.homeFilter === "charts"
        ? `
          <div class="section-header">
            <h2 class="section-title">Trending Now</h2>
            <button class="section-link" data-go-route="charts">Show all</button>
          </div>
          <div class="card-grid">${data.trending_tracks.slice(0, 12).map((t) => renderMediaCard(t)).join("")}</div>

          ${
            data.trending_suggestions?.length
              ? `
                <div class="section-header">
                  <h2 class="section-title">New Suggestions From Trending</h2>
                  <span class="section-link" style="cursor:pointer;" data-play-list="${esc(JSON.stringify(data.trending_suggestions))}" data-context-label="New Trending Mix">Play Mix</span>
                </div>
                <div class="card-grid">${data.trending_suggestions.slice(0, 12).map((t) => renderMediaCard(t)).join("")}</div>
              `
              : ""
          }

          <div class="section-header">
            <h2 class="section-title">Popular Artists</h2>
          </div>
          <div class="card-grid">${data.top_artists.slice(0, 6).map((a) => renderMediaCard({ kind: "artist", ...a })).join("")}</div>
        `
        : "";

    const moodsHtml =
      state.homeFilter === "all" || state.homeFilter === "moods"
        ? `
          <div class="section-header">
            <h2 class="section-title">Featured Playlists</h2>
          </div>
          <div class="card-grid">${data.featured_playlists.slice(0, 12).map((p) => renderMediaCard({ kind: "playlist", ...p })).join("")}</div>

          <div class="section-header">
            <h2 class="section-title">Moods & Genres</h2>
          </div>
          <div class="genre-grid">
            ${[...(data.moods?.["Moods & moments"] || []), ...(data.moods?.["Genres"] || [])]
              .slice(0, 12)
              .map(
                (m, i) => `
                <div class="genre-card" style="background:${GENRE_COLORS[i % GENRE_COLORS.length]}" data-open-mood="${esc(m.params)}" data-mood-title="${esc(m.title)}">
                  <h3>${esc(m.title)}</h3>
                  <div class="genre-card-deco"></div>
                </div>
              `
              )
              .join("")}
          </div>
        `
        : "";

    root.innerHTML = `
      <div class="chip-row">
        <button class="filter-pill ${state.homeFilter === "all" ? "active" : ""}" data-home-filter="all">All</button>
        <button class="filter-pill ${state.homeFilter === "music" ? "active" : ""}" data-home-filter="music">Music</button>
        <button class="filter-pill ${state.homeFilter === "charts" ? "active" : ""}" data-home-filter="charts">Top Charts</button>
        <button class="filter-pill ${state.homeFilter === "moods" ? "active" : ""}" data-home-filter="moods">Moods & Genres</button>
      </div>
      <h1 class="greeting-title">${getGreeting()}</h1>
      <div class="quick-picks-grid">${quickHtml}</div>
      ${recentHtml}
      ${madeForYouHtml}
      ${chartsHtml}
      ${moodsHtml}
    `;
  } catch (err) {
    root.innerHTML = `<div style="padding:40px;color:#f66;">Failed to load Home feed: ${esc(err.message)}</div>`;
  }
}

async function renderSearchView(root, params = {}) {
  const q = params.q !== undefined ? params.q : state.searchQuery;
  const filter = params.filter || state.searchFilter || "all";
  state.searchQuery = q;
  state.searchFilter = filter;

  const mobileSearchHeader = `
    <div class="mobile-search-bar-box">
      <svg viewBox="0 0 24 24" width="18" height="18"><path fill="currentColor" d="M10.533 1.279c-5.18 0-9.407 4.14-9.407 9.279s4.226 9.279 9.407 9.279c2.234 0 4.29-.77 5.907-2.058l4.353 4.353a1 1 0 1 0 1.414-1.414l-4.344-4.344a9.157 9.157 0 0 0 2.077-5.816c0-5.14-4.226-9.28-9.407-9.28zm-7.407 9.279c0-4.006 3.302-7.279 7.407-7.279s7.407 3.273 7.407 7.279-3.302 7.279-7.407 7.279-7.407-3.273-7.407-7.279z"/></svg>
      <input id="mobile-search-input" type="search" value="${esc(q || "")}" placeholder="Search songs, artists, albums..." autocomplete="off" />
      ${q ? `<button id="btn-mob-clear-search" class="icon-btn-subtle" style="width:24px;height:24px;">✕</button>` : ""}
    </div>
  `;

  if (!q || !q.trim()) {
    root.innerHTML = `${mobileSearchHeader}<h1 class="greeting-title">Browse all</h1><div class="genre-grid">${Array(12).fill('<div class="skeleton" style="height:112px;"></div>').join("")}</div>`;
    try {
      const moods = await api.getMoods();
      const all = [...(moods["Moods & moments"] || []), ...(moods["Genres"] || [])];
      root.innerHTML = `
        ${mobileSearchHeader}
        <h1 class="greeting-title">Browse all</h1>
        <div class="genre-grid">
          ${all
            .map(
              (m, i) => `
              <div class="genre-card" style="background:${GENRE_COLORS[i % GENRE_COLORS.length]}" data-open-mood="${esc(m.params)}" data-mood-title="${esc(m.title)}">
                <h3>${esc(m.title)}</h3>
                <div class="genre-card-deco"></div>
              </div>
            `
            )
            .join("")}
        </div>
      `;
    } catch (err) {
      root.innerHTML = `${mobileSearchHeader}<p style="color:#f66;">${esc(err.message)}</p>`;
    }
    return;
  }

  const tabs = [
    ["all", "All"],
    ["songs", "Songs"],
    ["artists", "Artists"],
    ["albums", "Albums"],
    ["playlists", "Playlists"],
    ["videos", "Music Videos"],
    ["youtube", "Raw YouTube"],
  ];

  root.innerHTML = `
    ${mobileSearchHeader}
    <div class="search-tabs">
      ${tabs.map(([id, label]) => `<button class="filter-pill ${filter === id ? "active" : ""}" data-search-tab="${id}">${label}</button>`).join("")}
    </div>
    <div class="skeleton" style="height:260px;"></div>
  `;

  try {
    const res = await api.search(q, filter, 24);
    const tabsHtml = `
      ${mobileSearchHeader}
      <div class="search-tabs">
        ${tabs.map(([id, label]) => `<button class="filter-pill ${filter === id ? "active" : ""}" data-search-tab="${id}">${label}</button>`).join("")}
      </div>
    `;

    if (filter === "songs" || filter === "videos" || filter === "youtube") {
      const tracks = filter === "videos" ? res.videos : res.songs;
      root.innerHTML = `${tabsHtml}${renderTrackTable(tracks, { contextType: "search", contextId: q, contextLabel: `SEARCH: ${q}` })}`;
      return;
    }
    if (filter === "artists") {
      root.innerHTML = `${tabsHtml}<div class="card-grid">${res.artists.map((a) => renderMediaCard(a)).join("")}</div>`;
      return;
    }
    if (filter === "albums") {
      root.innerHTML = `${tabsHtml}<div class="card-grid">${res.albums.map((a) => renderMediaCard(a)).join("")}</div>`;
      return;
    }
    if (filter === "playlists") {
      root.innerHTML = `${tabsHtml}<div class="card-grid">${res.playlists.map((p) => renderMediaCard(p)).join("")}</div>`;
      return;
    }

    // All tab
    const top = res.top_result;
    let topHtml = "";
    if (top) {
      const isArtist = top.kind === "artist";
      const isAlbum = top.kind === "album";
      const isPl = top.kind === "playlist";
      const actionAttr = isArtist
        ? `data-open-artist="${esc(top.artist_id)}"`
        : isAlbum
        ? `data-open-album="${esc(top.album_id)}"`
        : isPl
        ? `data-open-ytpl="${esc(top.browse_id)}"`
        : `data-play-single="${esc(JSON.stringify(top))}"`;
      topHtml = `
        <div>
          <h2 class="section-title" style="margin-bottom:12px;">Top result</h2>
          <div class="top-result-card" ${actionAttr}>
            <div>
              <img class="${isArtist ? "round" : ""}" src="${esc(upgradeThumb(top.thumbnail || ""))}" data-vid="${esc(top.video_id || "")}" alt="" />
              <div class="top-result-title">${esc(top.title || top.name)}</div>
              <div style="color:var(--text-subdued); margin-bottom:10px;">${esc(top.artist || top.author || "")}</div>
            </div>
            <div><span class="top-result-badge">${esc((top.kind || "Song").toUpperCase())}</span></div>
          </div>
        </div>
      `;
    }

    root.innerHTML = `
      ${tabsHtml}
      <div class="search-top-layout">
        ${topHtml}
        <div>
          <h2 class="section-title" style="margin-bottom:12px;">Songs</h2>
          ${renderTrackTable(res.songs.slice(0, 5), { showAlbum: false, showIndex: false, contextType: "search", contextId: q, contextLabel: `SEARCH: ${q}` })}
        </div>
      </div>
      ${
        res.artists.length
          ? `<div class="section-header"><h2 class="section-title">Artists</h2></div><div class="card-grid">${res.artists.slice(0, 6).map((a) => renderMediaCard(a)).join("")}</div>`
          : ""
      }
      ${
        res.albums.length
          ? `<div class="section-header"><h2 class="section-title">Albums</h2></div><div class="card-grid">${res.albums.slice(0, 6).map((a) => renderMediaCard(a)).join("")}</div>`
          : ""
      }
      ${
        res.playlists.length
          ? `<div class="section-header"><h2 class="section-title">Playlists</h2></div><div class="card-grid">${res.playlists.slice(0, 6).map((p) => renderMediaCard(p)).join("")}</div>`
          : ""
      }
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">Search error: ${esc(err.message)}</p>`;
  }
}

async function renderUserPlaylistView(root, playlistId) {
  root.innerHTML = `<div class="skeleton" style="height:220px;margin-bottom:20px;"></div><div class="skeleton" style="height:300px;"></div>`;
  try {
    const pl = await api.getPlaylist(playlistId);
    setAmbientColorFromImage(pl.cover_url);
    const totalDur = formatTime(pl.total_duration_sec || 0);

    // Fetch recommended tracks based on playlist tracks
    let recs = [];
    if (pl.tracks.length > 0) {
      const r = await api.getRadio(pl.tracks[0].video_id, 10).catch(() => ({ tracks: [] }));
      const existing = new Set(pl.tracks.map((t) => t.video_id));
      recs = (r.tracks || []).filter((t) => !existing.has(t.video_id)).slice(0, 6);
    }

    root.innerHTML = `
      <div class="entity-hero">
        <div class="entity-cover">
          ${
            pl.cover_url
              ? `<img src="${esc(upgradeThumb(pl.cover_url))}" alt="${esc(pl.title)}" />`
              : `<svg viewBox="0 0 24 24" width="64" height="64" color="#727272"><path fill="currentColor" d="M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z"/></svg>`
          }
        </div>
        <div class="entity-meta">
          <div class="entity-type-label">${pl.is_public ? "Public Playlist" : "Private Playlist"}${pl.folder_name ? ` • Folder: ${esc(pl.folder_name)}` : ""}</div>
          <h1 class="entity-title">${esc(pl.title)}</h1>
          ${pl.description ? `<p class="entity-desc">${esc(pl.description)}</p>` : ""}
          <div class="entity-stats">
            <strong>${esc(state.profile.display_name)}</strong>
            <span class="dot">${pl.track_count} songs</span>
            ${pl.total_duration_sec ? `<span class="dot">${totalDur}</span>` : ""}
          </div>
        </div>
      </div>

      <div class="action-bar">
        <button class="btn-play-primary" data-play-list="${esc(JSON.stringify(pl.tracks))}" data-context-label="${esc(pl.title)}">${playIconSvg(24)}</button>
        <button class="btn-outline-pill" data-edit-playlist="${esc(pl.id)}">Edit details</button>
        <button class="btn-outline-pill ${pl.is_pinned ? "active" : ""}" data-pin-playlist="${esc(pl.id)}" data-pinned="${pl.is_pinned}">${pl.is_pinned ? "Pinned" : "Pin"}</button>
        <button class="btn-outline-pill" data-download-all="${esc(JSON.stringify(pl.tracks))}">Download All</button>
        <button class="btn-outline-pill" data-export-playlist="${esc(pl.id)}">Export JSON</button>
        <button class="btn-outline-pill" style="border-color:#e22134;color:#ff6b78;" data-delete-playlist="${esc(pl.id)}">Delete</button>
      </div>

      <div class="track-table-tools">
        <input class="inline-filter-input" id="inline-track-filter" type="text" placeholder="Filter in playlist..." />
        <span style="font-size:12px;color:var(--text-subdued);">Tip: Drag rows to reorder</span>
      </div>

      <div id="filtered-table-wrap">
        ${renderTrackTable(pl.tracks, {
          draggable: true,
          playlistId: pl.id,
          contextType: "playlist",
          contextId: pl.id,
          contextLabel: pl.title,
        })}
      </div>

      ${
        recs.length
          ? `
            <div class="section-header" style="margin-top:36px;">
              <div>
                <h2 class="section-title">Recommended</h2>
                <p style="font-size:13px;color:var(--text-subdued);">Based on what's in this playlist</p>
              </div>
            </div>
            <div class="card-grid" style="grid-template-columns:1fr; gap:6px;">
              ${recs
                .map(
                  (t) => `
                  <div class="queue-item" style="background:rgba(255,255,255,0.03);padding:8px 12px;">
                    <img src="${esc(upgradeThumb(t.thumbnail))}" alt="" />
                    <div class="queue-item-meta" data-play-single="${esc(JSON.stringify(t))}">
                      <div class="queue-item-title">${esc(t.title)}</div>
                      <div class="queue-item-sub">${esc(t.artist)}</div>
                    </div>
                    <button class="btn-outline-pill" data-quick-add-pl="${esc(pl.id)}" data-track-json="${esc(JSON.stringify(t))}">Add</button>
                  </div>
                `
                )
                .join("")}
            </div>
          `
          : ""
      }
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">${esc(err.message)}</p>`;
  }
}

function renderLikedView(root) {
  document.documentElement.style.setProperty("--ambient-rgb", "80, 56, 160");
  const tracks = state.likedTracks;
  root.innerHTML = `
    <div class="entity-hero">
      <div class="entity-cover liked-grad" style="font-size:72px;">♥</div>
      <div class="entity-meta">
        <div class="entity-type-label">Playlist</div>
        <h1 class="entity-title">Liked Songs</h1>
        <div class="entity-stats">
          <strong>${esc(state.profile.display_name)}</strong>
          <span class="dot">${tracks.length} songs</span>
        </div>
      </div>
    </div>
    <div class="action-bar">
      <button class="btn-play-primary" data-play-list="${esc(JSON.stringify(tracks))}" data-context-label="Liked Songs">${playIconSvg(24)}</button>
      <button class="btn-outline-pill" data-download-all="${esc(JSON.stringify(tracks))}">Download All</button>
    </div>
    <div class="track-table-tools">
      <input class="inline-filter-input" id="inline-track-filter" type="text" placeholder="Filter liked songs..." />
    </div>
    <div id="filtered-table-wrap">
      ${renderTrackTable(tracks, { contextType: "liked", contextId: "liked", contextLabel: "Liked Songs" })}
    </div>
  `;
}

async function renderYtPlaylistView(root, browseId) {
  root.innerHTML = `<div class="skeleton" style="height:220px;margin-bottom:20px;"></div><div class="skeleton" style="height:300px;"></div>`;
  try {
    const pl = await api.getYtPlaylist(browseId);
    setAmbientColorFromImage(pl.thumbnail);
    const isSaved = state.savedPlaylists.some((p) => p.browse_id === pl.browse_id);

    root.innerHTML = `
      <div class="entity-hero">
        <div class="entity-cover"><img src="${esc(upgradeThumb(pl.thumbnail))}" alt="" /></div>
        <div class="entity-meta">
          <div class="entity-type-label">YouTube Music Playlist</div>
          <h1 class="entity-title">${esc(pl.title)}</h1>
          ${pl.description ? `<p class="entity-desc">${esc(pl.description)}</p>` : ""}
          <div class="entity-stats">
            <strong>${esc(pl.author)}</strong>
            <span class="dot">${pl.tracks.length} songs</span>
            ${pl.duration ? `<span class="dot">${esc(pl.duration)}</span>` : ""}
          </div>
        </div>
      </div>
      <div class="action-bar">
        <button class="btn-play-primary" data-play-list="${esc(JSON.stringify(pl.tracks))}" data-context-label="${esc(pl.title)}">${playIconSvg(24)}</button>
        <button class="btn-outline-pill ${isSaved ? "active" : ""}" data-toggle-save-ytpl="${esc(JSON.stringify({ browse_id: pl.browse_id, title: pl.title, author: pl.author, thumbnail: pl.thumbnail, track_count: String(pl.tracks.length) }))}">
          ${isSaved ? "Saved in Library ✓" : "+ Save to Library"}
        </button>
        <button class="btn-outline-pill" data-download-all="${esc(JSON.stringify(pl.tracks.slice(0, 15)))}">Download Offline</button>
      </div>
      <div class="track-table-tools">
        <input class="inline-filter-input" id="inline-track-filter" type="text" placeholder="Filter tracks..." />
      </div>
      <div id="filtered-table-wrap">
        ${renderTrackTable(pl.tracks, { contextType: "yt-playlist", contextId: pl.browse_id, contextLabel: pl.title })}
      </div>
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">Failed to load playlist: ${esc(err.message)}</p>`;
  }
}

async function renderAlbumView(root, albumId) {
  root.innerHTML = `<div class="skeleton" style="height:220px;margin-bottom:20px;"></div><div class="skeleton" style="height:280px;"></div>`;
  try {
    const alb = await api.getAlbum(albumId);
    setAmbientColorFromImage(alb.thumbnail);
    const isSaved = state.savedAlbums.some((a) => a.album_id === alb.album_id);

    root.innerHTML = `
      <div class="entity-hero">
        <div class="entity-cover"><img src="${esc(upgradeThumb(alb.thumbnail))}" alt="" /></div>
        <div class="entity-meta">
          <div class="entity-type-label">${esc(alb.type || "Album")}</div>
          <h1 class="entity-title">${esc(alb.title)}</h1>
          ${alb.description ? `<p class="entity-desc">${esc(alb.description)}</p>` : ""}
          <div class="entity-stats">
            <strong class="row-link" style="cursor:pointer;" ${alb.artist_id ? `data-open-artist="${esc(alb.artist_id)}"` : ""}>${esc(alb.artist)}</strong>
            ${alb.year ? `<span class="dot">${esc(alb.year)}</span>` : ""}
            <span class="dot">${alb.tracks.length} songs</span>
            ${alb.duration ? `<span class="dot">${esc(alb.duration)}</span>` : ""}
          </div>
        </div>
      </div>
      <div class="action-bar">
        <button class="btn-play-primary" data-play-list="${esc(JSON.stringify(alb.tracks))}" data-context-label="${esc(alb.title)}">${playIconSvg(24)}</button>
        <button class="btn-outline-pill ${isSaved ? "active" : ""}" data-toggle-save-album="${esc(JSON.stringify({ album_id: alb.album_id, title: alb.title, artist: alb.artist, artist_id: alb.artist_id, year: alb.year, thumbnail: alb.thumbnail }))}">
          ${isSaved ? "Saved ✓" : "+ Save Album"}
        </button>
        <button class="btn-outline-pill" data-download-all="${esc(JSON.stringify(alb.tracks))}">Download Album</button>
      </div>
      ${renderTrackTable(alb.tracks, { showAlbum: false, contextType: "album", contextId: alb.album_id, contextLabel: alb.title })}
      ${
        alb.related_albums?.length
          ? `<div class="section-header"><h2 class="section-title">More like this</h2></div><div class="card-grid">${alb.related_albums.slice(0, 6).map((a) => renderMediaCard(a)).join("")}</div>`
          : ""
      }
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">Failed to load album: ${esc(err.message)}</p>`;
  }
}

async function renderArtistView(root, artistId) {
  root.innerHTML = `<div class="skeleton" style="height:240px;margin-bottom:20px;"></div><div class="skeleton" style="height:280px;"></div>`;
  try {
    const art = await api.getArtist(artistId);
    setAmbientColorFromImage(art.thumbnail);
    const isFollowed = state.followedArtists.some((a) => a.artist_id === art.artist_id);

    root.innerHTML = `
      <div class="entity-hero">
        <div class="entity-cover round"><img src="${esc(upgradeThumb(art.thumbnail))}" alt="" /></div>
        <div class="entity-meta">
          <div class="entity-type-label"><span class="verified-badge">✔ Verified Artist</span></div>
          <h1 class="entity-title">${esc(art.name)}</h1>
          <div class="entity-stats">
            ${art.monthly_listeners ? `<span>${esc(art.monthly_listeners)} monthly listeners</span>` : ""}
            ${art.subscribers ? `<span class="dot">${esc(art.subscribers)} subscribers</span>` : ""}
          </div>
          ${art.description ? `<p class="entity-desc" style="margin-top:8px;">${esc(art.description.slice(0, 220))}${art.description.length > 220 ? "..." : ""}</p>` : ""}
        </div>
      </div>

      <div class="action-bar">
        <button class="btn-play-primary" data-play-list="${esc(JSON.stringify(art.top_songs))}" data-context-label="${esc(art.name)}">${playIconSvg(24)}</button>
        <button class="btn-outline-pill ${isFollowed ? "active" : ""}" data-toggle-follow-artist="${esc(JSON.stringify({ artist_id: art.artist_id, name: art.name, thumbnail: art.thumbnail, subscribers: art.subscribers }))}">
          ${isFollowed ? "Following" : "Follow"}
        </button>
        ${
          art.top_songs?.[0]
            ? `<button class="btn-outline-pill" data-start-radio="${esc(art.top_songs[0].video_id)}" data-radio-title="${esc(art.name)} Radio">Start Artist Radio</button>`
            : ""
        }
      </div>

      <div class="section-header"><h2 class="section-title">Popular</h2></div>
      ${renderTrackTable(art.top_songs.slice(0, 10), { contextType: "artist", contextId: art.artist_id, contextLabel: art.name })}

      ${
        art.albums.length
          ? `<div class="section-header"><h2 class="section-title">Albums</h2></div><div class="card-grid">${art.albums.map((a) => renderMediaCard(a)).join("")}</div>`
          : ""
      }
      ${
        art.singles.length
          ? `<div class="section-header"><h2 class="section-title">Singles & EPs</h2></div><div class="card-grid">${art.singles.slice(0, 12).map((a) => renderMediaCard(a)).join("")}</div>`
          : ""
      }
      ${
        art.related_artists.length
          ? `<div class="section-header"><h2 class="section-title">Fans also like</h2></div><div class="card-grid">${art.related_artists.slice(0, 6).map((a) => renderMediaCard(a)).join("")}</div>`
          : ""
      }
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">Failed to load artist: ${esc(err.message)}</p>`;
  }
}

async function renderMoodView(root, params) {
  root.innerHTML = `<h1 class="greeting-title">${esc(params.title || "Mood")}</h1><div class="card-grid">${Array(8).fill('<div class="skeleton" style="height:220px;"></div>').join("")}</div>`;
  try {
    const data = await api.getMoodPlaylists(params.params);
    root.innerHTML = `
      <h1 class="greeting-title">${esc(params.title || "Mood Playlists")}</h1>
      <div class="card-grid">${(data.playlists || []).map((p) => renderMediaCard(p)).join("")}</div>
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">${esc(err.message)}</p>`;
  }
}

async function renderChartsView(root, params) {
  const country = params.country || state.profile.settings?.country || "IN";
  root.innerHTML = `<h1 class="greeting-title">Top Charts</h1><div class="skeleton" style="height:360px;"></div>`;
  try {
    const data = await api.getCharts(country);
    const countries = data.countries || ["US", "GB", "IN", "JP", "BR", "DE", "FR", "CA", "AU", "KR", "ZZ"];
    root.innerHTML = `
      <div class="section-header" style="margin-top:0;">
        <h1 class="greeting-title" style="margin:0;">Top Charts (${esc(country)})</h1>
        <select id="charts-country-select" class="lib-sort-select" style="background:#282828;padding:8px 14px;border-radius:999px;color:#fff;">
          ${countries.map((c) => `<option value="${esc(c)}" ${c === country ? "selected" : ""}>${esc(c === "ZZ" ? "Global" : c)}</option>`).join("")}
        </select>
      </div>
      <div class="section-header"><h2 class="section-title">Top Songs</h2></div>
      ${renderTrackTable(data.tracks, { contextType: "charts", contextId: country, contextLabel: `Top Charts (${country})` })}
      <div class="section-header"><h2 class="section-title">Top Artists</h2></div>
      <div class="card-grid">${data.artists.slice(0, 12).map((a) => renderMediaCard(a)).join("")}</div>
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">${esc(err.message)}</p>`;
  }
}

export function renderLyricsView(root) {
  if (!state.currentTrack) {
    root.innerHTML = `<div class="lyrics-view"><h2>No track is currently playing.</h2></div>`;
    return;
  }
  const lyr = state.lyrics;
  if (!lyr) {
    root.innerHTML = `<div class="lyrics-view"><h2>Fetching synced lyrics for ${esc(state.currentTrack.title)}...</h2></div>`;
    return;
  }
  if (lyr.synced && lyr.lines?.length) {
    const now = state.currentTime;
    let activeIdx = -1;
    for (let i = 0; i < lyr.lines.length; i++) {
      if (lyr.lines[i].time <= now + 0.15) activeIdx = i;
      else break;
    }
    root.innerHTML = `
      <div class="lyrics-view">
        <div style="margin-bottom:20px;color:var(--text-subdued);font-size:13px;">
          ${esc(state.currentTrack.title)} — ${esc(state.currentTrack.artist)} • Click any line to seek
        </div>
        <div id="lyrics-lines-wrap">
          ${lyr.lines
            .map(
              (line, i) => `
              <div class="lyrics-line ${i === activeIdx ? "active" : i < activeIdx ? "passed" : ""}" data-seek-time="${line.time}">
                ${esc(line.text || "♪")}
              </div>
            `
            )
            .join("")}
        </div>
      </div>
    `;
    const activeEl = root.querySelector(".lyrics-line.active");
    if (activeEl) activeEl.scrollIntoView({ block: "center", behavior: "smooth" });
    return;
  }

  root.innerHTML = `
    <div class="lyrics-view">
      <div style="margin-bottom:20px;color:var(--text-subdued);font-size:13px;">
        ${esc(state.currentTrack.title)} — ${esc(state.currentTrack.artist)} (${esc(lyr.source || "Lyrics")})
      </div>
      ${
        lyr.plain
          ? `<div style="font-size:24px;font-weight:700;line-height:1.65;white-space:pre-line;">${esc(lyr.plain)}</div>`
          : `<h2>Looks like we don't have lyrics for this track yet.</h2>`
      }
    </div>
  `;
}

async function renderDownloadsView(root) {
  const dls = state.downloads;
  const totalBytes = dls.reduce((acc, d) => acc + (d.file_size || 0), 0);
  const mb = (totalBytes / (1024 * 1024)).toFixed(1);
  root.innerHTML = `
    <div class="entity-hero">
      <div class="entity-cover downloads-grad" style="font-size:64px;">⬇</div>
      <div class="entity-meta">
        <div class="entity-type-label">Offline Storage</div>
        <h1 class="entity-title">Downloaded Music</h1>
        <div class="entity-stats">
          <span>${dls.length} tracks cached locally</span>
          <span class="dot">${mb} MB used</span>
        </div>
      </div>
    </div>
    <div class="action-bar">
      <button class="btn-play-primary" data-play-list="${esc(JSON.stringify(dls))}" data-context-label="Offline Downloads">${playIconSvg(24)}</button>
    </div>
    ${renderTrackTable(dls, { contextType: "downloads", contextId: "offline", contextLabel: "Offline Downloads" })}
  `;
}

async function renderStatsView(root) {
  root.innerHTML = `<h1 class="greeting-title">Your Listening Stats</h1><div class="skeleton" style="height:300px;"></div>`;
  try {
    const stats = await api.getStats();
    root.innerHTML = `
      <h1 class="greeting-title">Your Spotify Wrapped & Stats</h1>
      <div class="stats-hero-grid">
        <div class="stat-card">
          <div class="stat-value">${stats.total_plays}</div>
          <div class="stat-label">Total Tracks Streamed</div>
        </div>
        <div class="stat-card">
          <div class="stat-value">${stats.total_minutes}</div>
          <div class="stat-label">Minutes Listened</div>
        </div>
        <div class="stat-card">
          <div class="stat-value">${state.likedTracks.length}</div>
          <div class="stat-label">Liked Songs</div>
        </div>
        <div class="stat-card">
          <div class="stat-value">${state.playlists.length}</div>
          <div class="stat-label">Custom Playlists</div>
        </div>
      </div>

      ${
        stats.top_artists.length
          ? `<div class="section-header"><h2 class="section-title">Your Top Artists</h2></div>
             <div class="card-grid">${stats.top_artists.map((a) => renderMediaCard({ kind: "artist", artist_id: a.artist_id, name: a.artist, thumbnail: a.thumbnail, subscribers: `${a.play_count} plays` })).join("")}</div>`
          : ""
      }

      <div class="section-header"><h2 class="section-title">Your Top Tracks</h2></div>
      ${renderTrackTable(stats.top_tracks, { contextType: "stats", contextId: "top", contextLabel: "Top Tracks" })}
    `;
  } catch (err) {
    root.innerHTML = `<p style="color:#f66;">${esc(err.message)}</p>`;
  }
}

export function renderRightPanel() {
  const container = document.getElementById("right-panel-body");
  if (!container) return;

  if (state.rightTab === "queue") {
    const cur = state.currentTrack;
    const userQ = state.userQueue;
    const ctxQ = state.contextQueue.slice(state.contextIndex + 1, state.contextIndex + 25);

    container.innerHTML = `
      <h3 style="font-size:16px;font-weight:800;">Queue</h3>
      <div class="queue-section-title"><span>Now playing</span></div>
      ${
        cur
          ? `<div class="queue-item" style="background:rgba(29,185,84,0.12);">
              <img src="${esc(upgradeThumb(cur.thumbnail))}" alt="" />
              <div class="queue-item-meta">
                <div class="queue-item-title" style="color:var(--spotify-green-bright);">${esc(cur.title)}</div>
                <div class="queue-item-sub">${esc(cur.artist)}</div>
              </div>
            </div>`
          : `<p style="color:var(--text-subdued);font-size:13px;">Nothing playing</p>`
      }
      ${
        userQ.length
          ? `<div class="queue-section-title"><span>Next in queue</span><button class="section-link" id="btn-clear-user-queue">Clear</button></div>
             ${userQ
               .map(
                 (t, i) => `
               <div class="queue-item" data-play-user-q="${i}">
                 <img src="${esc(upgradeThumb(t.thumbnail))}" alt="" />
                 <div class="queue-item-meta">
                   <div class="queue-item-title">${esc(t.title)}</div>
                   <div class="queue-item-sub">${esc(t.artist)}</div>
                 </div>
                 <button class="icon-btn-subtle" data-remove-user-q="${i}" title="Remove">✕</button>
               </div>
             `
               )
               .join("")}`
          : ""
      }
      <div class="queue-section-title"><span>Next from: ${esc(state.contextMeta.label)}</span></div>
      ${
        ctxQ.length
          ? ctxQ
              .map(
                (t, i) => `
            <div class="queue-item" data-jump-ctx="${state.contextIndex + 1 + i}">
              <img src="${esc(upgradeThumb(t.thumbnail))}" alt="" />
              <div class="queue-item-meta">
                <div class="queue-item-title">${esc(t.title)}</div>
                <div class="queue-item-sub">${esc(t.artist)}</div>
              </div>
            </div>
          `
              )
              .join("")
          : `<p style="color:var(--text-subdued);font-size:12.5px;">Autoplay Radio will seamlessly pick similar tracks when this finishes.</p>`
      }
    `;
    return;
  }

  if (state.rightTab === "devices") {
    const s = state.profile.settings || {};
    const devices = [
      "This Web Browser (YouTube Audio)",
      "Living Room Speaker (Spotify Connect)",
      "Desktop Hi-Fi DAC (Lossless Proxy)",
      "Mobile Companion",
    ];
    container.innerHTML = `
      <h3 style="font-size:16px;font-weight:800;margin-bottom:12px;">Connect & Playback</h3>
      <div class="np-info-card" style="margin-top:0;">
        <h4>Select Output Device</h4>
        ${devices
          .map(
            (d) => `
          <button class="dropdown-item" data-select-device="${esc(d)}" style="display:flex;justify-content:space-between;align-items:center;${state.activeDevice === d ? "color:var(--spotify-green-bright);font-weight:700;" : ""}">
            <span>${esc(d)}</span>
            <span>${state.activeDevice === d ? "● Active" : ""}</span>
          </button>
        `
          )
          .join("")}
      </div>

      <div class="np-info-card">
        <h4>Playback Speed (${Number(s.playback_speed || 1).toFixed(2)}x)</h4>
        <div class="chip-row" style="margin-bottom:0;">
          ${[0.75, 1.0, 1.25, 1.5, 2.0]
            .map(
              (spd) => `<button class="filter-pill ${Number(s.playback_speed || 1) === spd ? "active" : ""}" data-set-speed="${spd}">${spd}x</button>`
            )
            .join("")}
        </div>
      </div>

      <div class="np-info-card">
        <h4>Sleep Timer ${state.sleepTimerLabel ? `(${esc(state.sleepTimerLabel)})` : ""}</h4>
        <div class="chip-row" style="margin-bottom:0;">
          ${[
            ["off", "Off"],
            ["5", "5m"],
            ["15", "15m"],
            ["30", "30m"],
            ["60", "1h"],
            ["end", "End of track"],
          ]
            .map(([val, lbl]) => `<button class="filter-pill" data-sleep-timer="${val}">${lbl}</button>`)
            .join("")}
        </div>
      </div>
    `;
    return;
  }

  // Now Playing View
  const t = state.currentTrack;
  if (!t) {
    container.innerHTML = `
      <div style="padding:36px 12px;text-align:center;color:var(--text-subdued);">
        <p style="font-weight:700;color:#fff;margin-bottom:6px;">Now Playing View</p>
        <p style="font-size:13px;">Play any song from YouTube Music to see artwork, live audio spectrum, lyrics, and artist details.</p>
      </div>
    `;
    return;
  }

  const liked = state.likedIds.has(t.video_id);
  const downloaded = state.downloadedIds.has(t.video_id);

  container.innerHTML = `
    <div style="font-weight:700;font-size:13px;color:var(--text-subdued);margin-bottom:12px;">${esc(state.contextMeta.label)}</div>
    <div class="np-card-art">
      ${
        state.videoMode
          ? `<video id="np-video-player" src="/api/stream/${esc(t.video_id)}?video=true" autoplay muted playsinline controls style="width:100%;height:100%;object-fit:contain;background:#000;"></video>`
          : `<img src="${esc(upgradeThumb(t.thumbnail))}" alt="${esc(t.title)}" />`
      }
    </div>
    <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;">
      <div style="min-width:0;">
        <div style="font-size:18px;font-weight:800;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${esc(t.title)}</div>
        <div style="color:var(--text-subdued);font-size:13.5px;${t.artist_id ? "cursor:pointer;" : ""}" ${t.artist_id ? `data-open-artist="${esc(t.artist_id)}"` : ""}>${esc(t.artist)}</div>
      </div>
      <button class="like-circle-btn ${liked ? "liked" : ""}" data-like-track="${esc(JSON.stringify(t))}">${heartIcon(liked)}</button>
    </div>

    <canvas id="np-visualizer" class="np-visualizer-canvas" width="290" height="54"></canvas>

    <div style="display:flex;gap:8px;flex-wrap:wrap;">
      <button class="filter-pill" data-start-radio="${esc(t.video_id)}" data-radio-title="${esc(t.title)} Radio">Song Radio</button>
      <button class="filter-pill" data-download-track="${esc(JSON.stringify(t))}">${downloaded ? "Downloaded ✓" : "Download Offline"}</button>
      <button class="filter-pill" data-go-route="lyrics">Full Lyrics</button>
    </div>

    ${
      state.lyrics?.lines?.length
        ? `<div class="np-info-card">
            <h4>Lyrics Preview</h4>
            <div style="font-size:13px;color:var(--text-subdued);max-height:140px;overflow-y:auto;line-height:1.6;">
              ${state.lyrics.lines.slice(0, 8).map((l) => `<div>${esc(l.text)}</div>`).join("")}
            </div>
          </div>`
        : ""
    }
  `;
}

export function renderLibrarySidebar() {
  const list = document.getElementById("library-list");
  if (!list) return;

  const filter = state.libFilter;
  const q = state.libSearch.trim().toLowerCase();
  const sort = state.libSort;
  const route = state.navStack[state.navIndex] || {};

  const items = [];

  if (filter === "all" || filter === "playlists") {
    items.push({
      kind: "liked",
      title: "Liked Songs",
      sub: `Playlist • ${state.likedTracks.length} songs`,
      pinned: true,
      active: route.route === "liked",
      attr: `data-go-route="liked"`,
    });
  }

  if (filter === "all" || filter === "downloads") {
    items.push({
      kind: "downloads",
      title: "Offline Downloads",
      sub: `Cached • ${state.downloads.length} songs`,
      pinned: true,
      active: route.route === "downloads",
      attr: `data-go-route="downloads"`,
    });
  }

  if (filter === "all" || filter === "playlists") {
    for (const pl of state.playlists) {
      items.push({
        kind: "playlist",
        title: pl.title,
        sub: `Playlist${pl.folder_name ? " • " + pl.folder_name : ""} • ${pl.track_count} songs`,
        thumb: pl.cover_url,
        pinned: pl.is_pinned,
        updated: pl.updated_at || 0,
        active: route.route === "playlist" && route.params?.id === pl.id,
        attr: `data-open-playlist="${esc(pl.id)}"`,
      });
    }
    for (const sp of state.savedPlaylists) {
      items.push({
        kind: "yt-playlist",
        title: sp.title,
        sub: `Saved Playlist • ${sp.author}`,
        thumb: sp.thumbnail,
        pinned: sp.is_pinned,
        updated: sp.saved_at || 0,
        active: route.route === "yt-playlist" && route.params?.id === sp.browse_id,
        attr: `data-open-ytpl="${esc(sp.browse_id)}"`,
      });
    }
  }

  if (filter === "all" || filter === "artists") {
    for (const ar of state.followedArtists) {
      items.push({
        kind: "artist",
        title: ar.name,
        sub: "Artist",
        thumb: ar.thumbnail,
        round: true,
        updated: ar.followed_at || 0,
        active: route.route === "artist" && route.params?.id === ar.artist_id,
        attr: `data-open-artist="${esc(ar.artist_id)}"`,
      });
    }
  }

  if (filter === "all" || filter === "albums") {
    for (const al of state.savedAlbums) {
      items.push({
        kind: "album",
        title: al.title,
        sub: `Album • ${al.artist}`,
        thumb: al.thumbnail,
        updated: al.saved_at || 0,
        active: route.route === "album" && route.params?.id === al.album_id,
        attr: `data-open-album="${esc(al.album_id)}"`,
      });
    }
  }

  let filtered = items.filter((it) => !q || it.title.toLowerCase().includes(q) || it.sub.toLowerCase().includes(q));
  if (sort === "alpha") {
    filtered.sort((a, b) => (b.pinned ? 1 : 0) - (a.pinned ? 1 : 0) || a.title.localeCompare(b.title));
  }

  list.innerHTML = filtered
    .map((it) => {
      let thumbHtml = "";
      if (it.kind === "liked") {
        thumbHtml = `<div class="lib-thumb liked-grad">♥</div>`;
      } else if (it.kind === "downloads") {
        thumbHtml = `<div class="lib-thumb downloads-grad">⬇</div>`;
      } else if (it.thumb) {
        thumbHtml = `<div class="lib-thumb ${it.round ? "round" : ""}"><img src="${esc(upgradeThumb(it.thumb))}" alt="" loading="lazy" /></div>`;
      } else {
        thumbHtml = `<div class="lib-thumb">♪</div>`;
      }
      return `
        <div class="lib-item ${it.active ? "active" : ""}" ${it.attr} title="${esc(it.title)}">
          ${thumbHtml}
          <div class="lib-info">
            <div class="lib-title">${esc(it.title)}</div>
            <div class="lib-sub">${it.pinned ? `<span class="pin-dot">📌</span>` : ""}<span>${esc(it.sub)}</span></div>
          </div>
        </div>
      `;
    })
    .join("");
}

export function openEqualizerModal() {
  const s = state.profile.settings || {};
  const bands = s.eq_bands || Array(10).fill(0);
  const backdrop = document.getElementById("modal-backdrop");
  const card = document.getElementById("modal-card");

  card.innerHTML = `
    <div class="modal-header">
      <h2>Audio Quality, Crossfade & Equalizer</h2>
      <button id="btn-close-modal" class="icon-btn-subtle">✕</button>
    </div>

    <div class="form-field">
      <label>YouTube Audio Extraction Quality</label>
      <select id="eq-audio-quality">
        <option value="high" ${s.audio_quality === "high" ? "selected" : ""}>Very High (Best M4A / Opus)</option>
        <option value="medium" ${s.audio_quality === "medium" ? "selected" : ""}>Normal (128 kbps)</option>
        <option value="low" ${s.audio_quality === "low" ? "selected" : ""}>Data Saver</option>
      </select>
    </div>

    <div class="form-field">
      <label>Crossfade Songs: <strong id="cf-val-label">${s.crossfade_seconds || 0}s</strong></label>
      <input id="eq-crossfade" type="range" min="0" max="12" step="1" value="${s.crossfade_seconds || 0}" style="width:100%;accent-color:var(--spotify-green);" />
    </div>

    <div style="display:flex;gap:16px;margin-bottom:16px;flex-wrap:wrap;">
      <label style="display:flex;align-items:center;gap:8px;cursor:pointer;">
        <input type="checkbox" id="eq-autoplay" ${s.autoplay !== false ? "checked" : ""} /> Autoplay Radio
      </label>
      <label style="display:flex;align-items:center;gap:8px;cursor:pointer;">
        <input type="checkbox" id="eq-normalize" ${s.normalize_volume !== false ? "checked" : ""} /> Normalize Volume
      </label>
      <label style="display:flex;align-items:center;gap:8px;cursor:pointer;">
        <input type="checkbox" id="eq-enabled" ${s.eq_enabled ? "checked" : ""} /> Enable 10-Band Equalizer
      </label>
    </div>

    <div class="form-field">
      <label>Equalizer Preset</label>
      <select id="eq-preset-select">
        ${Object.keys(EQ_PRESETS)
          .map((p) => `<option value="${esc(p)}" ${s.eq_preset === p ? "selected" : ""}>${esc(p)}</option>`)
          .join("")}
        <option value="Custom" ${s.eq_preset === "Custom" ? "selected" : ""}>Custom</option>
      </select>
    </div>

    <div class="eq-sliders-grid">
      ${EQ_FREQUENCIES.map((freq, idx) => {
        const lbl = freq >= 1000 ? `${freq / 1000}k` : `${freq}`;
        return `
          <div class="eq-band-col">
            <span class="eq-band-db" id="eq-db-${idx}">${bands[idx] > 0 ? "+" : ""}${bands[idx]}dB</span>
            <input type="range" min="-12" max="12" step="1" value="${bands[idx]}" data-eq-band="${idx}" />
            <span class="eq-band-label">${lbl}</span>
          </div>
        `;
      }).join("")}
    </div>

    <div style="display:flex;justify-content:flex-end;gap:10px;">
      <button id="btn-save-audio-settings" class="btn-green-pill">Save Settings</button>
    </div>
  `;

  backdrop.classList.remove("hidden");

  const persistAudioSettings = async (patch) => {
    state.profile.settings = { ...state.profile.settings, ...patch };
    audioEngine.applySettings();
    await api.updateProfile({ settings: state.profile.settings }).catch(() => {});
  };

  card.querySelector("#btn-close-modal").onclick = () => backdrop.classList.add("hidden");
  card.querySelector("#eq-crossfade").oninput = (e) => {
    card.querySelector("#cf-val-label").textContent = `${e.target.value}s`;
    persistAudioSettings({ crossfade_seconds: Number(e.target.value) });
  };
  card.querySelector("#eq-enabled").onchange = (e) => {
    persistAudioSettings({ eq_enabled: e.target.checked });
  };
  card.querySelector("#eq-normalize").onchange = (e) => {
    persistAudioSettings({ normalize_volume: e.target.checked });
  };
  card.querySelector("#eq-autoplay").onchange = (e) => {
    persistAudioSettings({ autoplay: e.target.checked });
  };
  card.querySelector("#eq-audio-quality").onchange = (e) => {
    persistAudioSettings({ audio_quality: e.target.value });
  };

  card.querySelector("#eq-preset-select").onchange = (e) => {
    const preset = e.target.value;
    if (EQ_PRESETS[preset]) {
      const vals = [...EQ_PRESETS[preset]];
      vals.forEach((v, idx) => {
        const slider = card.querySelector(`[data-eq-band="${idx}"]`);
        const lbl = card.querySelector(`#eq-db-${idx}`);
        if (slider) slider.value = v;
        if (lbl) lbl.textContent = `${v > 0 ? "+" : ""}${v}dB`;
      });
      persistAudioSettings({ eq_enabled: true, eq_preset: preset, eq_bands: vals });
      card.querySelector("#eq-enabled").checked = true;
    }
  };

  card.querySelectorAll("[data-eq-band]").forEach((slider) => {
    slider.oninput = (e) => {
      const idx = Number(e.target.dataset.eqBand);
      const v = Number(e.target.value);
      card.querySelector(`#eq-db-${idx}`).textContent = `${v > 0 ? "+" : ""}${v}dB`;
      const newBands = [...(state.profile.settings.eq_bands || Array(10).fill(0))];
      newBands[idx] = v;
      card.querySelector("#eq-preset-select").value = "Custom";
      persistAudioSettings({ eq_enabled: true, eq_preset: "Custom", eq_bands: newBands });
      card.querySelector("#eq-enabled").checked = true;
    };
  });

  card.querySelector("#btn-save-audio-settings").onclick = () => {
    showToast("Audio settings saved", "success");
    backdrop.classList.add("hidden");
  };
}
