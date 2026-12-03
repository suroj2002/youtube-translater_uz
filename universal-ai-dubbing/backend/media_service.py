"""Universal media ingestion (yt-dlp URL + local upload) and smart ~60s chunking."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import os
import re
import subprocess
import time
import uuid
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import aiofiles
import yt_dlp
from fastapi import HTTPException, UploadFile
from youtube_transcript_api import YouTubeTranscriptApi
from youtube_transcript_api._errors import (
    IpBlocked,
    NoTranscriptFound,
    RequestBlocked,
    YouTubeTranscriptApiException,
)
from yt_dlp.utils import DownloadError

from database import BASE_DIR, get_media_job, save_media_job

ALLOWED_EXTENSIONS = {".mp4", ".mov", ".mkv", ".webm", ".mp3", ".m4a", ".wav", ".ogg"}
YOUTUBE_HOSTS = {
    "youtube.com",
    "www.youtube.com",
    "m.youtube.com",
    "youtu.be",
    "music.youtube.com",
}
DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

_SILENCE_START_RE = re.compile(r"silence_start:\s*([0-9.]+)")
_SILENCE_END_RE = re.compile(r"silence_end:\s*([0-9.]+)")

_locks: dict[str, asyncio.Lock] = {}
_yt_search_cache: dict[tuple[str, int], tuple[float, list[dict]]] = {}
_yt_details_cache: dict[str, tuple[float, dict]] = {}
_YT_CACHE_TTL_SEC = 600.0


def get_youtube_video_details(url: str) -> dict:
    """Fetch YouTube video views, likes, description, and top comments via yt-dlp."""
    clean_url = (url or "").strip()
    now = time.monotonic()
    cached = _yt_details_cache.get(clean_url)
    if cached and (now - cached[0]) < 900.0:
        return cached[1]

    ydl_opts: dict = {
        "skip_download": True,
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        "getcomments": True,
        "extractor_args": {
            "youtube": {
                "max_comments": ["20", "20", "0", "0"],
                "comment_sort": ["top"],
            }
        },
        "socket_timeout": 15,
    }
    cookies_file = _resolve_cookies_file()
    if cookies_file is not None:
        ydl_opts["cookiefile"] = str(cookies_file)

    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(clean_url, download=False) or {}

    raw_comments = info.get("comments") or []
    comments: list[dict] = []
    for c in raw_comments[:20]:
        if not isinstance(c, dict):
            continue
        txt = (c.get("text") or "").strip()
        if not txt:
            continue
        comments.append(
            {
                "author": c.get("author") or "Foydalanuvchi",
                "avatar": c.get("author_thumbnail") or "",
                "text": txt,
                "likes": c.get("like_count") or 0,
                "time_text": c.get(" _time_text") or c.get("_time_text") or "",
            }
        )

    result = {
        "title": info.get("title") or "",
        "channel": info.get("channel") or info.get("uploader") or "YouTube",
        "channel_followers": info.get("channel_follower_count"),
        "view_count": info.get("view_count") or 0,
        "like_count": info.get("like_count") or 0,
        "description": (info.get("description") or "")[:1500],
        "comments": comments,
    }
    _yt_details_cache[clean_url] = (now, result)
    return result


def search_youtube_videos(query: str, limit: int = 16) -> list[dict]:
    """Search YouTube videos via yt-dlp flat extraction with 10-minute RAM cache."""
    clean_q = (query or "").strip() or "popular technology education tutorials"
    cache_key = (clean_q.lower(), limit)
    now = time.monotonic()
    cached = _yt_search_cache.get(cache_key)
    if cached and (now - cached[0]) < _YT_CACHE_TTL_SEC:
        return cached[1]

    ydl_opts: dict = {
        "extract_flat": "in_playlist",
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
        "socket_timeout": 15,
    }
    cookies_file = _resolve_cookies_file()
    if cookies_file is not None:
        ydl_opts["cookiefile"] = str(cookies_file)

    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(f"ytsearch{limit}:{clean_q}", download=False)

    entries = (info or {}).get("entries") or []
    results: list[dict] = []
    for item in entries:
        if not item:
            continue
        vid = (item.get("id") or "").strip()
        title = (item.get("title") or "").strip()
        if not vid or not title or len(vid) != 11:
            continue
        thumbs = item.get("thumbnails") or []
        thumb_url = (
            thumbs[-1].get("url")
            if thumbs and isinstance(thumbs[-1], dict) and thumbs[-1].get("url")
            else f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg"
        )
        results.append(
            {
                "video_id": vid,
                "title": title,
                "url": f"https://www.youtube.com/watch?v={vid}",
                "thumbnail": thumb_url,
                "channel": item.get("channel") or item.get("uploader") or "YouTube",
                "duration": item.get("duration"),
                "view_count": item.get("view_count"),
            }
        )

    _yt_search_cache[cache_key] = (now, results)
    return results


def get_media_lock(media_id: str) -> asyncio.Lock:
    """Return a per-media asyncio.Lock so concurrent requests serialize cleanly."""
    lock = _locks.get(media_id)
    if lock is None:
        lock = asyncio.Lock()
        _locks[media_id] = lock
    return lock


def get_storage_dirs() -> tuple[Path, Path]:
    """Ensure storage/sources and storage/chunks directories exist and return them."""
    root = Path(os.getenv("STORAGE_DIR", str(BASE_DIR / "storage")))
    sources_dir = root / "sources"
    chunks_dir = root / "chunks"
    sources_dir.mkdir(parents=True, exist_ok=True)
    chunks_dir.mkdir(parents=True, exist_ok=True)
    return sources_dir, chunks_dir


def _resolve_cookies_file() -> Path | None:
    """Return Path to cookies.txt (from YOUTUBE_COOKIES_B64 env var or local cookies.txt)."""
    b64 = os.getenv("YOUTUBE_COOKIES_B64", "").strip()
    if b64:
        decoded_path = Path("/tmp/yt_uz_cookies.txt")
        try:
            raw_bytes = base64.b64decode(b64)
            if raw_bytes:
                decoded_path.write_bytes(raw_bytes)
                return decoded_path
        except Exception:
            pass

    raw = os.getenv("COOKIES_FILE", "cookies.txt").strip()
    if not raw:
        return None
    p = Path(raw)
    if not p.is_absolute():
        p = BASE_DIR / p
    if p.is_file() and p.stat().st_size > 0:
        return p
    return None


def _build_yt_dlp_client_attempts() -> list[dict]:
    """Return anti-bot yt-dlp extractor_args attempts ordered from most cloud-resilient."""
    return [
        {"youtube": {"player_client": ["android_vr", "tv_embedded", "ios", "mweb", "web"]}},
        {"youtube": {"player_client": ["tv_embedded", "android_vr"]}},
        {},
    ]


def convert_to_mono_16k_mp3(input_path: Path, output_path: Path) -> None:
    """Extract mono 16kHz 64kbps MP3 audio suitable for Groq Whisper."""
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(input_path),
        "-vn",
        "-ac",
        "1",
        "-ar",
        "16000",
        "-c:a",
        "libmp3lame",
        "-b:a",
        "64k",
        str(output_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not output_path.is_file() or output_path.stat().st_size == 0:
        err = (proc.stderr or "").strip() or "noma'lum ffmpeg xatosi"
        raise RuntimeError(f"Audioni ajratib bo'lmadi: {err}")


def probe_duration_sec(audio_path: Path) -> float:
    """Return exact duration in seconds using ffprobe."""
    cmd = [
        "ffprobe",
        "-v",
        "error",
        "-show_entries",
        "format=duration",
        "-of",
        "default=noprint_wrappers=1:nokey=1",
        str(audio_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError("Audio davomiyligini aniqlab bo'lmadi")
    try:
        dur = float((proc.stdout or "").strip())
    except ValueError as exc:
        raise RuntimeError("Audio davomiyligi yaroqsiz") from exc
    if dur <= 0:
        raise RuntimeError("Audio fayl bo'sh yoki davomiyligi 0 soniya")
    return dur


def detect_silence_midpoints(audio_path: Path, duration_sec: float) -> list[float]:
    """Detect natural pause midpoints in audio via ffmpeg silencedetect."""
    cmd = [
        "ffmpeg",
        "-hide_banner",
        "-nostats",
        "-i",
        str(audio_path),
        "-af",
        "silencedetect=noise=-35dB:d=0.35",
        "-f",
        "null",
        "-",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    stderr = proc.stderr or ""

    midpoints: list[float] = []
    cur_start: float | None = None
    for line in stderr.splitlines():
        m_start = _SILENCE_START_RE.search(line)
        if m_start:
            cur_start = float(m_start.group(1))
            continue
        m_end = _SILENCE_END_RE.search(line)
        if m_end:
            end_val = float(m_end.group(1))
            start_val = cur_start if cur_start is not None else max(0.0, end_val - 0.35)
            midpoints.append((start_val + end_val) / 2.0)
            cur_start = None

    if cur_start is not None and cur_start < duration_sec:
        midpoints.append((cur_start + duration_sec) / 2.0)

    midpoints.sort()
    return midpoints


def smart_chunk_audio(audio_path: Path) -> tuple[float, list[dict]]:
    """Split audio into ~55-65s chunks aligned to the nearest natural pause."""
    duration_sec = probe_duration_sec(audio_path)
    total = round(duration_sec, 2)

    if duration_sec <= 65.0:
        return total, [{"index": 0, "start": 0.0, "end": total}]

    midpoints = detect_silence_midpoints(audio_path, duration_sec)
    raw_ranges: list[tuple[float, float]] = []
    cur = 0.0

    while duration_sec - cur > 65.0:
        target = cur + 60.0
        # Primary window: 55-65s from current chunk start
        primary = [m for m in midpoints if (cur + 55.0) <= m <= (cur + 65.0)]
        if primary:
            cut = min(primary, key=lambda m: abs(m - target))
        else:
            # Fallback window: 45-70s without leaving a tiny tail
            upper = min(cur + 70.0, duration_sec - 5.0)
            secondary = [m for m in midpoints if (cur + 45.0) <= m <= upper]
            cut = min(secondary, key=lambda m: abs(m - target)) if secondary else target

        raw_ranges.append((cur, cut))
        cur = cut

    tail_len = duration_sec - cur
    if tail_len > 0:
        if raw_ranges and tail_len < 8.0 and (duration_sec - raw_ranges[-1][0]) <= 68.0:
            raw_ranges[-1] = (raw_ranges[-1][0], duration_sec)
        else:
            raw_ranges.append((cur, duration_sec))

    chunks = [
        {"index": idx, "start": round(s, 2), "end": round(e, 2)}
        for idx, (s, e) in enumerate(raw_ranges)
    ]
    return total, chunks


def _format_job_response(job: dict) -> dict:
    """Format a media_jobs record into the standard API response payload."""
    _, chunks_dir = get_storage_dirs()
    is_uz = (chunks_dir / f"{job['media_id']}_is_uzbek.flag").is_file()
    public_chunks = [
        {"index": int(c["index"]), "start": float(c["start"]), "end": float(c["end"])}
        for c in (job.get("chunks") or [])
    ]
    return {
        "media_id": job["media_id"],
        "source_type": job["source_type"],
        "title": job["title"],
        "duration": float(job["duration_sec"]),
        "chunks": public_chunks,
        "source_url": job.get("source_url") or "",
        "is_uzbek": is_uz,
    }


_NON_SPEECH_SUB_RE = re.compile(
    r"^[\[\(♪♫\s]*([♪♫]+|music|musiqa|applause|laughter)[\]\)\s♪♫]*$",
    re.IGNORECASE,
)


def _extract_youtube_video_id(url: str) -> str:
    """Extract 11-char YouTube video ID from standard watch, short, embed, or youtu.be URLs."""
    parsed = urlparse((url or "").strip())
    host = (parsed.hostname or "").lower()
    parts = [p for p in parsed.path.split("/") if p]
    if host.endswith("youtu.be") and parts:
        return parts[0].strip()
    q_v = parse_qs(parsed.query).get("v")
    if q_v and q_v[0]:
        return q_v[0].strip()
    for marker in ("shorts", "embed", "live"):
        if marker in parts:
            idx = parts.index(marker)
            if idx + 1 < len(parts):
                return parts[idx + 1].strip()
    return ""


def _normalize_raw_snippets(raw_items: list[dict]) -> list[dict]:
    """Clean and normalize raw subtitle snippets into [{start, duration, text}]."""
    cleaned: list[dict] = []
    for item in raw_items or []:
        if not isinstance(item, dict):
            continue
        text = " ".join(str(item.get("text", "")).split())
        if not text or _NON_SPEECH_SUB_RE.match(text):
            continue
        try:
            start = max(0.0, float(item.get("start", 0.0)))
            dur = max(0.1, float(item.get("duration", 2.0)))
        except (TypeError, ValueError):
            continue
        cleaned.append({"start": round(start, 3), "duration": round(dur, 3), "text": text})
    cleaned.sort(key=lambda x: x["start"])
    return cleaned


def _fetch_youtube_transcript(video_id: str) -> tuple[str, list[dict]]:
    """Fetch YouTube captions via youtube-transcript-api ONLY (never downloads audio)."""
    if not video_id:
        raise RuntimeError("YouTube video ID aniqlanmadi")

    api = YouTubeTranscriptApi()
    try:
        transcript_list = api.list(video_id)
    except (RequestBlocked, IpBlocked) as exc:
        raise RuntimeError(
            "YouTube server IP dan subtitr so'rovini vaqtincha chekladi. "
            "Android ilova (YouTube UZ AI APK) orqali oching — u subtitrni to'g'ridan-to'g'ri telefoningizdan oladi."
        ) from exc
    except YouTubeTranscriptApiException as exc:
        raise RuntimeError("Bu YouTube videoda tayyor subtitr topilmadi") from exc

    try:
        transcript = transcript_list.find_transcript(["en", "ru", "en-US", "en-GB", "ru-RU"])
    except NoTranscriptFound:
        available = list(transcript_list)
        if not available:
            raise RuntimeError("Bu YouTube videoda tayyor subtitr topilmadi")
        manual = next((t for t in available if not t.is_generated), None)
        transcript = manual or available[0]

    lang_code = str(getattr(transcript, "language_code", "") or "").strip().lower()
    try:
        raw_items = transcript.fetch().to_raw_data()
    except (RequestBlocked, IpBlocked) as exc:
        raise RuntimeError(
            "YouTube server IP dan subtitr so'rovini vaqtincha chekladi. "
            "Android ilova (YouTube UZ AI APK) orqali oching."
        ) from exc
    except YouTubeTranscriptApiException as exc:
        raise RuntimeError("Bu YouTube videoda tayyor subtitr topilmadi") from exc

    cleaned = _normalize_raw_snippets(raw_items)
    if not cleaned:
        raise RuntimeError("Bu YouTube videoda tayyor subtitr bo'sh")
    return lang_code, cleaned


def build_subtitle_chunks(
    snippets: list[dict],
    detected_lang: str = "",
    target_sec: float = 60.0,
    max_sec: float = 75.0,
) -> tuple[float, list[dict]]:
    """Group subtitle snippets into ~60s chunks with relative ~4-7.5s dubbing phrases."""
    if not snippets:
        raise RuntimeError("Subtitr matni bo'sh")

    total_dur = max(
        (s["start"] + max(0.5, s["duration"]) for s in snippets),
        default=60.0,
    )
    total_dur = round(max(1.0, total_dur), 2)

    # First partition snippets into ~60s buckets
    buckets: list[tuple[float, float, list[dict]]] = []
    cur_start = 0.0
    cur_items: list[dict] = []

    for snip in snippets:
        s_start = float(snip["start"])
        s_end = s_start + max(0.25, float(snip["duration"]))
        if cur_items and (s_start - cur_start) >= target_sec:
            prev_text = cur_items[-1]["text"]
            reached_max = (s_start - cur_start) >= max_sec
            if reached_max or prev_text.endswith((".", "!", "?", "…")):
                chunk_end = max(cur_start + 1.0, s_start)
                buckets.append((cur_start, chunk_end, cur_items))
                cur_start = chunk_end
                cur_items = []
        cur_items.append({"start": s_start, "end": s_end, "text": snip["text"]})

    if cur_items:
        last_end = max(total_dur, cur_items[-1]["end"])
        buckets.append((cur_start, round(last_end, 2), cur_items))

    chunks: list[dict] = []
    for idx, (c_start, c_end, items) in enumerate(buckets):
        c_dur = max(1.0, c_end - c_start)
        rel_segs: list[dict] = []
        for it in items:
            rs = max(0.0, min(c_dur, it["start"] - c_start))
            re_ = max(rs + 0.25, min(c_dur, it["end"] - c_start))
            rel_segs.append({"start": round(rs, 2), "end": round(re_, 2), "text": it["text"]})

        # Merge short consecutive caption lines into natural ~4-7.5s dubbing phrases
        merged: list[dict] = []
        for seg in rel_segs:
            if (
                merged
                and (seg["end"] - merged[-1]["start"]) <= 7.5
                and (seg["start"] - merged[-1]["end"]) <= 0.75
                and (
                    (merged[-1]["end"] - merged[-1]["start"]) < 3.5
                    or not merged[-1]["text"].endswith((".", "!", "?"))
                )
            ):
                merged[-1]["end"] = seg["end"]
                merged[-1]["text"] = f"{merged[-1]['text']} {seg['text']}".strip()
            else:
                merged.append(seg)

        chunks.append(
            {
                "index": idx,
                "start": round(c_start, 2),
                "end": round(c_end, 2),
                "lang": detected_lang,
                "segments": merged,
            }
        )

    return total_dur, chunks


def _prepare_youtube_subtitle_job(
    url: str,
    media_id: str,
    client_transcript: list[dict] | None = None,
    client_title: str | None = None,
    client_language: str | None = None,
) -> dict:
    """Prepare a YouTube dubbing job purely from captions (zero YouTube audio download)."""
    _, chunks_dir = get_storage_dirs()
    video_id = _extract_youtube_video_id(url)

    lang_code = (client_language or "").strip().lower()
    snippets = _normalize_raw_snippets(client_transcript or [])

    if not snippets:
        fetched_lang, snippets = _fetch_youtube_transcript(video_id)
        if not lang_code:
            lang_code = fetched_lang

    is_uzbek_meta = lang_code == "uz" or lang_code.startswith("uz-")
    if is_uzbek_meta:
        (chunks_dir / f"{media_id}_is_uzbek.flag").write_text("uz", encoding="utf-8")

    title = (client_title or "").strip() or (f"YouTube ({video_id})" if video_id else url)
    duration_sec, chunks = build_subtitle_chunks(snippets, detected_lang=lang_code)

    return save_media_job(
        media_id=media_id,
        source_type="youtube",
        title=title,
        duration_sec=duration_sec,
        source_audio_path="",
        chunks=chunks,
        source_url=url,
    )


def _download_and_prepare_url(url: str, media_id: str, source_type: str) -> dict:
    """Download audio stream with yt-dlp, convert to mono 16kHz MP3, and chunk."""
    sources_dir, chunks_dir = get_storage_dirs()
    target_mp3 = sources_dir / f"{media_id}.mp3"
    tmp_prefix = f"tmp_{media_id}_{uuid.uuid4().hex[:6]}"
    outtmpl = str(sources_dir / f"{tmp_prefix}.%(ext)s")

    ydl_opts: dict = {
        "format": "bestaudio/best",
        "outtmpl": outtmpl,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "retries": 3,
        "fragment_retries": 3,
        "socket_timeout": 30,
        "http_headers": {"User-Agent": DEFAULT_USER_AGENT},
    }
    cookies_file = _resolve_cookies_file()
    if cookies_file is not None:
        ydl_opts["cookiefile"] = str(cookies_file)

    is_uzbek_meta = False
    title = url
    last_dl_err: Exception | None = None
    attempts = _build_yt_dlp_client_attempts() if source_type == "youtube" else [{}]

    try:
        for extractor_args in attempts:
            opts = dict(ydl_opts)
            if extractor_args:
                opts["extractor_args"] = extractor_args
                # Avoid forcing desktop User-Agent onto mobile/TV/VR innertube clients
                opts.pop("http_headers", None)
            try:
                with yt_dlp.YoutubeDL(opts) as ydl:
                    info = ydl.extract_info(url, download=True)
                    if not info:
                        raise RuntimeError("Havola bo'yicha ma'lumot olinmadi")
                    title = (info.get("title") or "").strip() or url
                    lang = str(info.get("language") or "").strip().lower()
                    if lang == "uz" or lang.startswith("uz-"):
                        is_uzbek_meta = True
                last_dl_err = None
                break
            except Exception as exc:
                last_dl_err = exc
                for leftover in sources_dir.glob(f"{tmp_prefix}.*"):
                    leftover.unlink(missing_ok=True)

        if last_dl_err is not None:
            raise last_dl_err

        downloaded = sorted(sources_dir.glob(f"{tmp_prefix}.*"))
        if not downloaded:
            raise RuntimeError("Audio oqim yuklab olinmadi")

        convert_to_mono_16k_mp3(downloaded[0], target_mp3)
    finally:
        for leftover in sources_dir.glob(f"{tmp_prefix}.*"):
            leftover.unlink(missing_ok=True)

    if is_uzbek_meta:
        (chunks_dir / f"{media_id}_is_uzbek.flag").write_text("uz", encoding="utf-8")

    duration_sec, chunks = smart_chunk_audio(target_mp3)
    return save_media_job(
        media_id=media_id,
        source_type=source_type,
        title=title,
        duration_sec=duration_sec,
        source_audio_path=str(target_mp3),
        chunks=chunks,
        source_url=url,
    )


async def process_url_media(
    url: str,
    client_transcript: list[dict] | None = None,
    client_title: str | None = None,
    client_language: str | None = None,
) -> dict:
    """Ingest YouTube via captions only (zero audio download) or generic URL via yt-dlp."""
    clean_url = (url or "").strip()
    parsed = urlparse(clean_url)
    if parsed.scheme not in {"http", "https"} or not parsed.netloc:
        raise HTTPException(status_code=400, detail="To'g'ri http/https havola kiriting")

    host = (parsed.hostname or "").lower()
    is_youtube = host in YOUTUBE_HOSTS or host.endswith(".youtube.com")
    source_type = "youtube" if is_youtube else "url"

    if is_youtube:
        vid = _extract_youtube_video_id(clean_url)
        canonical_key = f"yt_subs:{vid}" if vid else f"yt_subs:{clean_url}"
        media_id = hashlib.sha256(canonical_key.encode("utf-8")).hexdigest()[:16]
    else:
        media_id = hashlib.sha256(clean_url.encode("utf-8")).hexdigest()[:16]

    async with get_media_lock(media_id):
        existing = await asyncio.to_thread(get_media_job, media_id)
        if existing and existing["chunks"]:
            is_cached_subs = any(isinstance(c, dict) and "segments" in c for c in existing["chunks"])
            if is_cached_subs:
                return _format_job_response(existing)
            if existing["source_audio_path"] and Path(existing["source_audio_path"]).is_file():
                return _format_job_response(existing)

        try:
            if is_youtube:
                job = await asyncio.to_thread(
                    _prepare_youtube_subtitle_job,
                    clean_url,
                    media_id,
                    client_transcript,
                    client_title,
                    client_language,
                )
            else:
                job = await asyncio.to_thread(_download_and_prepare_url, clean_url, media_id, source_type)
        except DownloadError as exc:
            raise HTTPException(status_code=400, detail=f"Havoladan media yuklab bo'lmadi: {exc}") from exc
        except RuntimeError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"Media qayta ishlashda xatolik: {exc}") from exc

        return _format_job_response(job)


def _convert_and_chunk_upload(temp_upload_path: Path, media_id: str, title: str) -> dict:
    """Convert uploaded local media to mono 16kHz MP3, chunk, and save to SQLite."""
    sources_dir, _ = get_storage_dirs()
    target_mp3 = sources_dir / f"{media_id}.mp3"
    convert_to_mono_16k_mp3(temp_upload_path, target_mp3)
    duration_sec, chunks = smart_chunk_audio(target_mp3)
    return save_media_job(
        media_id=media_id,
        source_type="upload",
        title=title,
        duration_sec=duration_sec,
        source_audio_path=str(target_mp3),
        chunks=chunks,
    )


async def process_upload_media(file: UploadFile) -> dict:
    """Stream-upload a local video/audio file, enforce MAX_UPLOAD_MB, extract mono 16kHz MP3, and chunk."""
    orig_name = (file.filename or "").strip()
    suffix = Path(orig_name).suffix.lower()
    if suffix not in ALLOWED_EXTENSIONS:
        allowed_str = ", ".join(sorted(ALLOWED_EXTENSIONS))
        raise HTTPException(
            status_code=400,
            detail=f"Qo'llab-quvvatlanmaydigan fayl turi ({suffix or 'nomalum'}). Ruxsat etilgan: {allowed_str}",
        )

    try:
        max_mb = int(os.getenv("MAX_UPLOAD_MB", "200"))
    except ValueError:
        max_mb = 200
    max_bytes = max_mb * 1024 * 1024

    sources_dir, _ = get_storage_dirs()
    temp_upload_path = sources_dir / f"upload_{uuid.uuid4().hex}{suffix}"
    hasher = hashlib.sha256()
    total_bytes = 0

    try:
        async with aiofiles.open(temp_upload_path, "wb") as out_f:
            while True:
                data = await file.read(1024 * 1024)
                if not data:
                    break
                total_bytes += len(data)
                if total_bytes > max_bytes:
                    raise HTTPException(
                        status_code=413,
                        detail=f"Fayl hajmi ruxsat etilgan {max_mb} MB cheklovidan oshdi",
                    )
                hasher.update(data)
                await out_f.write(data)

        if total_bytes == 0:
            raise HTTPException(status_code=400, detail="Yuklangan fayl bo'sh")

        media_id = hasher.hexdigest()[:16]
        title = Path(orig_name).stem.strip() or "Yuklangan media"

        async with get_media_lock(media_id):
            existing = await asyncio.to_thread(get_media_job, media_id)
            if existing and existing["chunks"] and Path(existing["source_audio_path"]).is_file():
                return _format_job_response(existing)

            try:
                job = await asyncio.to_thread(_convert_and_chunk_upload, temp_upload_path, media_id, title)
            except RuntimeError as exc:
                raise HTTPException(status_code=400, detail=str(exc)) from exc
            except Exception as exc:
                raise HTTPException(status_code=500, detail=f"Faylni qayta ishlashda xatolik: {exc}") from exc

            return _format_job_response(job)
    finally:
        await file.close()
        temp_upload_path.unlink(missing_ok=True)
