(() => {
  // TrustedTypes-safe YouTube <video> sensor + full mobile/SPA caption extractor (zero innerHTML, zero CSS)
  if (window.__YT_UZ_SENSOR_ACTIVE__) return;
  window.__YT_UZ_SENSOR_ACTIVE__ = true;

  let hookedVideo = null;
  let lastVideoId = "";
  let programmaticUntil = 0;

  const capturedUrls = new Map();      // videoId -> string[]
  const capturedBodies = new Map();    // videoId -> { lang, snippets }
  const capturedPlayers = new Map();   // videoId -> { title, tracks }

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

  function decodeXmlEntities(s) {
    return s
      .replace(/&#(\d+);/g, (_, n) => String.fromCharCode(Number(n)))
      .replace(/&#x([0-9a-fA-F]+);/g, (_, h) => String.fromCharCode(parseInt(h, 16)))
      .replace(/&amp;/g, "&")
      .replace(/&lt;/g, "<")
      .replace(/&gt;/g, ">")
      .replace(/&quot;/g, '"')
      .replace(/&apos;/g, "'");
  }

  function parseXmlTimedText(rawText) {
    if (!rawText || !rawText.trim().startsWith("<")) return null;
    try {
      const snippets = [];
      // Format 1: srv3 <p t="1234" d="567">...<s>word</s>...</p>
      const pRe = /<p\b([^>]*)>([\s\S]*?)<\/p>/gi;
      let m;
      while ((m = pRe.exec(rawText)) !== null) {
        const attrs = m[1];
        const inner = decodeXmlEntities(m[2].replace(/<[^>]+>/g, " ")).replace(/\s+/g, " ").trim();
        if (!inner) continue;
        const tm = /\bt="(\d+)"/.exec(attrs);
        const dm = /\bd="(\d+)"/.exec(attrs);
        if (!tm) continue;
        snippets.push({
          start: Number((Number(tm[1]) / 1000).toFixed(3)),
          duration: Number(((dm ? Number(dm[1]) : 2000) / 1000).toFixed(3)),
          text: inner,
        });
      }
      if (snippets.length > 0) return snippets;

      // Format 2: srv1 <text start="1.23" dur="4.56">...</text>
      const tRe = /<text\b([^>]*)>([\s\S]*?)<\/text>/gi;
      while ((m = tRe.exec(rawText)) !== null) {
        const attrs = m[1];
        const inner = decodeXmlEntities(m[2].replace(/<[^>]+>/g, " ")).replace(/\s+/g, " ").trim();
        if (!inner) continue;
        const sm = /\bstart="([0-9.]+)"/.exec(attrs);
        const dm = /\bdur="([0-9.]+)"/.exec(attrs);
        if (!sm) continue;
        snippets.push({
          start: Number(Number(sm[1]).toFixed(3)),
          duration: Number(Number(dm ? dm[1] : 2).toFixed(3)),
          text: inner,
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

  function recordPlayerJson(obj) {
    try {
      if (!obj || !obj.videoDetails || !obj.videoDetails.videoId) return;
      const vid = obj.videoDetails.videoId;
      const title = obj.videoDetails.title || "";
      const tracks =
        obj.captions &&
        obj.captions.playerCaptionsTracklistRenderer &&
        Array.isArray(obj.captions.playerCaptionsTracklistRenderer.captionTracks)
          ? obj.captions.playerCaptionsTracklistRenderer.captionTracks
          : [];
      if (tracks.length > 0 || !capturedPlayers.has(vid)) {
        capturedPlayers.set(vid, { title, tracks });
      }
    } catch {}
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

  // Hook fetch & XHR to capture BOTH /api/timedtext AND /youtubei/v1/player on m.youtube.com SPA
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
      } else if (reqUrl.includes("/youtubei/v1/player")) {
        p.then((resp) => {
          if (resp && resp.ok) {
            resp.clone().json().then((j) => recordPlayerJson(j)).catch(() => {});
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
    } else if (this._ytUzUrl && this._ytUzUrl.includes("/youtubei/v1/player")) {
      this.addEventListener("load", () => {
        if (this.status >= 200 && this.status < 300 && typeof this.responseText === "string") {
          try {
            recordPlayerJson(JSON.parse(this.responseText));
          } catch {}
        }
      });
    }
    return origXhrSend.apply(this, args);
  };

  function getPlayerInfo(videoId) {
    if (capturedPlayers.has(videoId) && capturedPlayers.get(videoId).tracks.length > 0) {
      return capturedPlayers.get(videoId);
    }
    try {
      const player = document.getElementById("movie_player");
      if (player && typeof player.getPlayerResponse === "function") {
        const pr = player.getPlayerResponse();
        if (pr && pr.videoDetails && pr.videoDetails.videoId === videoId) {
          recordPlayerJson(pr);
          if (capturedPlayers.has(videoId)) return capturedPlayers.get(videoId);
        }
      }
    } catch {}
    try {
      const ytPr = window.ytInitialPlayerResponse;
      if (ytPr && ytPr.videoDetails && ytPr.videoDetails.videoId === videoId) {
        recordPlayerJson(ytPr);
        if (capturedPlayers.has(videoId)) return capturedPlayers.get(videoId);
      }
    } catch {}
    return capturedPlayers.get(videoId) || { title: "", tracks: [] };
  }

  async function fetchTracksFromWatchHtml(videoId) {
    try {
      const resp = await origFetch.call(window, "/watch?v=" + encodeURIComponent(videoId), {
        credentials: "include",
      });
      if (!resp.ok) return null;
      const html = await resp.text();
      const idx = html.indexOf('"captionTracks":');
      if (idx < 0) return null;
      const start = html.indexOf("[", idx);
      if (start < 0) return null;
      let depth = 0;
      let inStr = false;
      let esc = false;
      let end = -1;
      for (let i = start; i < html.length && i < start + 60000; i++) {
        const ch = html[i];
        if (esc) {
          esc = false;
          continue;
        }
        if (ch === "\\" && inStr) {
          esc = true;
          continue;
        }
        if (ch === '"') {
          inStr = !inStr;
          continue;
        }
        if (!inStr) {
          if (ch === "[") depth++;
          else if (ch === "]") {
            depth--;
            if (depth === 0) {
              end = i + 1;
              break;
            }
          }
        }
      }
      if (end > start) {
        const tracks = JSON.parse(html.slice(start, end));
        if (Array.isArray(tracks) && tracks.length > 0) return tracks;
      }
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

  async function findFromCapturedOrPerf(videoId) {
    if (capturedBodies.has(videoId)) {
      return capturedBodies.get(videoId);
    }
    const urls = capturedUrls.get(videoId) || [];
    for (let i = urls.length - 1; i >= 0; i--) {
      const parsed = await tryFetchTimedText(urls[i]);
      if (parsed) return { lang: extractLangFromUrl(urls[i]), snippets: parsed };
    }
    try {
      const entries = performance
        .getEntriesByType("resource")
        .filter((e) => e.name.includes("/api/timedtext") && e.name.includes("v=" + videoId));
      for (let i = entries.length - 1; i >= 0; i--) {
        const parsed = await tryFetchTimedText(entries[i].name);
        if (parsed) return { lang: extractLangFromUrl(entries[i].name), snippets: parsed };
      }
    } catch {}
    return null;
  }

  async function extractTranscriptForVideo(videoId) {
    const info = getPlayerInfo(videoId);
    const title =
      info.title || document.title.replace(/\s*-\s*YouTube\s*$/i, "").trim() || "";

    // 1) Already captured timedtext response or URL
    const existing = await findFromCapturedOrPerf(videoId);
    if (existing && existing.snippets) {
      return { title, lang: existing.lang || "", snippets: existing.snippets };
    }

    // 2) Try captionTracks from player response / SPA /youtubei/v1/player / same-origin watch HTML
    let tracks = info.tracks || [];
    if (tracks.length === 0) {
      const htmlTracks = await fetchTracksFromWatchHtml(videoId);
      if (htmlTracks) tracks = htmlTracks;
    }

    const track = tracks.length > 0 ? pickTrack(tracks) : null;
    if (track && track.baseUrl) {
      const direct = await tryFetchTimedText(track.baseUrl);
      if (direct) return { title, lang: track.languageCode || "", snippets: direct };
    }

    // 3) If YouTube requires player-issued pot token, briefly toggle CC / load captions module so player fetches timedtext
    const player = document.getElementById("movie_player");
    const ccBtn =
      document.querySelector(".ytp-subtitles-button") ||
      document.querySelector('button[aria-label*="caption" i]') ||
      document.querySelector('button[aria-label*="subtit" i]');
    const wasOff = ccBtn && ccBtn.getAttribute("aria-pressed") === "false";

    try {
      if (wasOff) ccBtn.click();
      if (player && typeof player.loadModule === "function") {
        player.loadModule("captions");
        if (typeof player.setOption === "function" && track) {
          const opt = { languageCode: track.languageCode };
          if (track.vssId) opt.vssId = track.vssId;
          player.setOption("captions", "track", opt);
        }
      }
      const deadline = Date.now() + 3500;
      while (Date.now() < deadline) {
        await new Promise((r) => setTimeout(r, 250));
        const found = await findFromCapturedOrPerf(videoId);
        if (found && found.snippets) {
          return { title, lang: found.lang || (track && track.languageCode) || "", snippets: found.snippets };
        }
      }
    } catch {
    } finally {
      if (wasOff && ccBtn && ccBtn.getAttribute("aria-pressed") === "true") {
        try { ccBtn.click(); } catch {}
      }
    }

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
