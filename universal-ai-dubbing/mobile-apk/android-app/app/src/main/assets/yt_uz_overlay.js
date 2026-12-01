(() => {
  if (window.__YT_UZ_OVERLAY_INSTALLED__) return;
  window.__YT_UZ_OVERLAY_INSTALLED__ = true;

  const hasBridge = typeof window.AndroidBridge !== "undefined";
  const cfg = hasBridge ? JSON.parse(window.AndroidBridge.getConfigJson()) : {
    serverUrl: "http://127.0.0.1:8000",
    accessKey: "ADMIN-2026",
    deviceId: "android-web",
    voice: "madina",
    enabled: true,
    origVol: 10,
  };

  const state = {
    sessionId: 0,
    videoId: "",
    media: null,
    isUzbek: false,
    chunkIdx: -1,
    loading: false,
    prefetchedNext: -1,
    audio: new Audio(),
    prefetchAudio: new Audio(),
    chunksCache: new Map(),
    exportTimer: null,
  };
  state.audio.preload = "auto";
  state.prefetchAudio.preload = "auto";
  state.prefetchAudio.muted = true;

  function saveCfg() {
    if (hasBridge) {
      window.AndroidBridge.saveConfig(cfg.serverUrl, cfg.accessKey, cfg.voice, !!cfg.enabled, cfg.origVol);
    }
  }

  function nativeApi(method, path, bodyObj) {
    return new Promise((resolve, reject) => {
      try {
        const url = `${cfg.serverUrl.replace(/\/+$/, "")}${path}`;
        const raw = window.AndroidBridge.apiRequest(
          method,
          url,
          bodyObj ? JSON.stringify(bodyObj) : "",
          cfg.accessKey,
          cfg.deviceId
        );
        const parsed = JSON.parse(raw);
        if (!parsed.ok) {
          const detail = (parsed.body && parsed.body.detail) || parsed.error || `Xato (${parsed.status})`;
          reject(new Error(detail));
          return;
        }
        resolve(parsed.body);
      } catch (err) {
        reject(err);
      }
    });
  }

  // --- Floating Corner UI (Bright, Minimal, Single Play/Pause on Video Itself!) ---
  const style = document.createElement("style");
  style.textContent = `
    #uz-fab{position:fixed;right:14px;bottom:74px;z-index:999999;border:none;border-radius:999px;padding:11px 16px;
      font:800 13.5px/1 -apple-system,sans-serif;color:#fff;background:linear-gradient(135deg,#4f46e5,#06b6d4);
      box-shadow:0 8px 24px rgba(79,70,229,.45);display:flex;align-items:center;gap:7px;}
    #uz-panel{position:fixed;right:14px;bottom:124px;z-index:999999;width:min(320px,calc(100vw - 28px));
      background:#fff;color:#0f172a;border-radius:18px;padding:14px;box-shadow:0 18px 42px rgba(15,23,42,.28);
      font-family:-apple-system,sans-serif;display:none;flex-direction:column;gap:10px;}
    #uz-panel.open{display:flex;}
    .uz-row{display:grid;grid-template-columns:1fr 1fr;gap:6px;}
    .uz-btn{border:1px solid #e2e8f0;background:#f1f5f9;color:#0f172a;border-radius:11px;padding:9px;
      font:700 12.5px/1.1 -apple-system,sans-serif;}
    .uz-btn.active{background:linear-gradient(135deg,#4f46e5,#06b6d4);color:#fff;border-color:transparent;}
    .uz-btn.toggle-on{background:linear-gradient(135deg,#10b981,#059669);color:#fff;border:none;width:100%;padding:11px;}
    .uz-btn.toggle-off{background:linear-gradient(135deg,#ff2442,#ff6b2b);color:#fff;border:none;width:100%;padding:11px;}
    .uz-input{width:100%;box-sizing:border-box;border:1px solid #cbd5e1;border-radius:10px;padding:8px 10px;font-size:13px;}
    #uz-status{font-size:12px;font-weight:700;color:#4f46e5;}
  `;
  document.head.appendChild(style);

  const fab = document.createElement("button");
  fab.id = "uz-fab";
  fab.textContent = cfg.enabled ? "🇺🇿 Tarjima: ON" : "🇺🇿 Tarjima: OFF";
  document.body.appendChild(fab);

  const panel = document.createElement("div");
  panel.id = "uz-panel";
  panel.innerHTML = `
    <div style="display:flex;justify-content:space-between;align-items:center;">
      <strong style="font-size:14px;">🇺🇿 O'zbekcha Tarjima</strong>
      <button id="uz-close" style="border:none;background:#f1f5f9;border-radius:999px;width:28px;height:28px;font-weight:800;">✕</button>
    </div>
    <button id="uz-toggle" class="uz-btn ${cfg.enabled ? "toggle-on" : "toggle-off"}">
      ${cfg.enabled ? "✅ Tarjima: YOQILGAN" : "⚪ Tarjima: O'CHIQ"}
    </button>
    <div class="uz-row">
      <button id="uz-v-madina" class="uz-btn ${cfg.voice === "madina" ? "active" : ""}">👩 Ayol</button>
      <button id="uz-v-sardor" class="uz-btn ${cfg.voice === "sardor" ? "active" : ""}">👨 Erkak</button>
    </div>
    <div style="display:flex;align-items:center;gap:8px;font-size:12px;">
      <span>Asl ovoz:</span>
      <input id="uz-vol" type="range" min="0" max="40" value="${cfg.origVol}" style="flex:1;" />
      <span id="uz-vol-lbl">${cfg.origVol}%</span>
    </div>
    <div id="uz-status">Video yoqilganda avtomatik tarjima qiladi</div>
    <div class="uz-row">
      <button id="uz-dl-mp4" class="uz-btn" style="background:linear-gradient(135deg,#7c3aed,#ec4899);color:#fff;border:none;">🎬 MP4 Yuklash</button>
      <button id="uz-dl-mp3" class="uz-btn">🎵 MP3 Yuklash</button>
    </div>
    <details style="font-size:12px;">
      <summary style="cursor:pointer;font-weight:700;color:#64748b;">⚙️ Server sozlamalari</summary>
      <div style="display:flex;flex-direction:column;gap:6px;margin-top:8px;">
        <input id="uz-srv" class="uz-input" placeholder="https://server-manzili" value="${cfg.serverUrl}" />
        <input id="uz-key" class="uz-input" placeholder="ADMIN-2026" value="${cfg.accessKey}" />
        <button id="uz-save-cfg" class="uz-btn active">Saqlash</button>
      </div>
    </details>
  `;
  document.body.appendChild(panel);

  const $ = (id) => panel.querySelector(id);
  const statusEl = $("#uz-status");

  fab.onclick = () => panel.classList.toggle("open");
  $("#uz-close").onclick = () => panel.classList.remove("open");

  function setStatus(txt) {
    statusEl.textContent = txt;
  }

  function getVideoEl() {
    return document.querySelector("video.html5-main-video") || document.querySelector("video");
  }

  function getWatchVideoId() {
    try {
      const u = new URL(location.href);
      if (u.pathname === "/watch") return u.searchParams.get("v") || "";
      if (u.pathname.startsWith("/shorts/")) return u.pathname.split("/")[2] || "";
    } catch {}
    return "";
  }

  function hardStopAudio() {
    state.audio.pause();
    state.audio.removeAttribute("src");
    state.audio.load();
    state.prefetchAudio.removeAttribute("src");
    state.prefetchAudio.load();
    if (hasBridge) window.AndroidBridge.setForegroundPlayback(false, "", "");
  }

  function resetSession(newVid) {
    state.sessionId++;
    state.videoId = newVid;
    state.media = null;
    state.isUzbek = false;
    state.chunkIdx = -1;
    state.loading = false;
    state.prefetchedNext = -1;
    hardStopAudio();
    const v = getVideoEl();
    if (v) v.volume = 1.0;
  }

  function updateToggleUI() {
    const btn = $("#uz-toggle");
    btn.className = `uz-btn ${cfg.enabled ? "toggle-on" : "toggle-off"}`;
    btn.textContent = cfg.enabled ? "✅ Tarjima: YOQILGAN" : "⚪ Tarjima: O'CHIQ";
    fab.textContent = cfg.enabled ? "🇺🇿 Tarjima: ON" : "🇺🇿 Tarjima: OFF";
  }

  $("#uz-toggle").onclick = () => {
    cfg.enabled = !cfg.enabled;
    saveCfg();
    updateToggleUI();
    const v = getVideoEl();
    if (!cfg.enabled) {
      hardStopAudio();
      if (v) v.volume = 1.0;
      setStatus("Tarjima o'chirildi");
    } else if (v && !v.paused && getWatchVideoId()) {
      syncOrStartFromVideo(v);
    }
  };

  $("#uz-v-madina").onclick = () => {
    cfg.voice = "madina";
    saveCfg();
    $("#uz-v-madina").classList.add("active");
    $("#uz-v-sardor").classList.remove("active");
    const v = getVideoEl();
    if (cfg.enabled && state.media && !state.isUzbek && v) loadChunkForTime(v.currentTime, state.sessionId);
  };
  $("#uz-v-sardor").onclick = () => {
    cfg.voice = "sardor";
    saveCfg();
    $("#uz-v-sardor").classList.add("active");
    $("#uz-v-madina").classList.remove("active");
    const v = getVideoEl();
    if (cfg.enabled && state.media && !state.isUzbek && v) loadChunkForTime(v.currentTime, state.sessionId);
  };

  $("#uz-vol").oninput = (e) => {
    cfg.origVol = parseInt(e.target.value, 10) || 0;
    $("#uz-vol-lbl").textContent = `${cfg.origVol}%`;
    saveCfg();
    const v = getVideoEl();
    if (v && cfg.enabled && !state.isUzbek && !state.audio.paused) v.volume = cfg.origVol / 100;
  };

  $("#uz-save-cfg").onclick = () => {
    cfg.serverUrl = $("#uz-srv").value.trim().replace(/\/+$/, "");
    cfg.accessKey = $("#uz-key").value.trim();
    saveCfg();
    setStatus("Sozlamalar saqlandi ✅");
  };

  async function ensureInit(mySession) {
    if (state.media) return state.media;
    const url = `https://www.youtube.com/watch?v=${state.videoId}`;
    setStatus("⏳ Video tahlil qilinmoqda...");
    const m = await nativeApi("POST", "/api/init-url", { url });
    if (mySession !== state.sessionId) return null;
    state.media = m;
    if (m.is_uzbek) {
      state.isUzbek = true;
      setStatus("🇺🇿 Video o'zbek tilida — asl ovozda");
    }
    return m;
  }

  async function getChunk(mediaId, idx, voice, warm = false) {
    const k = `${mediaId}:${idx}:${voice}`;
    if (state.chunksCache.has(k)) return state.chunksCache.get(k);
    const p = nativeApi("POST", "/api/chunk", { media_id: mediaId, chunk_index: idx, voice })
      .then((res) => {
        if (warm && !res.already_uzbek && res.audio_url) {
          state.prefetchAudio.src = `${cfg.serverUrl}${res.audio_url}`;
          state.prefetchAudio.load();
        }
        return res;
      })
      .catch((e) => {
        state.chunksCache.delete(k);
        throw e;
      });
    state.chunksCache.set(k, p);
    return p;
  }

  async function loadChunkForTime(videoTimeSec, mySession) {
    if (!cfg.enabled || state.isUzbek || !state.videoId) return;
    const v = getVideoEl();
    state.loading = true;
    try {
      const m = await ensureInit(mySession);
      if (!m || mySession !== state.sessionId || state.isUzbek) {
        if (v) v.volume = 1.0;
        state.loading = false;
        return;
      }
      let idx = m.chunks.findIndex((c) => videoTimeSec >= c.start && videoTimeSec < c.end);
      if (idx < 0) idx = 0;
      const offset = Math.max(0, videoTimeSec - m.chunks[idx].start);
      state.chunkIdx = idx;
      state.prefetchedNext = -1;
      setStatus(`⏳ ${idx + 1}/${m.chunks.length}-bo'lak tayyorlanmoqda...`);
      if (v && !v.paused) v.pause();

      const res = await getChunk(m.media_id, idx, cfg.voice, false);
      if (mySession !== state.sessionId || !cfg.enabled) return;
      if (res.already_uzbek) {
        state.isUzbek = true;
        state.loading = false;
        hardStopAudio();
        setStatus("🇺🇿 Video o'zbek tilida — asl ovozda");
        if (v) { v.volume = 1.0; v.play().catch(() => {}); }
        return;
      }
      if (res.media_id && res.media_id !== m.media_id) return;

      state.loading = false;
      state.audio.src = `${cfg.serverUrl}${res.audio_url}`;
      state.audio.currentTime = offset;
      state.audio.playbackRate = v ? v.playbackRate : 1.0;
      await state.audio.play();
      if (mySession !== state.sessionId) { hardStopAudio(); return; }

      setStatus(`🎬 Tarjima faol (${idx + 1}/${m.chunks.length})`);
      if (hasBridge) window.AndroidBridge.setForegroundPlayback(true, m.title || "YouTube UZ", `Bo'lak ${idx + 1}/${m.chunks.length}`);
      if (v) {
        v.volume = cfg.origVol / 100;
        v.currentTime = m.chunks[idx].start + offset;
        v.play().catch(() => {});
      }
    } catch (err) {
      if (mySession !== state.sessionId) return;
      state.loading = false;
      setStatus(`⚠️ ${err.message}`);
    }
  }

  function syncOrStartFromVideo(v) {
    if (!cfg.enabled || state.isUzbek || state.loading) return;
    const vid = getWatchVideoId();
    if (!vid) return;
    if (vid !== state.videoId) resetSession(vid);
    const t = v.currentTime || 0;
    if (!state.media) {
      loadChunkForTime(t, state.sessionId);
      return;
    }
    const idx = state.media.chunks.findIndex((c) => t >= c.start && t < c.end);
    if (idx === -1) return;
    const off = Math.max(0, t - state.media.chunks[idx].start);
    if (idx !== state.chunkIdx || !state.audio.src) {
      loadChunkForTime(t, state.sessionId);
    } else {
      if (Math.abs((state.audio.currentTime || 0) - off) > 1.2) state.audio.currentTime = off;
      v.volume = cfg.origVol / 100;
      state.audio.playbackRate = v.playbackRate || 1.0;
      state.audio.play().catch(() => {});
    }
  }

  state.audio.addEventListener("timeupdate", () => {
    // Token-saving lazy prefetch: only chunk + 1 after 20s played
    if (!state.media || !cfg.enabled || state.isUzbek || state.audio.paused) return;
    const next = state.chunkIdx + 1;
    if (next < state.media.chunks.length && state.prefetchedNext !== next && state.audio.currentTime >= 20) {
      state.prefetchedNext = next;
      getChunk(state.media.media_id, next, cfg.voice, true).catch(() => {});
    }
  });

  state.audio.addEventListener("ended", () => {
    if (!state.media || !cfg.enabled || state.isUzbek) return;
    const next = state.chunkIdx + 1;
    if (next < state.media.chunks.length) {
      loadChunkForTime(state.media.chunks[next].start + 0.05, state.sessionId);
    }
  });

  // Export MP4 / MP3 straight to Android Downloads folder
  async function startDownload(fmt) {
    const vid = getWatchVideoId();
    if (!vid) { setStatus("Avval videoni oching"); return; }
    if (vid !== state.videoId) resetSession(vid);
    const mySession = state.sessionId;
    try {
      const m = await ensureInit(mySession);
      if (!m || mySession !== state.sessionId || state.isUzbek) return;
      const job = await nativeApi("POST", "/api/export", {
        media_id: m.media_id,
        voice: cfg.voice,
        format: fmt,
        expected_url: `https://www.youtube.com/watch?v=${vid}`,
      });
      clearInterval(state.exportTimer);
      const handle = (st) => {
        setStatus(`${st.progress || 0}% — ${st.step || ""}`);
        if (st.status === "done" && st.download_url) {
          clearInterval(state.exportTimer);
          const full = `${cfg.serverUrl}${st.download_url}`;
          if (hasBridge) window.AndroidBridge.downloadFile(full, st.filename || `dublyaj.${fmt}`);
        } else if (st.status === "error") {
          clearInterval(state.exportTimer);
        }
      };
      handle(job);
      if (job.status === "running") {
        state.exportTimer = setInterval(async () => {
          try { handle(await nativeApi("GET", `/api/export/${job.export_id}`)); }
          catch (e) { clearInterval(state.exportTimer); setStatus(`⚠️ ${e.message}`); }
        }, 2000);
      }
    } catch (e) {
      setStatus(`⚠️ ${e.message}`);
    }
  }
  $("#uz-dl-mp4").onclick = () => startDownload("mp4");
  $("#uz-dl-mp3").onclick = () => startDownload("mp3");

  // Watch YouTube SPA navigation & bind single Play/Pause listener directly on <video>
  let hookedVideo = null;
  setInterval(() => {
    const vid = getWatchVideoId();
    if (vid !== state.videoId) {
      resetSession(vid);
      if (vid && cfg.enabled) {
        const v = getVideoEl();
        if (v && !v.paused) syncOrStartFromVideo(v);
      }
    }
    const v = getVideoEl();
    if (v && v !== hookedVideo) {
      hookedVideo = v;
      v.addEventListener("play", () => syncOrStartFromVideo(v));
      v.addEventListener("pause", () => {
        if (!state.loading && !state.audio.paused) state.audio.pause();
      });
      v.addEventListener("seeked", () => {
        if (!v.paused && cfg.enabled && !state.isUzbek) syncOrStartFromVideo(v);
      });
      v.addEventListener("ratechange", () => {
        state.audio.playbackRate = v.playbackRate || 1.0;
      });
    }
  }, 500);
})();
