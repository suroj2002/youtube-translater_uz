(() => {
  // TrustedTypes-safe YouTube <video> sensor + client-side caption extractor (zero innerHTML, zero CSS)
  if (window.__YT_UZ_SENSOR_ACTIVE__) return;
  window.__YT_UZ_SENSOR_ACTIVE__ = true;

  let hookedVideo = null;
  let lastVideoId = "";
  let programmaticUntil = 0;

  const capturedUrls = new Map();   // videoId -> string[]
  const capturedBodies = new Map(); // videoId -> { lang, snippets }

  function extractVideoIdFromUrl(rawUrl) {
    try {
      const u = new URL(rawUrl, location.origin);
      return u.searchParams.get("v") || "";
    } catch {
      return "";
    }
  }

  function extractLangFromUrl(rawUrl) {
    try {
      const u = new URL(rawUrl, location.origin);
      return u.searchParams.get("lang") || "";
    } catch {
      return "";
    }
  }

  function parseJson3(rawText) {
    if (!rawText || !rawText.trim()) return null;
    try {
      const data = JSON.parse(rawText);
      const events = data.events || [];
      const snippets = [];
      for (const ev of events) {
        if (!Array.isArray(ev.segs)) continue;
        const text = ev.segs.map((s) => s.utf8 || "").join("").replace(/\s+/g, " ").trim();
        if (!text) continue;
        snippets.push({
          start: Number(((ev.tStartMs || 0) / 1000).toFixed(3)),
          duration: Number(((ev.dDurationMs || 2000) / 1000).toFixed(3)),
          text,
        });
      }
      return snippets.length > 0 ? snippets : null;
    } catch {
      return null;
    }
  }

  function parseXmlTimedText(rawText) {
    if (!rawText || !rawText.trim().startsWith("<")) return null;
    try {
      const doc = new DOMParser().parseFromString(rawText, "text/xml");
      const snippets = [];
      const pNodes = doc.querySelectorAll("p");
      if (pNodes.length > 0) {
        for (const p of pNodes) {
          const text = (p.textContent || "").replace(/\s+/g, " ").trim();
          if (!text) continue;
          const tMs = Number(p.getAttribute("t") || 0);
          const dMs = Number(p.getAttribute("d") || 2000);
          snippets.push({
            start: Number((tMs / 1000).toFixed(3)),
            duration: Number((dMs / 1000).toFixed(3)),
            text,
          });
        }
        return snippets.length > 0 ? snippets : null;
      }
      const tNodes = doc.querySelectorAll("text");
      for (const t of tNodes) {
        const text = (t.textContent || "").replace(/\s+/g, " ").trim();
        if (!text) continue;
        snippets.push({
          start: Number(Number(t.getAttribute("start") || 0).toFixed(3)),
          duration: Number(Number(t.getAttribute("dur") || 2).toFixed(3)),
          text,
        });
      }
      return snippets.length > 0 ? snippets : null;
    } catch {
      return null;
    }
  }

  function parseTimedText(rawText) {
    return parseJson3(rawText) || parseXmlTimedText(rawText);
  }

  function recordTimedTextUrl(rawUrl) {
    if (!rawUrl || !rawUrl.includes("/api/timedtext")) return;
    const vid = extractVideoIdFromUrl(rawUrl);
    if (!vid) return;
    const list = capturedUrls.get(vid) || [];
    if (!list.includes(rawUrl)) {
      list.push(rawUrl);
      capturedUrls.set(vid, list);
    }
  }

  // Capture YouTube's native /api/timedtext requests inside WebView
  const origFetch = window.fetch;
  if (typeof origFetch === "function") {
    window.fetch = function (...args) {
      const reqUrl = typeof args[0] === "string" ? args[0] : (args[0] && args[0].url) || "";
      if (reqUrl.includes("/api/timedtext")) recordTimedTextUrl(reqUrl);
      const p = origFetch.apply(this, args);
      if (reqUrl.includes("/api/timedtext")) {
        p.then((resp) => {
          if (resp && resp.ok) {
            resp.clone().text().then((txt) => {
              const parsed = parseTimedText(txt);
              const vid = extractVideoIdFromUrl(reqUrl);
              if (parsed && vid) {
                capturedBodies.set(vid, { lang: extractLangFromUrl(reqUrl), snippets: parsed });
              }
            }).catch(() => {});
          }
        }).catch(() => {});
      }
      return p;
    };
  }

  const origXhrOpen = XMLHttpRequest.prototype.open;
  const origXhrSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (method, url, ...rest) {
    this._ytUzUrl = typeof url === "string" ? url : "";
    if (this._ytUzUrl.includes("/api/timedtext")) recordTimedTextUrl(this._ytUzUrl);
    return origXhrOpen.call(this, method, url, ...rest);
  };
  XMLHttpRequest.prototype.send = function (...args) {
    if (this._ytUzUrl && this._ytUzUrl.includes("/api/timedtext")) {
      const reqUrl = this._ytUzUrl;
      this.addEventListener("load", () => {
        if (this.status >= 200 && this.status < 300 && typeof this.responseText === "string") {
          const parsed = parseTimedText(this.responseText);
          const vid = extractVideoIdFromUrl(reqUrl);
          if (parsed && vid) {
            capturedBodies.set(vid, { lang: extractLangFromUrl(reqUrl), snippets: parsed });
          }
        }
      });
    }
    return origXhrSend.apply(this, args);
  };

  function getPlayerResponse(videoId) {
    try {
      const player = document.getElementById("movie_player");
      if (player && typeof player.getPlayerResponse === "function") {
        const pr = player.getPlayerResponse();
        if (pr && pr.videoDetails && pr.videoDetails.videoId === videoId) return pr;
      }
    } catch {}
    try {
      const ytPr = window.ytInitialPlayerResponse;
      if (ytPr && ytPr.videoDetails && ytPr.videoDetails.videoId === videoId) return ytPr;
    } catch {}
    return null;
  }

  function pickTrack(tracks) {
    return (
      tracks.find((t) => ["en", "ru"].includes(t.languageCode) && t.kind !== "asr") ||
      tracks.find((t) => ["en", "ru"].includes(t.languageCode)) ||
      tracks.find((t) => t.kind !== "asr") ||
      tracks[0]
    );
  }

  async function tryFetchTimedText(rawUrl) {
    try {
      const u = new URL(rawUrl, location.origin);
      u.searchParams.set("fmt", "json3");
      const resp = await origFetch.call(window, u.toString(), { credentials: "include" });
      if (resp.ok) {
        const parsed = parseTimedText(await resp.text());
        if (parsed) return parsed;
      }
      const resp2 = await origFetch.call(window, rawUrl, { credentials: "include" });
      if (!resp2.ok) return null;
      return parseTimedText(await resp2.text());
    } catch {
      return null;
    }
  }

  async function extractTranscriptForVideo(videoId) {
    const pr = getPlayerResponse(videoId);
    const title = (pr && pr.videoDetails && pr.videoDetails.title) || document.title.replace(/\s*-\s*YouTube\s*$/i, "").trim() || "";

    if (capturedBodies.has(videoId)) {
      const hit = capturedBodies.get(videoId);
      return { title, lang: hit.lang || "", snippets: hit.snippets };
    }

    const urls = capturedUrls.get(videoId) || [];
    for (let i = urls.length - 1; i >= 0; i--) {
      const parsed = await tryFetchTimedText(urls[i]);
      if (parsed) return { title, lang: extractLangFromUrl(urls[i]), snippets: parsed };
    }

    const tracks =
      pr &&
      pr.captions &&
      pr.captions.playerCaptionsTracklistRenderer &&
      Array.isArray(pr.captions.playerCaptionsTracklistRenderer.captionTracks)
        ? pr.captions.playerCaptionsTracklistRenderer.captionTracks
        : null;

    if (tracks && tracks.length > 0) {
      const track = pickTrack(tracks);
      if (track && track.baseUrl) {
        const parsed = await tryFetchTimedText(track.baseUrl);
        if (parsed) return { title, lang: track.languageCode || "", snippets: parsed };
      }
    }

    // Fallback: inspect performance entries for any timedtext request
    try {
      const entries = performance
        .getEntriesByType("resource")
        .filter((e) => e.name.includes("/api/timedtext") && e.name.includes("v=" + videoId));
      for (let i = entries.length - 1; i >= 0; i--) {
        const parsed = await tryFetchTimedText(entries[i].name);
        if (parsed) return { title, lang: extractLangFromUrl(entries[i].name), snippets: parsed };
      }
    } catch {}

    return { title, lang: "", snippets: null };
  }

  window.__ytUzFetchTranscript = function (videoId) {
    if (typeof window.AndroidBridge === "undefined") return;
    extractTranscriptForVideo(videoId)
      .then((res) => {
        const jsonStr = res.snippets && res.snippets.length > 0 ? JSON.stringify(res.snippets) : "";
        try {
          window.AndroidBridge.onTranscriptReady(videoId, res.title || "", res.lang || "", jsonStr);
        } catch {}
      })
      .catch(() => {
        try {
          window.AndroidBridge.onTranscriptReady(videoId, "", "", "");
        } catch {}
      });
  };

  function parseVideoId() {
    try {
      const u = new URL(location.href);
      if (u.pathname === "/watch") return u.searchParams.get("v") || "";
      if (u.pathname.startsWith("/shorts/")) return (u.pathname.split("/")[2] || "").trim();
    } catch {}
    return "";
  }

  function findVideo() {
    return document.querySelector("video.html5-main-video") || document.querySelector("video");
  }

  window.__ytUzControlVideo = function (cmd, arg) {
    const v = findVideo();
    if (!v) return;
    programmaticUntil = Date.now() + 650;
    try {
      if (cmd === "pause") {
        v.pause();
      } else if (cmd === "playAt") {
        if (typeof arg === "number" && arg >= 0 && Math.abs((v.currentTime || 0) - arg) > 1.2) {
          v.currentTime = arg;
        }
        v.play().catch(() => {});
      } else if (cmd === "volume") {
        v.muted = false;
        v.volume = Math.max(0, Math.min(1, Number(arg) || 0));
      } else if (cmd === "seek") {
        if (typeof arg === "number") v.currentTime = arg;
      }
    } catch {}
  };

  function emit(type, v) {
    if (typeof window.AndroidBridge === "undefined") return;
    const vid = parseVideoId();
    const cur = v ? Number(v.currentTime || 0) : 0;
    const rate = v ? Number(v.playbackRate || 1) : 1;
    const paused = v ? !!v.paused : true;
    try {
      window.AndroidBridge.onVideoEvent(type, vid, cur, rate, paused);
    } catch {}
  }

  setInterval(() => {
    const vid = parseVideoId();
    const v = findVideo();
    const adPlaying = !!document.querySelector(".ad-showing");
    if (vid !== lastVideoId) {
      lastVideoId = vid;
      emit("video_change", v);
    }
    if (adPlaying) return;

    if (v && v !== hookedVideo) {
      hookedVideo = v;
      v.addEventListener("play", () => {
        if (Date.now() < programmaticUntil || document.querySelector(".ad-showing")) return;
        emit("play", v);
      });
      v.addEventListener("pause", () => {
        if (Date.now() < programmaticUntil || document.querySelector(".ad-showing")) return;
        emit("pause", v);
      });
      v.addEventListener("seeked", () => {
        if (Date.now() < programmaticUntil || document.querySelector(".ad-showing")) return;
        emit("seeked", v);
      });
      v.addEventListener("ratechange", () => {
        emit("ratechange", v);
      });
      if (vid && !v.paused) {
        emit("play", v);
      }
    }
    if (vid && v && !v.paused && Date.now() >= programmaticUntil) {
      emit("tick", v);
    }
  }, 450);
})();
