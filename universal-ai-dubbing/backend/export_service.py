"""Export full Uzbek-dubbed video (.mp4) or full Uzbek audio (.mp3) with live progress."""

from __future__ import annotations

import asyncio
import re
import shutil
import subprocess
import tempfile
import uuid
from pathlib import Path

import yt_dlp
from fastapi import HTTPException
from pydub import AudioSegment

from ai_pipeline import VOICES, process_media_chunk
from database import BASE_DIR, get_media_job
from media_service import (
    DEFAULT_USER_AGENT,
    _build_yt_dlp_client_attempts,
    _resolve_cookies_file,
    get_storage_dirs,
)

_export_jobs: dict[str, dict] = {}


def _move_into_place(src: Path, dst: Path) -> None:
    """Move a finished file across filesystems (tmp -> volume) via staging copy + atomic rename."""
    staging = dst.with_name(dst.name + ".part")
    shutil.copyfile(src, staging)
    staging.replace(dst)


def get_exports_dir() -> Path:
    """Ensure storage/exports directory exists and return it."""
    sources_dir, _ = get_storage_dirs()
    exports_dir = sources_dir.parent / "exports"
    exports_dir.mkdir(parents=True, exist_ok=True)
    return exports_dir


def _safe_filename(title: str, suffix: str) -> str:
    """Build a clean download filename from media title."""
    cleaned = re.sub(r"[^\w\u0400-\u04FF-]+", "_", (title or "dublyaj")).strip("_")[:48]
    if not cleaned:
        cleaned = "dublyaj"
    return f"{cleaned}_UZ{suffix}"


def _build_aligned_dub_track(
    chunk_entries: list[tuple[dict, Path]],
    total_duration_sec: float,
    out_wav: Path,
    work_dir: Path,
) -> None:
    """Place each dubbed chunk MP3 at its exact start timestamp so zero drift accumulates."""
    master = AudioSegment.silent(duration=0, frame_rate=24000).set_channels(1)
    total_count = len(chunk_entries)

    for idx, (chunk_meta, mp3_path) in enumerate(chunk_entries):
        start_ms = int(round(float(chunk_meta["start"]) * 1000))
        next_start_ms = (
            int(round(float(chunk_entries[idx + 1][0]["start"]) * 1000))
            if (idx + 1) < total_count
            else int(round(max(total_duration_sec, float(chunk_meta["end"])) * 1000))
        )
        slot_ms = max(500, next_start_ms - start_ms)

        clip = AudioSegment.from_file(str(mp3_path)).set_frame_rate(24000).set_channels(1)

        # If a chunk slightly exceeds its slot before the next chunk, gently fit up to 1.18x or trim tail silence
        if len(clip) > slot_ms + 80:
            ratio = min(1.18, len(clip) / float(slot_ms))
            if ratio > 1.01:
                fitted_mp3 = work_dir / f"fit_{idx:04d}.mp3"
                subprocess.run(
                    [
                        "ffmpeg",
                        "-y",
                        "-hide_banner",
                        "-loglevel",
                        "error",
                        "-i",
                        str(mp3_path),
                        "-filter:a",
                        f"atempo={ratio:.3f}",
                        str(fitted_mp3),
                    ],
                    check=False,
                )
                if fitted_mp3.is_file() and fitted_mp3.stat().st_size > 0:
                    clip = AudioSegment.from_file(str(fitted_mp3)).set_frame_rate(24000).set_channels(1)
            if len(clip) > slot_ms:
                clip = clip[:slot_ms]

        if start_ms > len(master):
            master += AudioSegment.silent(duration=start_ms - len(master), frame_rate=24000).set_channels(1)
        elif start_ms < len(master):
            master = master[:start_ms]

        master += clip

    target_ms = int(round(total_duration_sec * 1000))
    if len(master) < target_ms:
        master += AudioSegment.silent(duration=target_ms - len(master), frame_rate=24000).set_channels(1)

    master.export(str(out_wav), format="wav")


def _export_full_mp3(aligned_wav: Path, out_mp3: Path) -> None:
    """Encode full aligned Uzbek dubbing WAV into a 96kbps MP3."""
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(aligned_wav),
        "-ar",
        "24000",
        "-ac",
        "1",
        "-c:a",
        "libmp3lame",
        "-b:a",
        "96k",
        str(out_mp3),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not out_mp3.is_file():
        raise RuntimeError(f"MP3 eksport xatosi: {(proc.stderr or '').strip()}")


def _download_source_video_mp4(source_url: str, work_dir: Path) -> Path:
    """Download <=720p video via yt-dlp for muxing with Uzbek dubbing."""
    outtmpl = str(work_dir / "raw_video.%(ext)s")
    ydl_opts: dict = {
        "format": (
            "bestvideo[height<=720][vcodec^=avc1]+bestaudio[acodec^=mp4a]/"
            "best[height<=720][ext=mp4]/bestvideo[height<=720]+bestaudio/best[height<=720]/best"
        ),
        "merge_output_format": "mp4",
        "outtmpl": outtmpl,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "retries": 3,
        "fragment_retries": 3,
        "http_headers": {"User-Agent": DEFAULT_USER_AGENT},
    }
    cookies_file = _resolve_cookies_file()
    if cookies_file is not None:
        ydl_opts["cookiefile"] = str(cookies_file)

    last_err: Exception | None = None
    for extractor_args in _build_yt_dlp_client_attempts():
        opts = dict(ydl_opts)
        if extractor_args:
            opts["extractor_args"] = extractor_args
            opts.pop("http_headers", None)
        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                ydl.extract_info(source_url, download=True)
            last_err = None
            break
        except Exception as exc:
            last_err = exc
            for f in work_dir.glob("raw_video.*"):
                f.unlink(missing_ok=True)

    if last_err is not None:
        raise last_err

    candidates = sorted(work_dir.glob("raw_video.*"))
    if not candidates:
        raise RuntimeError("Asl video tasvirini yuklab bo'lmadi")
    return candidates[0]


def _mux_dubbed_mp4(raw_video: Path, aligned_wav: Path, out_mp4: Path, orig_vol: float = 0.12) -> None:
    """Mux original video picture + ducked original audio + Uzbek dubbing track into fast-start MP4."""
    # Check whether raw_video has an audio stream
    probe = subprocess.run(
        [
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "a",
            "-show_entries",
            "stream=index",
            "-of",
            "csv=p=0",
            str(raw_video),
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    has_orig_audio = bool((probe.stdout or "").strip())

    vprobe = subprocess.run(
        [
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "v:0",
            "-show_entries",
            "stream=codec_name",
            "-of",
            "csv=p=0",
            str(raw_video),
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    vcodec = (vprobe.stdout or "").strip().lower()
    video_codec_args = ["-c:v", "copy"] if vcodec == "h264" else ["-c:v", "libx264", "-preset", "veryfast", "-crf", "23"]

    if has_orig_audio:
        filter_complex = (
            f"[0:a]volume={orig_vol:.2f}[orig];"
            f"[1:a]volume=1.0[dub];"
            f"[orig][dub]amix=inputs=2:duration=first:dropout_transition=0[aout]"
        )
        cmd = [
            "ffmpeg",
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            str(raw_video),
            "-i",
            str(aligned_wav),
            "-filter_complex",
            filter_complex,
            "-map",
            "0:v:0",
            "-map",
            "[aout]",
            *video_codec_args,
            "-c:a",
            "aac",
            "-b:a",
            "128k",
            "-movflags",
            "+faststart",
            "-shortest",
            str(out_mp4),
        ]
    else:
        cmd = [
            "ffmpeg",
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            str(raw_video),
            "-i",
            str(aligned_wav),
            "-map",
            "0:v:0",
            "-map",
            "1:a:0",
            *video_codec_args,
            "-c:a",
            "aac",
            "-b:a",
            "128k",
            "-movflags",
            "+faststart",
            "-shortest",
            str(out_mp4),
        ]

    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not out_mp4.is_file() or out_mp4.stat().st_size == 0:
        raise RuntimeError(f"MP4 video yig'ishda xatolik: {(proc.stderr or '').strip()}")


async def _run_export_task(export_id: str, job: dict, voice: str, fmt: str) -> None:
    """Background coroutine executing chunk dubbing + final MP4/MP3 assembly."""
    state = _export_jobs[export_id]
    media_id = job["media_id"]
    chunks = job["chunks"]
    total = len(chunks)
    _, chunks_dir = get_storage_dirs()
    exports_dir = get_exports_dir()

    try:
        chunk_entries: list[tuple[dict, Path]] = []
        for idx, ch in enumerate(chunks):
            state["step"] = f"Dublyaj qilinmoqda: {idx + 1} / {total}-bo'lak..."
            state["progress"] = max(2, int((idx / max(1, total)) * 68))
            res = await process_media_chunk(media_id, idx, voice)
            if res.get("already_uzbek"):
                raise RuntimeError("Bu video allaqachon o'zbek tilida — dublyaj kerak emas.")
            if res.get("media_id") and res["media_id"] != media_id:
                raise RuntimeError("Audio identifikatori video bilan mos kelmadi (xavfsizlik tekshiruvi).")
            mp3_name = Path(res["audio_url"]).name
            if not mp3_name.startswith(f"{media_id}_"):
                raise RuntimeError("Bo'lak fayli ushbu videoga tegishli emas.")
            chunk_entries.append((ch, chunks_dir / mp3_name))

        with tempfile.TemporaryDirectory(prefix="uad_export_") as tmp_str:
            work_dir = Path(tmp_str)
            state["step"] = "O'zbekcha audio trek birlashtirilmoqda..."
            state["progress"] = 74
            aligned_wav = work_dir / "aligned_uz.wav"
            await asyncio.to_thread(
                _build_aligned_dub_track,
                chunk_entries,
                float(job["duration_sec"]),
                aligned_wav,
                work_dir,
            )

            if fmt == "mp3":
                out_file = exports_dir / f"{media_id}_{voice}_full.mp3"
                tmp_out = work_dir / "out.mp3"
                await asyncio.to_thread(_export_full_mp3, aligned_wav, tmp_out)
                _move_into_place(tmp_out, out_file)
            else:
                source_url = (job.get("source_url") or "").strip()
                if not source_url:
                    raise RuntimeError(
                        "Bu lokal yuklangan fayl uchun video manba saqlanmagan — 'To'liq MP3 yuklab olish' tugmasidan foydalaning."
                    )
                state["step"] = "Asl video tasviri yuklanmoqda (720p)..."
                state["progress"] = 84
                raw_video = await asyncio.to_thread(_download_source_video_mp4, source_url, work_dir)

                state["step"] = "Dublyaj videoga biriktirilmoqda (MP4)..."
                state["progress"] = 93
                out_file = exports_dir / f"{media_id}_{voice}_dubbed.mp4"
                tmp_out = work_dir / "out.mp4"
                await asyncio.to_thread(_mux_dubbed_mp4, raw_video, aligned_wav, tmp_out, 0.12)
                _move_into_place(tmp_out, out_file)

        state["status"] = "done"
        state["progress"] = 100
        state["step"] = "Tayyor! Yuklab olish boshlanmoqda..."
        state["download_url"] = f"/media/exports/{out_file.name}"
    except HTTPException as exc:
        state["status"] = "error"
        state["error"] = str(exc.detail)
        state["step"] = f"Xatolik: {exc.detail}"
    except Exception as exc:
        state["status"] = "error"
        state["error"] = str(exc)
        state["step"] = f"Xatolik: {exc}"


async def start_export(media_id: str, voice: str, fmt: str, expected_url: str = "") -> dict:
    """Start or reuse an MP4/MP3 full dubbed export job locked strictly to media_id & URL."""
    clean_id = (media_id or "").strip()
    voice_key = (voice or "madina").strip().lower()
    fmt_key = (fmt or "mp4").strip().lower()

    if voice_key not in VOICES:
        raise HTTPException(status_code=400, detail="Noto'g'ri ovoz tanlandi")
    if fmt_key not in {"mp4", "mp3"}:
        raise HTTPException(status_code=400, detail="Format faqat 'mp4' yoki 'mp3' bo'lishi kerak")

    job = await asyncio.to_thread(get_media_job, clean_id)
    if job is None:
        raise HTTPException(status_code=404, detail="Media topilmadi")

    if expected_url and (job.get("source_url") or "").strip():
        if expected_url.strip() != job["source_url"].strip():
            raise HTTPException(
                status_code=409,
                detail="Video havolasi o'zgargan — qayta yuklab ko'ring (boshqa video ovozi aralashmasligi uchun)",
            )

    if fmt_key == "mp4" and not (job.get("source_url") or "").strip():
        raise HTTPException(
            status_code=400,
            detail="Lokal yuklangan fayldan faqat To'liq MP3 audio eksport qilish mumkin",
        )

    exports_dir = get_exports_dir()
    suffix = ".mp4" if fmt_key == "mp4" else ".mp3"
    expected_file = exports_dir / (
        f"{clean_id}_{voice_key}_dubbed.mp4" if fmt_key == "mp4" else f"{clean_id}_{voice_key}_full.mp3"
    )
    nice_name = _safe_filename(job["title"], suffix)

    if expected_file.is_file() and expected_file.stat().st_size > 0:
        done_id = f"cached_{clean_id}_{voice_key}_{fmt_key}"
        payload = {
            "export_id": done_id,
            "status": "done",
            "progress": 100,
            "step": "Tayyor!",
            "download_url": f"/media/exports/{expected_file.name}",
            "filename": nice_name,
        }
        _export_jobs[done_id] = payload
        return payload

    # Reuse already-running job for same (media_id, voice, fmt)
    for existing in _export_jobs.values():
        if (
            existing.get("key") == f"{clean_id}:{voice_key}:{fmt_key}"
            and existing.get("status") == "running"
        ):
            return existing

    export_id = uuid.uuid4().hex[:12]
    entry = {
        "export_id": export_id,
        "key": f"{clean_id}:{voice_key}:{fmt_key}",
        "status": "running",
        "progress": 1,
        "step": "Eksport navbatga qo'yildi...",
        "download_url": "",
        "filename": nice_name,
    }
    _export_jobs[export_id] = entry
    asyncio.create_task(_run_export_task(export_id, job, voice_key, fmt_key))
    return entry


def get_export_status(export_id: str) -> dict:
    """Return status dict for an active or completed export job."""
    state = _export_jobs.get((export_id or "").strip())
    if state is None:
        raise HTTPException(status_code=404, detail="Eksport jarayoni topilmadi")
    return state
