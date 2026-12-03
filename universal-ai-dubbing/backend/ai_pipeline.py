"""AI dubbing pipeline: Groq Whisper STT -> Uzbek auto-skip -> Token-optimized Gemini -> Edge-TTS + FFmpeg."""

from __future__ import annotations

import asyncio
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
from pathlib import Path

import edge_tts
import httpx
from dotenv import dotenv_values
from fastapi import HTTPException
from groq import Groq
from pydub import AudioSegment

from database import BASE_DIR, get_cached_chunk, get_media_job, save_cached_chunk
from media_service import get_storage_dirs
from text_normalizer import normalize_uzbek_for_tts

VOICES: dict[str, str] = {
    "sardor": "uz-UZ-SardorNeural",
    "madina": "uz-UZ-MadinaNeural",
}
TTS_RATE = "+5%"
MAX_ATEMPO = 1.20

_TTS_SEMAPHORE = asyncio.Semaphore(5)
_GEMINI_SEMAPHORE = threading.Semaphore(2)
_chunk_locks: dict[str, asyncio.Lock] = {}
_model_cooldown_until: dict[str, float] = {}

FALLBACK_GEMINI_MODELS: tuple[str, ...] = (
    "gemini-3.5-flash-lite",
    "gemini-3.6-flash",
    "gemini-3.5-flash",
    "gemini-3.8-flash",
)

# Concise system prompt to minimize input tokens on every chunk
DUBBING_SYSTEM_PROMPT = (
    "O'zbek dublyaj rejissyorisan. Har [id,sec,matn] ni tabiiy, ixcham o'zbek (lotin) "
    "tiliga sec davomiylikka mos tarjima qil. Faqat JSON qaytar: [[id,\"uz\"],...]."
)

# Distinctive Uzbek tokens (Latin + Cyrillic) to detect Uzbek speech even if Whisper mislabels it as Turkish/etc.
_UZ_STOPWORDS = {
    "uchun", "bilan", "kerak", "emas", "ham", "lekin", "chunki", "shuning", "qilish",
    "qiladi", "qilib", "bo'ladi", "bo'lgan", "bo'lsa", "o'zbek", "o'zbekiston",
    "mening", "sizning", "bizning", "ularning", "bugun", "hamma", "juda", "yaxshi",
    "mana", "nima", "qanday", "qayerda", "hozir", "keyin", "avval", "boshqa",
    "assalomu", "alaykum", "do'stlar", "azizlar", "video", "kanalga", "obuna",
}
_UZ_CYRILLIC_RE = re.compile(r"[ўқғҳЎҚҒҲ]")
_UZ_APOSTROPHE_DIGRAPH_RE = re.compile(r"\b\w*[oOgG]['’‘`ʻʼ]\w*\b")


def is_uzbek_speech(detected_language: str, text: str) -> bool:
    """Return True if Whisper language or transcript text is already Uzbek (saves 100% Gemini/TTS tokens)."""
    lang = (detected_language or "").strip().lower()
    if lang in {"uz", "uzb", "uzbek", "o'zbek", "ozbek"}:
        return True

    sample = (text or "").strip()
    if len(sample) < 12:
        return False

    # Uzbek Cyrillic specific letters
    if len(_UZ_CYRILLIC_RE.findall(sample)) >= 2:
        return True

    words = re.findall(r"[a-zA-Z'’‘`ʻʼ]+", sample.lower())
    if not words:
        return False

    normalized_words = [re.sub(r"[’‘`ʻʼ]", "'", w) for w in words]
    uz_hits = sum(1 for w in normalized_words if w in _UZ_STOPWORDS)
    digraph_hits = len(_UZ_APOSTROPHE_DIGRAPH_RE.findall(sample))
    ratio = uz_hits / max(1, len(normalized_words))

    return uz_hits >= 4 or (uz_hits >= 2 and (ratio >= 0.14 or digraph_hits >= 2))


def _get_setting(key: str, default: str = "") -> str:
    """Read setting dynamically from backend/.env first, falling back to environment."""
    env_file = BASE_DIR / ".env"
    if env_file.is_file():
        file_vals = dotenv_values(env_file)
        from_file = (file_vals.get(key) or "").strip()
        if from_file:
            return from_file
    val = os.getenv(key, "").strip()
    if val:
        return val
    return default


def _get_chunk_lock(lock_key: str) -> asyncio.Lock:
    """Return a per-(media_id, chunk_index, voice) asyncio.Lock."""
    lock = _chunk_locks.get(lock_key)
    if lock is None:
        lock = asyncio.Lock()
        _chunk_locks[lock_key] = lock
    return lock


def slice_audio_chunk(source_audio_path: Path, start_sec: float, end_sec: float, out_path: Path) -> None:
    """Slice [start_sec, end_sec] from source_audio_path into mono 16kHz MP3."""
    duration = max(0.2, end_sec - start_sec)
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-ss",
        f"{start_sec:.3f}",
        "-t",
        f"{duration:.3f}",
        "-i",
        str(source_audio_path),
        "-vn",
        "-ac",
        "1",
        "-ar",
        "16000",
        "-c:a",
        "libmp3lame",
        "-b:a",
        "64k",
        str(out_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not out_path.is_file() or out_path.stat().st_size == 0:
        err = (proc.stderr or "").strip() or "ffmpeg kesish xatosi"
        raise RuntimeError(f"Audio bo'lagini ajratib bo'lmadi: {err}")


def transcribe_chunk_groq(slice_path: Path, chunk_duration: float) -> tuple[str, list[dict]]:
    """Transcribe a chunk audio slice via Groq Whisper and return (detected_lang, segments)."""
    groq_key = _get_setting("GROQ_API_KEY")
    if not groq_key:
        raise HTTPException(
            status_code=400,
            detail="GROQ_API_KEY kiritilmagan (backend/.env faylni to'ldiring)",
        )

    groq_model = _get_setting("GROQ_MODEL", "whisper-large-v3-turbo")
    client = Groq(api_key=groq_key)
    with slice_path.open("rb") as audio_f:
        resp = client.audio.transcriptions.create(
            file=(slice_path.name, audio_f.read()),
            model=groq_model,
            response_format="verbose_json",
        )

    detected_lang = str(
        getattr(resp, "language", "") or (resp.get("language", "") if isinstance(resp, dict) else "")
    ).strip()

    raw_segments = getattr(resp, "segments", None)
    if raw_segments is None and isinstance(resp, dict):
        raw_segments = resp.get("segments")

    parsed: list[dict] = []
    if raw_segments:
        for seg in raw_segments:
            if isinstance(seg, dict):
                s_start = float(seg.get("start", 0.0))
                s_end = float(seg.get("end", 0.0))
                s_text = str(seg.get("text", "")).strip()
            else:
                s_start = float(getattr(seg, "start", 0.0))
                s_end = float(getattr(seg, "end", 0.0))
                s_text = str(getattr(seg, "text", "")).strip()

            s_text = " ".join(s_text.split())
            if not s_text:
                continue
            s_start = max(0.0, min(chunk_duration, s_start))
            s_end = max(s_start + 0.25, min(chunk_duration, s_end))
            parsed.append({"start": round(s_start, 2), "end": round(s_end, 2), "text": s_text})
    else:
        full_text = " ".join(str(getattr(resp, "text", "") or "").split())
        if full_text:
            parsed.append({"start": 0.0, "end": round(chunk_duration, 2), "text": full_text})

    # Group short consecutive Whisper segments into natural ~4-7.5s dubbing phrases (fewer tokens + fewer TTS calls)
    merged: list[dict] = []
    for seg in parsed:
        if (
            merged
            and (seg["end"] - merged[-1]["start"]) <= 7.5
            and (seg["start"] - merged[-1]["end"]) <= 0.55
            and (
                (merged[-1]["end"] - merged[-1]["start"]) < 3.4
                or not merged[-1]["text"].endswith((".", "!", "?"))
            )
        ):
            merged[-1]["end"] = seg["end"]
            merged[-1]["text"] = f"{merged[-1]['text']} {seg['text']}".strip()
        else:
            merged.append(seg)

    return detected_lang, merged


def _translate_raw_with_groq(user_prompt: str) -> str:
    """Fallback translation via Groq chat model; returns JSON text with a top-level 't' array."""
    groq_key = _get_setting("GROQ_API_KEY")
    if not groq_key:
        raise RuntimeError("GROQ_API_KEY yo'q")
    model = _get_setting("GROQ_LLM_MODEL", "openai/gpt-oss-120b")
    client = Groq(api_key=groq_key, timeout=40.0)
    resp = client.chat.completions.create(
        model=model,
        messages=[
            {
                "role": "system",
                "content": DUBBING_SYSTEM_PROMPT
                + ' Javobni FAQAT JSON obyekt sifatida qaytar: {"t":[[id,"uz"],...]}.',
            },
            {"role": "user", "content": user_prompt},
        ],
        temperature=0.25,
        max_tokens=1600,
        response_format={"type": "json_object"},
    )
    txt = (resp.choices[0].message.content or "").strip()
    if not txt:
        raise RuntimeError("Groq bo'sh javob qaytardi")
    return txt


def translate_segments_gemini(
    segments: list[dict],
    title: str,
    prev_context: str = "",
) -> list[dict]:
    """Translate timed segments into Uzbek using compact JSON to minimize token usage."""
    if not segments:
        return []

    gemini_key = _get_setting("GEMINI_API_KEY")
    if not gemini_key:
        raise HTTPException(
            status_code=400,
            detail="GEMINI_API_KEY kiritilmagan (backend/.env faylni to'ldiring)",
        )
    gemini_model = _get_setting("GEMINI_MODEL", "gemini-4-hydrogen")

    # Compact array format [[id, duration_sec, text], ...] saves ~45% tokens vs verbose JSON objects
    compact_items = [
        [idx, round(max(0.5, seg["end"] - seg["start"]), 1), seg["text"]]
        for idx, seg in enumerate(segments)
    ]

    parts_prompt = []
    if title:
        parts_prompt.append(f"Mavzu:{title[:80]}")
    if prev_context:
        parts_prompt.append(f"Kontekst:{prev_context[:120]}")
    parts_prompt.append(json.dumps(compact_items, ensure_ascii=False, separators=(",", ":")))
    user_prompt = "\n".join(parts_prompt)

    all_models = [gemini_model] + [m for m in FALLBACK_GEMINI_MODELS if m != gemini_model]
    now = time.monotonic()
    ready_models = [m for m in all_models if _model_cooldown_until.get(m, 0.0) <= now]
    cooled_models = [m for m in all_models if _model_cooldown_until.get(m, 0.0) > now]
    candidate_models = ready_models + cooled_models

    req_body = {
        "systemInstruction": {"parts": [{"text": DUBBING_SYSTEM_PROMPT}]},
        "contents": [{"parts": [{"text": user_prompt}]}],
        "generationConfig": {
            "responseMimeType": "application/json",
            "temperature": 0.25,
            "maxOutputTokens": 1400,
        },
    }

    raw_text = ""
    last_err = ""
    with _GEMINI_SEMAPHORE:
        for model_name in candidate_models:
            try:
                resp = httpx.post(
                    f"https://generativelanguage.googleapis.com/v1beta/models/{model_name}:generateContent",
                    params={"key": gemini_key},
                    json=req_body,
                    timeout=14.0,
                )
                if resp.status_code in (429, 500, 502, 503, 504):
                    _model_cooldown_until[model_name] = time.monotonic() + 90.0
                    last_err = f"{model_name} HTTP {resp.status_code}"
                    continue
                if resp.status_code == 404:
                    _model_cooldown_until[model_name] = time.monotonic() + 3600.0
                    last_err = f"{model_name} mavjud emas (404)"
                    continue
                if resp.status_code != 200:
                    last_err = f"{model_name} HTTP {resp.status_code}: {resp.text[:160]}"
                    continue

                payload = resp.json()
                parts = payload.get("candidates", [{}])[0].get("content", {}).get("parts", [])
                txt = "".join(p.get("text", "") for p in parts if isinstance(p, dict)).strip()
                if txt:
                    raw_text = txt
                    break
                last_err = f"{model_name} bo'sh javob qaytardi"
            except Exception as exc:
                _model_cooldown_until[model_name] = time.monotonic() + 60.0
                last_err = f"{model_name}: {exc}"

    if not raw_text:
        # Gemini is overloaded (503/429) -> fall back to Groq LLM using the same API key already configured
        try:
            raw_text = _translate_raw_with_groq(user_prompt)
        except Exception as exc:
            raise RuntimeError(f"Gemini band ({last_err}); Groq zaxira ham xato berdi: {exc}") from exc

    data = json.loads(raw_text)
    if isinstance(data, dict):
        for key in ("t", "translations", "segments", "items", "data"):
            if isinstance(data.get(key), list):
                data = data[key]
                break

    if not isinstance(data, list):
        raise RuntimeError("Gemini noto'g'ri JSON format qaytardi")

    by_id: dict[int, str] = {}
    for pos, item in enumerate(data):
        if isinstance(item, list) and len(item) >= 2:
            try:
                seg_id = int(item[0])
            except (TypeError, ValueError):
                seg_id = pos
            # Pick the last string element (supports both [id, "uz"] and [id, sec, "uz"])
            str_elems = [x.strip() for x in item[1:] if isinstance(x, str) and x.strip()]
            uz_val = str_elems[-1] if str_elems else ""
            if uz_val:
                by_id[seg_id] = uz_val
        elif isinstance(item, dict):
            seg_id = int(item.get("id", item.get("i", pos)))
            uz_val = str(item.get("uz") or item.get("u") or item.get("translation") or item.get("text") or "").strip()
            if uz_val:
                by_id[seg_id] = uz_val

    translated: list[dict] = []
    for idx, seg in enumerate(segments):
        uz_text = by_id.get(idx) or seg["text"]
        translated.append(
            {
                "start": seg["start"],
                "end": seg["end"],
                "orig": seg["text"],
                "uz": uz_text,
            }
        )
    return translated


async def _synthesize_single_tts(text: str, voice_id: str, out_path: Path) -> None:
    """Synthesize a single sentence with Edge-TTS using semaphore + 3x exponential retry."""
    last_err: Exception | None = None
    async with _TTS_SEMAPHORE:
        for attempt in range(3):
            try:
                comm = edge_tts.Communicate(text=text, voice=voice_id, rate=TTS_RATE)
                await comm.save(str(out_path))
                if out_path.is_file() and out_path.stat().st_size > 0:
                    return
                raise RuntimeError("Edge-TTS bo'sh audio fayl yaratdi")
            except Exception as exc:
                last_err = exc
                out_path.unlink(missing_ok=True)
                if attempt < 2:
                    await asyncio.sleep(0.8 * (2**attempt))
    raise RuntimeError(f"Edge-TTS ovoz yaratishda xatolik: {last_err}")


def _apply_atempo(in_path: Path, out_path: Path, ratio: float) -> None:
    """Speed up audio mildly (<= 1.20x) using FFmpeg atempo filter."""
    clamped = max(1.0, min(MAX_ATEMPO, ratio))
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(in_path),
        "-filter:a",
        f"atempo={clamped:.3f}",
        str(out_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not out_path.is_file() or out_path.stat().st_size == 0:
        raise RuntimeError("FFmpeg atempo qayta ishlashda xatolik")


def _write_silent_mp3(duration_sec: float, out_mp3: Path) -> None:
    """Generate a clean 96kbps silent MP3 for chunks with no speech."""
    dur = max(0.5, duration_sec)
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-f",
        "lavfi",
        "-i",
        "anullsrc=r=24000:cl=mono",
        "-t",
        f"{dur:.3f}",
        "-c:a",
        "libmp3lame",
        "-b:a",
        "96k",
        str(out_mp3),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not out_mp3.is_file():
        raise RuntimeError("Sukunat MP3 yaratishda xatolik")


def _assemble_and_master_chunk(
    segment_files: list[tuple[dict, Path]],
    chunk_duration: float,
    final_mp3: Path,
    work_dir: Path,
) -> None:
    """Pace segments (<= 1.20x), assemble without speech overlap, and apply loudnorm 96kbps MP3."""
    if not segment_files:
        _write_silent_mp3(chunk_duration, final_mp3)
        return

    timeline = AudioSegment.silent(duration=0, frame_rate=24000).set_channels(1)
    cursor_ms = 0
    total_segs = len(segment_files)

    for idx, (seg, raw_mp3) in enumerate(segment_files):
        next_start = segment_files[idx + 1][0]["start"] if (idx + 1) < total_segs else chunk_duration
        available_sec = max(0.4, next_start - seg["start"])

        clip = AudioSegment.from_file(str(raw_mp3))
        tts_sec = len(clip) / 1000.0

        if tts_sec > available_sec + 0.06:
            ratio = min(MAX_ATEMPO, tts_sec / available_sec)
            if ratio > 1.02:
                paced_path = work_dir / f"paced_{idx}.mp3"
                _apply_atempo(raw_mp3, paced_path, ratio)
                clip = AudioSegment.from_file(str(paced_path))

        clip = clip.set_frame_rate(24000).set_channels(1)
        desired_start_ms = int(round(seg["start"] * 1000))
        actual_start_ms = max(cursor_ms, desired_start_ms)

        gap_ms = actual_start_ms - len(timeline)
        if gap_ms > 0:
            timeline += AudioSegment.silent(duration=gap_ms, frame_rate=24000).set_channels(1)

        timeline += clip
        cursor_ms = len(timeline) + 35

    target_total_ms = int(round(chunk_duration * 1000))
    if len(timeline) < target_total_ms:
        timeline += AudioSegment.silent(
            duration=target_total_ms - len(timeline),
            frame_rate=24000,
        ).set_channels(1)

    assembled_wav = work_dir / "assembled.wav"
    timeline.export(str(assembled_wav), format="wav")

    tmp_master = work_dir / "mastered.mp3"
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(assembled_wav),
        "-af",
        "loudnorm=I=-16:TP=-1.5:LRA=11",
        "-ar",
        "24000",
        "-ac",
        "1",
        "-c:a",
        "libmp3lame",
        "-b:a",
        "96k",
        str(tmp_master),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0 or not tmp_master.is_file() or tmp_master.stat().st_size == 0:
        err = (proc.stderr or "").strip() or "loudnorm xatosi"
        raise RuntimeError(f"Audio mastering xatosi: {err}")

    final_mp3.parent.mkdir(parents=True, exist_ok=True)
    # shutil.move works across filesystems (tmp -> Railway volume); copy to a temp name then atomically rename
    staging = final_mp3.with_name(final_mp3.name + ".part")
    shutil.copyfile(tmp_master, staging)
    staging.replace(final_mp3)


def _transcript_cache_path(chunks_dir: Path, media_id: str, chunk_index: int) -> Path:
    return chunks_dir / f"{media_id}_{chunk_index:04d}_transcript.json"


def _uzbek_flag_path(chunks_dir: Path, media_id: str) -> Path:
    return chunks_dir / f"{media_id}_is_uzbek.flag"


def _load_saved_transcript(chunks_dir: Path, media_id: str, chunk_index: int) -> list[dict] | None:
    p = _transcript_cache_path(chunks_dir, media_id, chunk_index)
    if not p.is_file():
        return None
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        return data if isinstance(data, list) else None
    except (OSError, json.JSONDecodeError):
        return None


def _save_transcript(chunks_dir: Path, media_id: str, chunk_index: int, transcript: list[dict]) -> None:
    p = _transcript_cache_path(chunks_dir, media_id, chunk_index)
    p.write_text(json.dumps(transcript, ensure_ascii=False), encoding="utf-8")


def _get_prev_context(chunks_dir: Path, media_id: str, chunk_index: int) -> str:
    """Return only the single last Uzbek sentence from chunk_index - 1 to save tokens."""
    if chunk_index <= 0:
        return ""
    prev = _load_saved_transcript(chunks_dir, media_id, chunk_index - 1)
    if not prev:
        return ""
    last_uz = (prev[-1].get("uz") or "").strip()
    return last_uz[:120]


async def process_media_chunk(media_id: str, chunk_index: int, voice: str) -> dict:
    """Return cached chunk MP3 or run Groq Whisper + Uzbek auto-skip + Gemini + Edge-TTS."""
    clean_media_id = (media_id or "").strip()
    voice_key = (voice or "madina").strip().lower()
    if voice_key not in VOICES:
        raise HTTPException(
            status_code=400,
            detail=f"Noto'g'ri ovoz: '{voice}'. Ruxsat etilgan: {', '.join(sorted(VOICES))}",
        )
    voice_id = VOICES[voice_key]
    _, chunks_dir = get_storage_dirs()

    # Instant skip if this media was already identified as Uzbek (0 tokens spent!)
    if _uzbek_flag_path(chunks_dir, clean_media_id).is_file():
        return {
            "media_id": clean_media_id,
            "chunk_index": chunk_index,
            "already_uzbek": True,
            "audio_url": "",
            "cached": True,
            "transcript": [],
            "message": "Bu video allaqachon o'zbek tilida",
        }

    cached_row = await asyncio.to_thread(get_cached_chunk, clean_media_id, chunk_index, voice_key)
    if cached_row:
        cached_file = Path(cached_row["audio_path"])
        if cached_file.is_file() and cached_file.stat().st_size > 0:
            transcript = await asyncio.to_thread(_load_saved_transcript, chunks_dir, clean_media_id, chunk_index) or []
            return {
                "media_id": clean_media_id,
                "chunk_index": chunk_index,
                "already_uzbek": False,
                "audio_url": f"/media/chunks/{cached_file.name}",
                "cached": True,
                "transcript": transcript,
            }

    lock_key = f"{clean_media_id}:{chunk_index}:{voice_key}"
    async with _get_chunk_lock(lock_key):
        if _uzbek_flag_path(chunks_dir, clean_media_id).is_file():
            return {
                "media_id": clean_media_id,
                "chunk_index": chunk_index,
                "already_uzbek": True,
                "audio_url": "",
                "cached": True,
                "transcript": [],
                "message": "Bu video allaqachon o'zbek tilida",
            }

        cached_row = await asyncio.to_thread(get_cached_chunk, clean_media_id, chunk_index, voice_key)
        if cached_row:
            cached_file = Path(cached_row["audio_path"])
            if cached_file.is_file() and cached_file.stat().st_size > 0:
                transcript = await asyncio.to_thread(_load_saved_transcript, chunks_dir, clean_media_id, chunk_index) or []
                return {
                    "media_id": clean_media_id,
                    "chunk_index": chunk_index,
                    "already_uzbek": False,
                    "audio_url": f"/media/chunks/{cached_file.name}",
                    "cached": True,
                    "transcript": transcript,
                }

        job = await asyncio.to_thread(get_media_job, clean_media_id)
        if job is None:
            raise HTTPException(status_code=404, detail="Media topilmadi")

        chunks_meta = job["chunks"]
        if chunk_index < 0 or chunk_index >= len(chunks_meta):
            raise HTTPException(
                status_code=404,
                detail=f"chunk_index={chunk_index} mavjud emas (jami: {len(chunks_meta)})",
            )

        chunk_meta = chunks_meta[chunk_index]
        start_sec = float(chunk_meta["start"])
        end_sec = float(chunk_meta["end"])
        chunk_duration = max(0.5, end_sec - start_sec)
        is_subtitle_job = job.get("source_type") == "youtube_subs" or (
            isinstance(chunk_meta, dict) and "segments" in chunk_meta
        )

        source_path = Path(job["source_audio_path"]) if job.get("source_audio_path") else None
        if not is_subtitle_job and (source_path is None or not source_path.is_file()):
            raise HTTPException(status_code=404, detail="Manba audio fayl topilmadi (qayta oching)")

        with tempfile.TemporaryDirectory(prefix="uad_chunk_") as tmp_dir_str:
            work_dir = Path(tmp_dir_str)

            translated = await asyncio.to_thread(_load_saved_transcript, chunks_dir, clean_media_id, chunk_index)
            if translated is None:
                if is_subtitle_job:
                    detected_lang = str(chunk_meta.get("lang") or "").strip()
                    stt_segments = [
                        {
                            "start": float(s.get("start", 0.0)),
                            "end": float(s.get("end", 0.5)),
                            "text": str(s.get("text", "")).strip(),
                        }
                        for s in (chunk_meta.get("segments") or [])
                        if str(s.get("text", "")).strip()
                    ]
                else:
                    slice_mp3 = work_dir / "slice.mp3"
                    try:
                        await asyncio.to_thread(slice_audio_chunk, source_path, start_sec, end_sec, slice_mp3)
                        detected_lang, stt_segments = await asyncio.to_thread(
                            transcribe_chunk_groq, slice_mp3, chunk_duration
                        )
                    except HTTPException:
                        raise
                    except Exception as exc:
                        raise HTTPException(status_code=502, detail=f"Groq Whisper xatoligi: {exc}") from exc

                combined_stt = " ".join(s["text"] for s in stt_segments)
                if stt_segments and is_uzbek_speech(detected_lang, combined_stt):
                    _uzbek_flag_path(chunks_dir, clean_media_id).write_text("uz", encoding="utf-8")
                    return {
                        "media_id": clean_media_id,
                        "chunk_index": chunk_index,
                        "already_uzbek": True,
                        "audio_url": "",
                        "cached": False,
                        "transcript": [],
                        "message": "Bu video allaqachon o'zbek tilida",
                    }

                if stt_segments:
                    prev_context = await asyncio.to_thread(_get_prev_context, chunks_dir, clean_media_id, chunk_index)
                    try:
                        translated = await asyncio.to_thread(
                            translate_segments_gemini,
                            stt_segments,
                            job["title"],
                            prev_context,
                        )
                    except HTTPException:
                        raise
                    except Exception as exc:
                        raise HTTPException(status_code=502, detail=f"Gemini tarjima xatoligi: {exc}") from exc
                else:
                    translated = []

                await asyncio.to_thread(_save_transcript, chunks_dir, clean_media_id, chunk_index, translated)

            tts_tasks: list[tuple[int, dict, Path, str]] = []
            for idx, seg in enumerate(translated):
                norm_text = normalize_uzbek_for_tts(seg.get("uz", ""))
                if not norm_text:
                    continue
                seg_mp3 = work_dir / f"tts_{idx:03d}.mp3"
                tts_tasks.append((idx, seg, seg_mp3, norm_text))

            try:
                await asyncio.gather(
                    *(_synthesize_single_tts(norm_text, voice_id, seg_mp3) for _, _, seg_mp3, norm_text in tts_tasks)
                )
            except Exception as exc:
                raise HTTPException(status_code=502, detail=str(exc)) from exc

            segment_files = [(seg, seg_mp3) for _, seg, seg_mp3, _ in tts_tasks]
            final_mp3 = chunks_dir / f"{clean_media_id}_{chunk_index:04d}_{voice_key}.mp3"

            try:
                await asyncio.to_thread(
                    _assemble_and_master_chunk,
                    segment_files,
                    chunk_duration,
                    final_mp3,
                    work_dir,
                )
            except Exception as exc:
                raise HTTPException(status_code=500, detail=str(exc)) from exc

        await asyncio.to_thread(save_cached_chunk, clean_media_id, chunk_index, voice_key, str(final_mp3))
        return {
            "media_id": clean_media_id,
            "chunk_index": chunk_index,
            "already_uzbek": False,
            "audio_url": f"/media/chunks/{final_mp3.name}",
            "cached": False,
            "transcript": translated,
        }
