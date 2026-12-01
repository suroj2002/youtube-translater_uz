(() => {
  "use strict";

  const LS_SERVER = "uad_server_url";
  const LS_KEY = "uad_access_key";
  const LS_DEVICE = "uad_device_id";
  const LS_VOICE = "uad_voice";
  const LS_ORIG_VOL = "uad_orig_vol";
  const LS_ENABLED = "uad_translate_enabled";
  const LS_WATCH_HIST = "uad_watch_history";

  function generateUUID() {
    if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
      return crypto.randomUUID();
    }
    const bytes = new Uint8Array(16);
    if (typeof crypto !== "undefined" && typeof crypto.getRandomValues === "function") {
      crypto.getRandomValues(bytes);
    } else {
      for (let i = 0; i < 16; i++) bytes[i] = Math.floor(Math.random() * 256);
    }
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  }

  function getOrCreateDeviceId() {
    let id = localStorage.getItem(LS_DEVICE);
    if (!id) {
      id = generateUUID();
      localStorage.setItem(LS_DEVICE, id);
    }
    return id;
  }

  function defaultServerUrl() {
    const saved = (localStorage.getItem(LS_SERVER) || "").trim();
    if (saved) return saved.replace(/\/+$/, "");
    if (location.protocol.startsWith("http")) return location.origin.replace(/\/+$/, "");
    return "http://127.0.0.1:8000";
  }

  const state = {
    serverUrl: defaultServerUrl(),
    accessKey: (localStorage.getItem(LS_KEY) || "ADMIN-2026").trim(),
    deviceId: getOrCreateDeviceId(),
    voice: localStorage.getItem(LS_VOICE) || "madina",
    origVol: parseInt(localStorage.getItem(LS_ORIG_VOL) || "10", 10),
    translateEnabled: localStorage.getItem(LS_ENABLED) !== "false",
    authenticated: false,

    // Strict per-video session isolation (prevents Video 1 audio from EVER bleeding into Video 2)
    sessionId: 0,
    abortController: null,
    initPromise: null,
    videoIsAlreadyUzbek: false,

    feedItems: [],
    activeVideoUrl: "",
    activeVideoId: "",
    activeTitle: "",

    mode: "video", // "video" | "podcast"
    media: null,
    currentChunkIdx: -1,
    currentTranscript: [],
    loadingChunk: false,
    prefetchedNextIdx: -1,
    chunkPromises: new Map(), // `${mediaId}:${idx}:${voice}` -> Promise

    ytPlayer: null,
    ytReady: false,
    ignoreYtEventsUntil: 0,
    exportTimer: null,
  };

  const el = {
    homeLogoBtn: document.getElementById("homeLogoBtn"),
    searchForm: document.getElementById("searchForm"),
    searchInput: document.getElementById("searchInput"),
    pasteLinkBtn: document.getElementById("pasteLinkBtn"),
    installBtn: document.getElementById("installBtn"),
    openUploadBtn: document.getElementById("openUploadBtn"),
    openHistoryBtn: document.getElementById("openHistoryBtn"),
    openSettingsBtn: document.getElementById("openSettingsBtn"),
    quotaShortLabel: document.getElementById("quotaShortLabel"),
    chipsBar: document.getElementById("chipsBar"),
    chips: Array.from(document.querySelectorAll(".chip")),
    toastBox: document.getElementById("toastBox"),

    feedView: document.getElementById("feedView"),
    feedStatus: document.getElementById("feedStatus"),
    feedGrid: document.getElementById("feedGrid"),

    watchView: document.getElementById("watchView"),
    audioOnlyStage: document.getElementById("audioOnlyStage"),
    audioStageTitle: document.getElementById("audioStageTitle"),
    audioStageStatus: document.getElementById("audioStageStatus"),
    audioStagePlayBtn: document.getElementById("audioStagePlayBtn"),
    subtitleOverlay: document.getElementById("subtitleOverlay"),
    watchTitle: document.getElementById("watchTitle"),
    watchSubMeta: document.getElementById("watchSubMeta"),
    inlineDubBadge: document.getElementById("inlineDubBadge"),
    videoDetailsCard: document.getElementById("videoDetailsCard"),
    videoStatsRow: document.getElementById("videoStatsRow"),
    videoDescBox: document.getElementById("videoDescBox"),
    commentsList: document.getElementById("commentsList"),
    relatedList: document.getElementById("relatedList"),

    cornerFab: document.getElementById("cornerFab"),
    fabDot: document.getElementById("fabDot"),
    fabLabel: document.getElementById("fabLabel"),
    cornerDrawer: document.getElementById("cornerDrawer"),
    closeDrawerBtn: document.getElementById("closeDrawerBtn"),
    translateSwitchBtn: document.getElementById("translateSwitchBtn"),
    voiceBtns: Array.from(document.querySelectorAll(".voice-btn")),
    modeVideoBtn: document.getElementById("modeVideoBtn"),
    modePodcastBtn: document.getElementById("modePodcastBtn"),
    dubStatusLabel: document.getElementById("dubStatusLabel"),
    chunkCounterLabel: document.getElementById("chunkCounterLabel"),
    origVolSlider: document.getElementById("origVolSlider"),
    origVolLabel: document.getElementById("origVolLabel"),
    exportMp4Btn: document.getElementById("exportMp4Btn"),
    exportMp3Btn: document.getElementById("exportMp3Btn"),
    exportProgressWrap: document.getElementById("exportProgressWrap"),
    exportProgressFill: document.getElementById("exportProgressFill"),
    exportProgressText: document.getElementById("exportProgressText"),

    authModal: document.getElementById("authModal"),
    closeAuthModalBtn: document.getElementById("closeAuthModalBtn"),
    authForm: document.getElementById("authForm"),
    serverUrlInput: document.getElementById("serverUrlInput"),
    accessKeyInput: document.getElementById("accessKeyInput"),
    authSubmitBtn: document.getElementById("authSubmitBtn"),

    uploadModal: document.getElementById("uploadModal"),
    closeUploadModalBtn: document.getElementById("closeUploadModalBtn"),
    fileInput: document.getElementById("fileInput"),
    dropzone: document.getElementById("dropzone"),
    selectedFileLabel: document.getElementById("selectedFileLabel"),
    uploadProgressWrap: document.getElementById("uploadProgressWrap"),
    uploadProgressFill: document.getElementById("uploadProgressFill"),
    uploadProgressLabel: document.getElementById("uploadProgressLabel"),
    startUploadBtn: document.getElementById("startUploadBtn"),

    historyModal: document.getElementById("historyModal"),
    closeHistoryModalBtn: document.getElementById("closeHistoryModalBtn"),
    historyList: document.getElementById("historyList"),

    bgAudio: document.getElementById("bgAudio"),
    prefetchAudio: document.getElementById("prefetchAudio"),
  };

  let toastTimer = null;
  function showToast(msg, durationMs = 4500) {
    if (!msg) {
      el.toastBox.classList.add("hidden");
      return;
    }
    el.toastBox.textContent = msg;
    el.toastBox.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.toastBox.classList.add("hidden"), durationMs);
  }

  function formatTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) sec = 0;
    const total = Math.floor(sec);
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = total % 60;
    if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
    return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  }

  function formatCompactNumber(num) {
    const n = Number(num) || 0;
    if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`;
    if (n >= 1_000) return `${(n / 1_000).toFixed(1)}K`;
    return String(n);
  }

  function recordLocalWatch(url, title, channel) {
    if (!url) return;
    try {
      const list = JSON.parse(localStorage.getItem(LS_WATCH_HIST) || "[]");
      const filtered = list.filter((x) => x.url !== url);
      filtered.unshift({ url, title: title || url, channel: channel || "YouTube", ts: Date.now() });
      localStorage.setItem(LS_WATCH_HIST, JSON.stringify(filtered.slice(0, 30)));
    } catch {}
  }

  function guardYtCall(fn) {
    state.ignoreYtEventsUntil = Date.now() + 700;
    try {
      fn();
    } catch {}
  }

  function clearAudioHard() {
    el.bgAudio.pause();
    el.bgAudio.removeAttribute("src");
    el.bgAudio.load();
    el.prefetchAudio.pause();
    el.prefetchAudio.removeAttribute("src");
    el.prefetchAudio.load();
    el.subtitleOverlay.classList.add("hidden");
  }

  // Hard reset whenever switching to a new video so previous audio/requests NEVER bleed in
  function resetVideoSession() {
    state.sessionId += 1;
    if (state.abortController) {
      state.abortController.abort();
    }
    state.abortController = new AbortController();
    state.initPromise = null;
    state.media = null;
    state.videoIsAlreadyUzbek = false;
    state.currentChunkIdx = -1;
    state.currentTranscript = [];
    state.loadingChunk = false;
    state.prefetchedNextIdx = -1;
    clearInterval(state.exportTimer);
    el.exportProgressWrap.classList.add("hidden");
    el.exportMp4Btn.disabled = false;
    el.exportMp3Btn.disabled = false;
    clearAudioHard();
    el.chunkCounterLabel.textContent = "";
    refreshTranslateSwitchUI();
  }

  function refreshTranslateSwitchUI() {
    const on = state.translateEnabled;
    el.translateSwitchBtn.classList.toggle("active", on);
    el.translateSwitchBtn.textContent = on
      ? "✅ O'zbekcha tarjima: YOQILGAN"
      : "⚪ O'zbekcha tarjima: O'CHIQ";
    el.fabDot.classList.toggle("live", on && !state.videoIsAlreadyUzbek);
    el.fabLabel.textContent = on ? "🇺🇿 Tarjima: ON" : "🇺🇿 Tarjima: OFF";

    if (state.videoIsAlreadyUzbek) {
      el.inlineDubBadge.textContent = "🇺🇿 Asl o'zbekcha video";
      el.dubStatusLabel.textContent = "Video o'zbek tilida — asl ovozda";
    } else if (!on) {
      el.inlineDubBadge.textContent = "⚪ Tarjima o'chiq";
      el.dubStatusLabel.textContent = "Tarjima o'chirilgan (asl ovoz)";
    } else if (!state.loadingChunk && state.currentChunkIdx >= 0) {
      el.inlineDubBadge.textContent = `🇺🇿 ${state.voice === "madina" ? "Madina" : "Sardor"} ovozi`;
    } else if (!state.loadingChunk) {
      el.inlineDubBadge.textContent = "🇺🇿 Tarjima: Yoqilgan";
      el.dubStatusLabel.textContent = "Video ijro etilganda avtomatik tarjima qiladi";
    }
  }

  function authHeaders(extra = {}) {
    return {
      "X-Access-Key": state.accessKey,
      "X-Device-Id": state.deviceId,
      "X-Device-Name": navigator.userAgent.slice(0, 64),
      ...extra,
    };
  }

  async function apiFetch(path, options = {}) {
    const url = `${state.serverUrl}${path}`;
    let resp;
    try {
      resp = await fetch(url, {
        ...options,
        headers: authHeaders(options.headers || {}),
      });
    } catch (err) {
      if (err && err.name === "AbortError") throw err;
      throw new Error(`Serverga ulanib bo'lmadi (${state.serverUrl}).`);
    }
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      throw new Error(data.detail || `Xatolik (${resp.status})`);
    }
    return data;
  }

  function extractYouTubeId(rawUrl) {
    if (!rawUrl) return "";
    try {
      const u = new URL(rawUrl);
      const host = u.hostname.replace(/^www\./, "").toLowerCase();
      if (host === "youtu.be") return u.pathname.split("/").filter(Boolean)[0] || "";
      if (host.endsWith("youtube.com")) {
        if (u.searchParams.get("v")) return u.searchParams.get("v");
        const parts = u.pathname.split("/").filter(Boolean);
        if ((parts[0] === "shorts" || parts[0] === "embed" || parts[0] === "live") && parts[1]) {
          return parts[1];
        }
      }
    } catch {}
    return "";
  }

  function isDirectMediaUrl(val) {
    return /^https?:\/\/\S+/i.test((val || "").trim());
  }

  // --- Auth ---
  async function authenticate(silent = false) {
    try {
      const info = await apiFetch("/api/check-key");
      state.authenticated = true;
      localStorage.setItem(LS_SERVER, state.serverUrl);
      localStorage.setItem(LS_KEY, state.accessKey);
      el.quotaShortLabel.textContent = `${info.name} (${info.devices_used}/${info.max_devices})`;
      el.authModal.classList.add("hidden");
      return true;
    } catch (err) {
      state.authenticated = false;
      el.authModal.classList.remove("hidden");
      if (!silent) showToast(err.message);
      return false;
    }
  }

  el.authForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    state.serverUrl = el.serverUrlInput.value.trim().replace(/\/+$/, "");
    state.accessKey = el.accessKeyInput.value.trim();
    el.authSubmitBtn.disabled = true;
    const ok = await authenticate(false);
    el.authSubmitBtn.disabled = false;
    if (ok && state.feedItems.length === 0) {
      loadYouTubeFeed("trending technology AI 2026");
    }
  });

  el.openSettingsBtn.addEventListener("click", () => el.authModal.classList.remove("hidden"));
  el.closeAuthModalBtn.addEventListener("click", () => {
    if (state.authenticated) el.authModal.classList.add("hidden");
  });

  // --- Full-Screen YouTube Feed & Search ---
  async function loadYouTubeFeed(query) {
    resetVideoSession();
    if (state.ytPlayer && state.ytReady) guardYtCall(() => state.ytPlayer.pauseVideo());
    el.feedView.classList.remove("hidden");
    el.watchView.classList.add("hidden");
    el.feedStatus.textContent = "⏳ YouTube videolari yuklanmoqda...";
    try {
      const items = await apiFetch(`/api/yt-search?q=${encodeURIComponent(query)}&limit=16`);
      state.feedItems = Array.isArray(items) ? items : [];
      el.feedStatus.textContent = state.feedItems.length ? "" : "Videolar topilmadi.";
      renderFeedGrid(state.feedItems);
      renderSidebarList(state.feedItems);
    } catch (err) {
      if (err.name !== "AbortError") el.feedStatus.textContent = `Qidiruv xatosi: ${err.message}`;
    }
  }

  function renderFeedGrid(items) {
    el.feedGrid.innerHTML = "";
    for (const item of items) {
      const card = document.createElement("article");
      card.className = "video-card";

      const thumbWrap = document.createElement("div");
      thumbWrap.className = "thumb-wrap";
      const img = document.createElement("img");
      img.src = item.thumbnail;
      img.alt = item.title;
      img.loading = "lazy";
      thumbWrap.appendChild(img);

      if (item.duration) {
        const dur = document.createElement("span");
        dur.className = "duration-badge";
        dur.textContent = formatTime(item.duration);
        thumbWrap.appendChild(dur);
      }

      const meta = document.createElement("div");
      meta.className = "video-meta";
      const title = document.createElement("div");
      title.className = "video-title";
      title.textContent = item.title;
      const sub = document.createElement("div");
      sub.className = "video-sub";
      sub.textContent = item.channel || "YouTube";
      meta.append(title, sub);

      card.append(thumbWrap, meta);
      card.addEventListener("click", () => openYouTubeWatch(item.url, item.title, item.channel));
      el.feedGrid.appendChild(card);
    }
  }

  function renderSidebarList(items) {
    el.relatedList.innerHTML = "";
    for (const item of items.slice(0, 12)) {
      const row = document.createElement("div");
      row.className = "side-card";
      const img = document.createElement("img");
      img.className = "side-thumb";
      img.src = item.thumbnail;
      img.alt = item.title;
      img.loading = "lazy";

      const info = document.createElement("div");
      const t = document.createElement("div");
      t.className = "side-title";
      t.textContent = item.title;
      const ch = document.createElement("div");
      ch.className = "side-channel";
      ch.textContent = item.channel || "YouTube";
      info.append(t, ch);

      row.append(img, info);
      row.addEventListener("click", () => openYouTubeWatch(item.url, item.title, item.channel));
      el.relatedList.appendChild(row);
    }
  }

  async function loadVideoDetailsAndComments(url, mySession) {
    el.videoDetailsCard.classList.remove("hidden");
    el.videoStatsRow.innerHTML = `<span class="stat-pill">⏳ Ma'lumotlar va izohlar...</span>`;
    el.videoDescBox.classList.add("hidden");
    el.commentsList.innerHTML = "";
    try {
      const d = await apiFetch(`/api/yt-details?url=${encodeURIComponent(url)}`, {
        signal: state.abortController.signal,
      });
      if (mySession !== state.sessionId) return;
      if (d.title) {
        state.activeTitle = d.title;
        el.watchTitle.textContent = d.title;
      }
      el.watchSubMeta.textContent = d.channel || "YouTube";
      el.videoStatsRow.innerHTML = "";

      for (const pText of [
        `👁 ${formatCompactNumber(d.view_count)} ko'rish`,
        `👍 ${formatCompactNumber(d.like_count)} layk`,
        `📺 ${d.channel || "YouTube"}`,
      ]) {
        const s = document.createElement("span");
        s.className = "stat-pill";
        s.textContent = pText;
        el.videoStatsRow.appendChild(s);
      }

      if (d.description) {
        el.videoDescBox.textContent = d.description;
        el.videoDescBox.classList.remove("hidden");
      }

      const comments = d.comments || [];
      if (!comments.length) {
        el.commentsList.innerHTML = `<div style="font-size:13px; color:#64748b;">Izohlar mavjud emas.</div>`;
        return;
      }
      for (const c of comments) {
        const item = document.createElement("div");
        item.className = "comment-item";
        const av = document.createElement("div");
        av.className = "comment-avatar";
        av.textContent = (c.author || "U").replace(/^@/, "").slice(0, 1).toUpperCase();
        const body = document.createElement("div");
        body.style.flex = "1";
        const author = document.createElement("div");
        author.className = "comment-author";
        author.textContent = `${c.author || "Foydalanuvchi"}${c.likes ? ` • 👍 ${formatCompactNumber(c.likes)}` : ""}`;
        const txt = document.createElement("div");
        txt.className = "comment-text";
        txt.textContent = c.text;
        body.append(author, txt);
        item.append(av, body);
        el.commentsList.appendChild(item);
      }
    } catch {}
  }

  el.homeLogoBtn.addEventListener("click", () => {
    resetVideoSession();
    if (state.ytPlayer && state.ytReady) guardYtCall(() => state.ytPlayer.pauseVideo());
    el.watchView.classList.add("hidden");
    el.feedView.classList.remove("hidden");
  });

  el.chips.forEach((chip) => {
    chip.addEventListener("click", () => {
      el.chips.forEach((c) => c.classList.remove("active"));
      chip.classList.add("active");
      loadYouTubeFeed(chip.dataset.query);
    });
  });

  el.pasteLinkBtn.addEventListener("click", async () => {
    try {
      const t = await navigator.clipboard.readText();
      if (t) el.searchInput.value = t.trim();
    } catch {
      el.searchInput.focus();
    }
  });

  el.searchForm.addEventListener("submit", (e) => {
    e.preventDefault();
    const val = el.searchInput.value.trim();
    if (!val) return;
    if (isDirectMediaUrl(val)) {
      const ytId = extractYouTubeId(val);
      if (ytId) openYouTubeWatch(val, "YouTube Video", "YouTube");
      else openExternalUrlAndDub(val);
    } else {
      el.chips.forEach((c) => c.classList.remove("active"));
      loadYouTubeFeed(val);
    }
  });

  // --- YouTube IFrame API (Single Play/Pause Source of Truth!) ---
  function ensureYouTubeApi() {
    if (window.YT && window.YT.Player) return Promise.resolve();
    return new Promise((resolve) => {
      const prev = window.onYouTubeIframeAPIReady;
      window.onYouTubeIframeAPIReady = () => {
        if (typeof prev === "function") prev();
        resolve();
      };
      if (!document.querySelector('script[src*="youtube.com/iframe_api"]')) {
        const s = document.createElement("script");
        s.src = "https://www.youtube.com/iframe_api";
        document.head.appendChild(s);
      }
    });
  }

  function applyOriginalVideoVolume() {
    if (!state.ytPlayer || !state.ytReady || typeof state.ytPlayer.setVolume !== "function") return;
    state.ytPlayer.unMute();
    const shouldDuck = state.translateEnabled && !state.videoIsAlreadyUzbek && state.media && !el.bgAudio.paused;
    state.ytPlayer.setVolume(shouldDuck ? state.origVol : 100);
  }

  function handleYouTubeStateChange(event) {
    if (Date.now() < state.ignoreYtEventsUntil) return;
    if (state.mode !== "video") return;

    const ytState = event.data;

    // 2 = PAUSED, 0 = ENDED, 3 = BUFFERING -> pause dubbing immediately!
    if (ytState === 2 || ytState === 0 || ytState === 3) {
      if (!el.bgAudio.paused) el.bgAudio.pause();
      if (ytState === 2 && state.translateEnabled && !state.videoIsAlreadyUzbek) {
        el.dubStatusLabel.textContent = "⏸ Pauzada";
      }
      return;
    }

    // 1 = PLAYING -> If Uzbek translation is ON, auto-translate & sync!
    if (ytState === 1) {
      if (!state.translateEnabled || state.videoIsAlreadyUzbek) {
        applyOriginalVideoVolume();
        return;
      }

      const ytTime = state.ytPlayer.getCurrentTime?.() || 0;
      if (!state.media) {
        // Auto-initialize and dub right when user hits Play on the video!
        autoPrepareAndDubAtTime(ytTime);
        return;
      }

      if (state.loadingChunk) {
        guardYtCall(() => state.ytPlayer.pauseVideo());
        return;
      }

      const targetIdx = state.media.chunks.findIndex((c) => ytTime >= c.start && ytTime < c.end);
      if (targetIdx === -1) return;

      const offsetSec = Math.max(0, ytTime - state.media.chunks[targetIdx].start);
      if (targetIdx !== state.currentChunkIdx || !el.bgAudio.src) {
        loadAndPlayChunk(targetIdx, offsetSec, state.sessionId);
      } else {
        if (Math.abs((el.bgAudio.currentTime || 0) - offsetSec) > 1.1) {
          el.bgAudio.currentTime = offsetSec;
        }
        el.bgAudio.play().then(() => applyOriginalVideoVolume()).catch(() => {});
        el.dubStatusLabel.textContent = "🎬 O'zbekcha dublyaj faol";
      }
    }
  }

  function handleYouTubeRateChange(event) {
    const newRate = Number(event.data);
    if (Number.isFinite(newRate) && newRate > 0) {
      el.bgAudio.playbackRate = newRate;
    }
  }

  async function mountYouTubeVideo(videoId) {
    await ensureYouTubeApi();
    el.audioOnlyStage.classList.add("hidden");

    if (state.ytPlayer && state.ytReady && typeof state.ytPlayer.loadVideoById === "function") {
      // Load paused (cue) or auto-play cleanly; user clicking Play on video triggers auto-translation
      guardYtCall(() => state.ytPlayer.loadVideoById(videoId));
      applyOriginalVideoVolume();
      return;
    }

    state.ytPlayer = new window.YT.Player("ytPlayerMount", {
      videoId,
      playerVars: { playsinline: 1, rel: 0, modestbranding: 1 },
      events: {
        onReady: () => {
          state.ytReady = true;
          applyOriginalVideoVolume();
          guardYtCall(() => state.ytPlayer.playVideo());
        },
        onStateChange: handleYouTubeStateChange,
        onPlaybackRateChange: handleYouTubeRateChange,
      },
    });
  }

  async function openYouTubeWatch(url, title, channel) {
    resetVideoSession();
    const mySession = state.sessionId;
    const vid = extractYouTubeId(url);
    state.activeVideoUrl = url;
    state.activeVideoId = vid;
    state.activeTitle = title || "YouTube Video";

    recordLocalWatch(url, state.activeTitle, channel);

    el.feedView.classList.add("hidden");
    el.watchView.classList.remove("hidden");
    el.watchTitle.textContent = state.activeTitle;
    el.watchSubMeta.textContent = channel || url;
    window.scrollTo({ top: 0, behavior: "smooth" });

    if (vid) {
      await mountYouTubeVideo(vid);
      if (mySession !== state.sessionId) return;
      loadVideoDetailsAndComments(url, mySession);
      // If translate toggle is ON, start dubbing automatically without needing a second click!
      if (state.translateEnabled) {
        autoPrepareAndDubAtTime(0);
      }
    }
  }

  async function openExternalUrlAndDub(url) {
    resetVideoSession();
    state.activeVideoUrl = url;
    state.activeVideoId = "";
    state.activeTitle = url;
    el.videoDetailsCard.classList.add("hidden");
    el.feedView.classList.add("hidden");
    el.watchView.classList.remove("hidden");
    el.audioOnlyStage.classList.remove("hidden");
    el.audioStageTitle.textContent = "Havola tayyorlanmoqda...";
    el.watchTitle.textContent = "Media yuklanmoqda...";
    el.watchSubMeta.textContent = url;
    await autoPrepareAndDubAtTime(0);
  }

  // --- Core Auto-Dubbing & Uzbek Auto-Skip ---
  async function ensureMediaInitialized(mySession) {
    if (state.media) return state.media;
    if (state.initPromise) return state.initPromise;

    el.dubStatusLabel.textContent = "⏳ Video tahlil qilinmoqda...";
    el.inlineDubBadge.textContent = "⏳ Tayyorlanmoqda...";

    state.initPromise = apiFetch("/api/init-url", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ url: state.activeVideoUrl }),
      signal: state.abortController.signal,
    })
      .then((media) => {
        if (mySession !== state.sessionId) return null;
        if (!media.source_url) media.source_url = state.activeVideoUrl;
        state.media = media;
        state.activeTitle = media.title || state.activeTitle;
        el.watchTitle.textContent = state.activeTitle;
        el.audioStageTitle.textContent = state.activeTitle;
        return media;
      })
      .finally(() => {
        if (mySession === state.sessionId) state.initPromise = null;
      });

    return state.initPromise;
  }

  function handleUzbekVideoDetected() {
    state.videoIsAlreadyUzbek = true;
    state.loadingChunk = false;
    clearAudioHard();
    refreshTranslateSwitchUI();
    showToast("🇺🇿 Bu video allaqachon o'zbek tilida — asl ovozda davom etmoqda.");
    if (state.mode === "video" && state.activeVideoId && state.ytPlayer && state.ytReady) {
      guardYtCall(() => {
        state.ytPlayer.unMute();
        state.ytPlayer.setVolume(100);
        state.ytPlayer.playVideo();
      });
    }
  }

  async function autoPrepareAndDubAtTime(startSec = 0) {
    if (!state.translateEnabled || state.videoIsAlreadyUzbek) return;
    if (!state.activeVideoUrl && !state.media) return;

    const mySession = state.sessionId;
    if (state.mode === "video" && state.activeVideoId && state.ytPlayer && state.ytReady) {
      guardYtCall(() => state.ytPlayer.pauseVideo());
    }

    try {
      const media = await ensureMediaInitialized(mySession);
      if (!media || mySession !== state.sessionId || !state.translateEnabled) return;

      if (media.is_uzbek) {
        handleUzbekVideoDetected();
        return;
      }

      let idx = 0;
      let offset = 0;
      if (startSec > 0) {
        const found = media.chunks.findIndex((c) => startSec >= c.start && startSec < c.end);
        if (found >= 0) {
          idx = found;
          offset = Math.max(0, startSec - media.chunks[found].start);
        }
      }
      await loadAndPlayChunk(idx, offset, mySession);
    } catch (err) {
      if (err && err.name === "AbortError") return;
      if (mySession !== state.sessionId) return;
      el.dubStatusLabel.textContent = "⚠️ Xatolik";
      showToast(err.message);
    }
  }

  function chunkCacheKey(mediaId, idx, voice) {
    return `${mediaId}:${idx}:${voice}`;
  }

  function fetchChunkData(mediaId, chunkIdx, voice, signal, warmAudio = false) {
    const key = chunkCacheKey(mediaId, chunkIdx, voice);
    if (state.chunkPromises.has(key)) return state.chunkPromises.get(key);

    const p = apiFetch("/api/chunk", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ media_id: mediaId, chunk_index: chunkIdx, voice }),
      signal,
    })
      .then((res) => {
        if (res.already_uzbek) {
          return { mediaId, alreadyUzbek: true, audioUrl: "", transcript: [] };
        }
        const fullUrl = res.audio_url.startsWith("http") ? res.audio_url : `${state.serverUrl}${res.audio_url}`;
        if (warmAudio && el.prefetchAudio && state.media && state.media.media_id === mediaId) {
          el.prefetchAudio.src = fullUrl;
          el.prefetchAudio.load();
        }
        return {
          mediaId: res.media_id || mediaId,
          alreadyUzbek: false,
          audioUrl: fullUrl,
          transcript: Array.isArray(res.transcript) ? res.transcript : [],
        };
      })
      .catch((err) => {
        state.chunkPromises.delete(key);
        throw err;
      });

    state.chunkPromises.set(key, p);
    return p;
  }

  // Token-saving lazy prefetch: ONLY chunk + 1, ONLY after 20s of current chunk played!
  function maybeLazyPrefetchNext() {
    if (!state.media || !state.translateEnabled || state.videoIsAlreadyUzbek) return;
    if (el.bgAudio.paused || state.loadingChunk) return;
    const nextIdx = state.currentChunkIdx + 1;
    if (nextIdx >= state.media.chunks.length || state.prefetchedNextIdx === nextIdx) return;

    const cur = el.bgAudio.currentTime || 0;
    const dur = el.bgAudio.duration || 60;
    if (cur >= Math.min(20, dur * 0.4)) {
      state.prefetchedNextIdx = nextIdx;
      fetchChunkData(state.media.media_id, nextIdx, state.voice, state.abortController.signal, true).catch(() => {});
    }
  }

  async function loadAndPlayChunk(chunkIdx, offsetSec, mySession) {
    if (!state.media || mySession !== state.sessionId || !state.translateEnabled) return;
    const total = state.media.chunks.length;
    if (chunkIdx < 0 || chunkIdx >= total) return;

    const activeMediaId = state.media.media_id;
    state.currentChunkIdx = chunkIdx;
    state.currentTranscript = [];
    state.loadingChunk = true;
    state.prefetchedNextIdx = -1;

    el.chunkCounterLabel.textContent = `${chunkIdx + 1} / ${total}`;
    el.dubStatusLabel.textContent = `⏳ ${chunkIdx + 1}-bo'lak tayyorlanmoqda...`;
    el.inlineDubBadge.textContent = `⏳ ${chunkIdx + 1}-bo'lak...`;
    el.audioStageStatus.textContent = `⏳ ${chunkIdx + 1}-bo'lak tayyorlanmoqda...`;
    updateMediaSessionMetadata();

    if (state.mode === "video" && state.activeVideoId && state.ytPlayer && state.ytReady) {
      guardYtCall(() => state.ytPlayer.pauseVideo());
    }

    try {
      const data = await fetchChunkData(activeMediaId, chunkIdx, state.voice, state.abortController.signal, false);
      // Triple guard: verify session, media_id, and translate switch are still identical!
      if (mySession !== state.sessionId || !state.translateEnabled) return;
      if (!state.media || data.mediaId !== state.media.media_id) return;

      if (data.alreadyUzbek) {
        handleUzbekVideoDetected();
        return;
      }

      state.loadingChunk = false;
      state.currentTranscript = data.transcript;

      el.bgAudio.src = data.audioUrl;
      const ytRate = state.ytPlayer?.getPlaybackRate?.() || 1.0;
      el.bgAudio.playbackRate = ytRate;
      if (offsetSec > 0) el.bgAudio.currentTime = offsetSec;

      refreshTranslateSwitchUI();
      el.dubStatusLabel.textContent =
        state.mode === "podcast" ? "🎧 Fon rejimida faol" : "🎬 O'zbekcha dublyaj faol";
      el.audioStageStatus.textContent = `🎧 ${chunkIdx + 1} / ${total}-bo'lak ijro etilmoqda`;

      await el.bgAudio.play();
      if (mySession !== state.sessionId) {
        clearAudioHard();
        return;
      }

      if (state.mode === "video" && state.activeVideoId && state.ytPlayer && state.ytReady) {
        const targetGlobal = state.media.chunks[chunkIdx].start + offsetSec;
        guardYtCall(() => {
          state.ytPlayer.unMute();
          state.ytPlayer.setVolume(state.origVol);
          state.ytPlayer.seekTo(targetGlobal, true);
          state.ytPlayer.playVideo();
        });
      }
    } catch (err) {
      if (err && err.name === "AbortError") return;
      if (mySession !== state.sessionId) return;
      state.loadingChunk = false;
      el.dubStatusLabel.textContent = "⚠️ Xatolik";
      showToast(err.message);
    }
  }

  function currentGlobalSeconds() {
    if (!state.media || !state.media.chunks[state.currentChunkIdx]) return 0;
    return state.media.chunks[state.currentChunkIdx].start + (el.bgAudio.currentTime || 0);
  }

  function updateSubtitleOverlay(t) {
    if (!state.translateEnabled || state.videoIsAlreadyUzbek || !state.currentTranscript.length) {
      el.subtitleOverlay.classList.add("hidden");
      return;
    }
    const seg =
      state.currentTranscript.find((s) => t >= s.start - 0.15 && t <= s.end + 0.6) ||
      state.currentTranscript.slice().reverse().find((s) => t >= s.start);

    if (seg && seg.uz) {
      el.subtitleOverlay.textContent = seg.uz;
      el.subtitleOverlay.classList.remove("hidden");
    } else {
      el.subtitleOverlay.classList.add("hidden");
    }
  }

  // --- Audio Element Events ---
  el.bgAudio.addEventListener("timeupdate", () => {
    const cur = el.bgAudio.currentTime || 0;
    updateSubtitleOverlay(cur);
    maybeLazyPrefetchNext();

    if (state.mode === "video" && state.activeVideoId && state.ytPlayer && state.ytReady && !state.loadingChunk) {
      const pState = state.ytPlayer.getPlayerState?.();
      if (pState === 2 && Date.now() >= state.ignoreYtEventsUntil) {
        if (!el.bgAudio.paused) el.bgAudio.pause();
        return;
      }
      if (!el.bgAudio.paused && pState === 1) {
        const target = currentGlobalSeconds();
        const ytCur = state.ytPlayer.getCurrentTime?.() || 0;
        if (Math.abs(ytCur - target) > 1.7) {
          guardYtCall(() => state.ytPlayer.seekTo(target, true));
        }
      }
    }
  });

  el.bgAudio.addEventListener("play", () => {
    el.audioStagePlayBtn.textContent = "⏸ Pauza";
    if ("mediaSession" in navigator) navigator.mediaSession.playbackState = "playing";
  });

  el.bgAudio.addEventListener("pause", () => {
    el.audioStagePlayBtn.textContent = "▶ Davom etish";
    if ("mediaSession" in navigator) navigator.mediaSession.playbackState = "paused";
  });

  el.bgAudio.addEventListener("ended", () => {
    if (!state.media || !state.translateEnabled || state.videoIsAlreadyUzbek) return;
    const next = state.currentChunkIdx + 1;
    if (next < state.media.chunks.length) {
      loadAndPlayChunk(next, 0, state.sessionId);
    } else {
      el.dubStatusLabel.textContent = "✅ Yakunlandi";
      if (state.ytPlayer && state.ytReady) guardYtCall(() => state.ytPlayer.pauseVideo());
    }
  });

  // Only used when audio-only stage is visible (local audio upload or screen-off podcast mode)
  el.audioStagePlayBtn.addEventListener("click", () => {
    if (el.bgAudio.paused) el.bgAudio.play().catch(() => {});
    else el.bgAudio.pause();
  });

  // --- Corner Drawer Controls ---
  el.cornerFab.addEventListener("click", () => el.cornerDrawer.classList.toggle("hidden"));
  el.closeDrawerBtn.addEventListener("click", () => el.cornerDrawer.classList.add("hidden"));

  el.translateSwitchBtn.addEventListener("click", async () => {
    state.translateEnabled = !state.translateEnabled;
    localStorage.setItem(LS_ENABLED, String(state.translateEnabled));
    refreshTranslateSwitchUI();

    if (!state.translateEnabled) {
      clearAudioHard();
      applyOriginalVideoVolume();
      return;
    }

    if (state.videoIsAlreadyUzbek) {
      showToast("🇺🇿 Bu video allaqachon o'zbek tilida.");
      return;
    }

    if (state.activeVideoUrl || state.media) {
      const curYt = state.ytPlayer?.getCurrentTime?.() || 0;
      await autoPrepareAndDubAtTime(curYt);
    }
  });

  el.voiceBtns.forEach((btn) => {
    btn.addEventListener("click", () => {
      state.voice = btn.dataset.voice;
      localStorage.setItem(LS_VOICE, state.voice);
      el.voiceBtns.forEach((b) => b.classList.toggle("active", b.dataset.voice === state.voice));
      refreshTranslateSwitchUI();
      if (state.media && state.translateEnabled && !state.videoIsAlreadyUzbek && state.currentChunkIdx >= 0) {
        loadAndPlayChunk(state.currentChunkIdx, el.bgAudio.currentTime || 0, state.sessionId);
      }
    });
  });

  function setMode(mode) {
    state.mode = mode;
    el.modeVideoBtn.classList.toggle("active", mode === "video");
    el.modePodcastBtn.classList.toggle("active", mode === "podcast");
    if (mode === "podcast") {
      el.audioOnlyStage.classList.remove("hidden");
      el.audioStageTitle.textContent = state.activeTitle || "Fon dublyaj rejimi";
      if (state.ytPlayer && state.ytReady) guardYtCall(() => state.ytPlayer.pauseVideo());
    } else if (state.activeVideoId) {
      el.audioOnlyStage.classList.add("hidden");
      if (state.translateEnabled && !el.bgAudio.paused && state.ytPlayer && state.ytReady) {
        guardYtCall(() => {
          state.ytPlayer.seekTo(currentGlobalSeconds(), true);
          state.ytPlayer.playVideo();
        });
      }
    }
  }

  el.modeVideoBtn.addEventListener("click", () => setMode("video"));
  el.modePodcastBtn.addEventListener("click", () => setMode("podcast"));

  el.origVolSlider.addEventListener("input", () => {
    state.origVol = parseInt(el.origVolSlider.value, 10) || 0;
    el.origVolLabel.textContent = `${state.origVol}%`;
    localStorage.setItem(LS_ORIG_VOL, String(state.origVol));
    applyOriginalVideoVolume();
  });

  // --- Bulletproof Dubbed Video (MP4) / Audio (MP3) Export ---
  async function triggerExport(fmt) {
    const mySession = state.sessionId;
    if (state.videoIsAlreadyUzbek) {
      showToast("🇺🇿 Bu video allaqachon o'zbek tilida.");
      return;
    }

    el.exportMp4Btn.disabled = true;
    el.exportMp3Btn.disabled = true;
    el.exportProgressWrap.classList.remove("hidden");
    el.exportProgressFill.style.width = "3%";
    el.exportProgressText.textContent = "Eksport tayyorlanmoqda...";

    try {
      const media = await ensureMediaInitialized(mySession);
      if (!media || mySession !== state.sessionId) return;
      if (media.is_uzbek) {
        handleUzbekVideoDetected();
        el.exportProgressWrap.classList.add("hidden");
        return;
      }

      clearInterval(state.exportTimer);
      const job = await apiFetch("/api/export", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          media_id: media.media_id,
          voice: state.voice,
          format: fmt,
          expected_url: state.activeVideoUrl || "",
        }),
      });

      const handleUpdate = (st) => {
        if (mySession !== state.sessionId) {
          clearInterval(state.exportTimer);
          return;
        }
        el.exportProgressFill.style.width = `${st.progress || 0}%`;
        el.exportProgressText.textContent = `${st.progress || 0}% — ${st.step || ""}`;
        if (st.status === "done" && st.download_url) {
          clearInterval(state.exportTimer);
          el.exportMp4Btn.disabled = false;
          el.exportMp3Btn.disabled = false;
          const fullDl = st.download_url.startsWith("http")
            ? st.download_url
            : `${state.serverUrl}${st.download_url}`;
          const a = document.createElement("a");
          a.href = fullDl;
          a.download = st.filename || `dublyaj.${fmt}`;
          document.body.appendChild(a);
          a.click();
          a.remove();
        } else if (st.status === "error") {
          clearInterval(state.exportTimer);
          el.exportMp4Btn.disabled = false;
          el.exportMp3Btn.disabled = false;
          showToast(st.error || st.step || "Eksport xatosi");
        }
      };

      handleUpdate(job);
      if (job.status === "running") {
        state.exportTimer = setInterval(async () => {
          try {
            const st = await apiFetch(`/api/export/${job.export_id}`);
            handleUpdate(st);
          } catch (err) {
            clearInterval(state.exportTimer);
            el.exportMp4Btn.disabled = false;
            el.exportMp3Btn.disabled = false;
            showToast(err.message);
          }
        }, 1500);
      }
    } catch (err) {
      el.exportMp4Btn.disabled = false;
      el.exportMp3Btn.disabled = false;
      el.exportProgressWrap.classList.add("hidden");
      if (err && err.name !== "AbortError") showToast(err.message);
    }
  }

  el.exportMp4Btn.addEventListener("click", () => triggerExport("mp4"));
  el.exportMp3Btn.addEventListener("click", () => triggerExport("mp3"));

  // --- Upload Modal ---
  let selectedUploadFile = null;
  el.openUploadBtn.addEventListener("click", () => el.uploadModal.classList.remove("hidden"));
  el.closeUploadModalBtn.addEventListener("click", () => el.uploadModal.classList.add("hidden"));
  el.dropzone.addEventListener("click", () => el.fileInput.click());
  el.fileInput.addEventListener("change", () => {
    selectedUploadFile = el.fileInput.files?.[0] || null;
    if (selectedUploadFile) {
      el.selectedFileLabel.textContent = `${selectedUploadFile.name} (${(selectedUploadFile.size / 1048576).toFixed(1)} MB)`;
    }
  });

  el.startUploadBtn.addEventListener("click", () => {
    if (!selectedUploadFile) {
      showToast("Avval fayl tanlang.");
      return;
    }
    el.startUploadBtn.disabled = true;
    el.uploadProgressWrap.classList.remove("hidden");
    const fd = new FormData();
    fd.append("file", selectedUploadFile);

    const xhr = new XMLHttpRequest();
    xhr.open("POST", `${state.serverUrl}/api/init-upload`);
    Object.entries(authHeaders()).forEach(([k, v]) => xhr.setRequestHeader(k, v));
    xhr.upload.onprogress = (ev) => {
      if (ev.lengthComputable) {
        const pct = Math.min(100, Math.round((ev.loaded / ev.total) * 100));
        el.uploadProgressFill.style.width = `${pct}%`;
        el.uploadProgressLabel.textContent = pct < 100 ? `Yuklanmoqda: ${pct}%` : "Bo'laklarga ajratilmoqda...";
      }
    };
    xhr.onload = async () => {
      el.startUploadBtn.disabled = false;
      el.uploadProgressWrap.classList.add("hidden");
      const data = JSON.parse(xhr.responseText || "{}");
      if (xhr.status >= 200 && xhr.status < 300) {
        el.uploadModal.classList.add("hidden");
        resetVideoSession();
        state.media = data;
        state.activeVideoUrl = "";
        state.activeVideoId = "";
        state.activeTitle = data.title || "Yuklangan media";
        el.videoDetailsCard.classList.add("hidden");
        el.feedView.classList.add("hidden");
        el.watchView.classList.remove("hidden");
        el.audioOnlyStage.classList.remove("hidden");
        el.audioStageTitle.textContent = state.activeTitle;
        el.watchTitle.textContent = state.activeTitle;
        el.watchSubMeta.textContent = `Lokal fayl • ${formatTime(data.duration)}`;
        state.translateEnabled = true;
        refreshTranslateSwitchUI();
        await loadAndPlayChunk(0, 0, state.sessionId);
      } else {
        showToast(data.detail || "Yuklash xatosi");
      }
    };
    xhr.onerror = () => {
      el.startUploadBtn.disabled = false;
      el.uploadProgressWrap.classList.add("hidden");
      showToast("Tarmoq xatosi");
    };
    xhr.send(fd);
  });

  // --- History Modal ---
  el.openHistoryBtn.addEventListener("click", async () => {
    el.historyModal.classList.remove("hidden");
    el.historyList.innerHTML = "Yuklanmoqda...";
    try {
      const dubbedItems = await apiFetch("/api/history").catch(() => []);
      const localWatched = JSON.parse(localStorage.getItem(LS_WATCH_HIST) || "[]");
      el.historyList.innerHTML = "";

      if (dubbedItems.length > 0) {
        const h1 = document.createElement("div");
        h1.style.cssText = "font-size:12px; font-weight:800; color:#4f46e5; margin:4px 0;";
        h1.textContent = "🎧 Dublyaj qilingan videolar:";
        el.historyList.appendChild(h1);

        for (const item of dubbedItems) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "history-item";
          b.innerHTML = `<div style="font-weight:800; font-size:14px;"></div><div style="font-size:12px; color:#64748b; margin-top:3px;"></div>`;
          b.children[0].textContent = item.title || item.media_id;
          b.children[1].textContent = `${item.source_type.toUpperCase()} • ${formatTime(item.duration)} • ${(item.chunks || []).length} bo'lak`;
          b.addEventListener("click", async () => {
            el.historyModal.classList.add("hidden");
            if (item.source_url && extractYouTubeId(item.source_url)) {
              await openYouTubeWatch(item.source_url, item.title, "YouTube");
            } else {
              resetVideoSession();
              state.media = item;
              state.activeVideoUrl = item.source_url || "";
              state.activeVideoId = "";
              state.activeTitle = item.title || "Media";
              el.videoDetailsCard.classList.add("hidden");
              el.feedView.classList.add("hidden");
              el.watchView.classList.remove("hidden");
              el.audioOnlyStage.classList.remove("hidden");
              el.audioStageTitle.textContent = state.activeTitle;
              el.watchTitle.textContent = state.activeTitle;
              if (state.translateEnabled) await loadAndPlayChunk(0, 0, state.sessionId);
            }
          });
          el.historyList.appendChild(b);
        }
      }

      if (localWatched.length > 0) {
        const h2 = document.createElement("div");
        h2.style.cssText = "font-size:12px; font-weight:800; color:#ff2442; margin:10px 0 4px;";
        h2.textContent = "👁 Ko'rilgan videolar tarixi:";
        el.historyList.appendChild(h2);

        for (const w of localWatched) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "history-item";
          b.innerHTML = `<div style="font-weight:700; font-size:13.5px;"></div><div style="font-size:12px; color:#64748b; margin-top:2px;"></div>`;
          b.children[0].textContent = w.title;
          b.children[1].textContent = w.channel || "YouTube";
          b.addEventListener("click", () => {
            el.historyModal.classList.add("hidden");
            openYouTubeWatch(w.url, w.title, w.channel);
          });
          el.historyList.appendChild(b);
        }
      }

      if (!dubbedItems.length && !localWatched.length) {
        el.historyList.textContent = "Hozircha tarix bo'sh.";
      }
    } catch (err) {
      el.historyList.textContent = err.message;
    }
  });
  el.closeHistoryModalBtn.addEventListener("click", () => el.historyModal.classList.add("hidden"));

  // --- Media Session API (Lock Screen) ---
  function setupMediaSession() {
    if (!("mediaSession" in navigator)) return;
    const ms = navigator.mediaSession;
    const safe = (act, fn) => {
      try { ms.setActionHandler(act, fn); } catch {}
    };
    safe("play", () => el.bgAudio.play().catch(() => {}));
    safe("pause", () => el.bgAudio.pause());
    safe("previoustrack", () => {
      if (state.media && state.currentChunkIdx > 0) loadAndPlayChunk(state.currentChunkIdx - 1, 0, state.sessionId);
    });
    safe("nexttrack", () => {
      if (state.media && state.currentChunkIdx + 1 < state.media.chunks.length) {
        loadAndPlayChunk(state.currentChunkIdx + 1, 0, state.sessionId);
      }
    });
  }

  function updateMediaSessionMetadata() {
    if (!("mediaSession" in navigator) || !state.media) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: state.media.title || "YouTube UZ",
      artist: state.voice === "madina" ? "O'zbekcha dublyaj • Madina" : "O'zbekcha dublyaj • Sardor",
      album: `Bo'lak ${state.currentChunkIdx + 1} / ${state.media.chunks.length}`,
      artwork: [
        { src: "/icon-192.png", sizes: "192x192", type: "image/png" },
        { src: "/icon-512.png", sizes: "512x512", type: "image/png" },
      ],
    });
  }

  // --- PWA Install & Share Target ---
  let deferredPrompt = null;
  window.addEventListener("beforeinstallprompt", (e) => {
    e.preventDefault();
    deferredPrompt = e;
    el.installBtn.classList.remove("hidden");
  });
  el.installBtn.addEventListener("click", async () => {
    if (!deferredPrompt) return;
    deferredPrompt.prompt();
    await deferredPrompt.userChoice.catch(() => {});
    deferredPrompt = null;
    el.installBtn.classList.add("hidden");
  });

  if ("serviceWorker" in navigator && location.protocol.startsWith("http")) {
    window.addEventListener("load", () => navigator.serviceWorker.register("/sw.js").catch(() => {}));
  }

  function getSharedUrl() {
    const p = new URLSearchParams(location.search);
    for (const raw of [p.get("url"), p.get("text"), p.get("title")].filter(Boolean)) {
      const m = raw.match(/https?:\/\/[^\s"'<>]+/i);
      if (m) return m[0];
    }
    return "";
  }

  // --- Init ---
  async function init() {
    el.serverUrlInput.value = state.serverUrl;
    el.accessKeyInput.value = state.accessKey;
    el.origVolSlider.value = String(state.origVol);
    el.origVolLabel.textContent = `${state.origVol}%`;
    el.voiceBtns.forEach((b) => b.classList.toggle("active", b.dataset.voice === state.voice));
    refreshTranslateSwitchUI();
    setupMediaSession();

    const shared = getSharedUrl();
    if (shared) history.replaceState({}, document.title, "/");

    const ok = await authenticate(true);
    if (!ok) return;

    await loadYouTubeFeed("trending technology AI 2026");
    if (shared) {
      const ytId = extractYouTubeId(shared);
      if (ytId) openYouTubeWatch(shared, "Ulashilgan YouTube video", "YouTube");
      else openExternalUrlAndDub(shared);
    }
  }

  init();
})();
