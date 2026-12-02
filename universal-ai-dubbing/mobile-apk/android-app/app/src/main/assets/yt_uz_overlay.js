(() => {
  // TrustedTypes-safe minimal YouTube <video> sensor (zero innerHTML, zero CSS, zero network calls)
  if (window.__YT_UZ_SENSOR_ACTIVE__) return;
  window.__YT_UZ_SENSOR_ACTIVE__ = true;

  let hookedVideo = null;
  let lastVideoId = "";
  let programmaticUntil = 0;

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
