"""FastAPI entrypoint for Universal AI Tarjimon v3."""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from pathlib import Path

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, File, HTTPException, Query, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from ai_pipeline import process_media_chunk
from auth import verify_access
from cleanup import cleanup_loop
from database import init_db, list_recent_media_jobs
from export_service import get_export_status, get_exports_dir, start_export
from media_service import (
    get_storage_dirs,
    get_youtube_video_details,
    process_upload_media,
    process_url_media,
    search_youtube_videos,
)

BASE_DIR = Path(__file__).resolve().parent
FRONTEND_DIR = BASE_DIR.parent / "frontend"
load_dotenv(BASE_DIR / ".env")

_sources_dir, _chunks_dir = get_storage_dirs()
_exports_dir = get_exports_dir()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    """Initialize SQLite schema, storage folders, and 6-hour cleanup task."""
    init_db()
    get_storage_dirs()
    get_exports_dir()
    cleanup_task = asyncio.create_task(cleanup_loop())
    try:
        yield
    finally:
        cleanup_task.cancel()
        try:
            await cleanup_task
        except asyncio.CancelledError:
            pass


app = FastAPI(
    title="Universal AI Tarjimon v3",
    version="3.0.0",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)

app.mount("/media/chunks", StaticFiles(directory=str(_chunks_dir)), name="media_chunks")
app.mount("/media/exports", StaticFiles(directory=str(_exports_dir)), name="media_exports")


class InitUrlRequest(BaseModel):
    """Request payload for URL-based media ingestion."""

    url: str = Field(min_length=5, description="YouTube, Instagram, TikTok yoki istalgan video/audio havolasi")
    transcript: list[dict] | None = Field(default=None, description="Mijozdan yuborilgan tayyor YouTube subtitr segmentlari")
    title: str | None = Field(default=None, description="Ixtiyoriy video sarlavhasi")
    language: str | None = Field(default=None, description="Ixtiyoriy subtitr tili kodi")


class ChunkRequest(BaseModel):
    """Request payload for translating and dubbing a single ~60s chunk."""

    media_id: str = Field(min_length=1, description="Media identifikatori")
    chunk_index: int = Field(ge=0, description="Bo'lak tartib raqami (0, 1, ...)")
    voice: str = Field(default="madina", description="Ovoz: 'madina' yoki 'sardor'")


class ExportRequest(BaseModel):
    """Request payload for exporting full dubbed MP4 video or MP3 audio."""

    media_id: str = Field(min_length=1, description="Media identifikatori")
    voice: str = Field(default="madina", description="Ovoz: 'madina' yoki 'sardor'")
    format: str = Field(default="mp4", description="'mp4' (dublyajli video) yoki 'mp3' (to'liq audio)")
    expected_url: str = Field(default="", description="Audio boshqa videoga aralashmasligi uchun havola tekshiruvi")


@app.get("/api/health")
def health_check() -> dict:
    """Return service health status."""
    return {"status": "ok", "service": "universal-ai-dubbing"}


@app.get("/api/check-key")
def check_key(user: dict = Depends(verify_access)) -> dict:
    """Validate access key and device binding, returning current quota details."""
    return {
        "ok": True,
        "name": user["name"],
        "device_id": user["device_id"],
        "devices_used": user["devices_used"],
        "max_devices": user["max_devices"],
        "expires_at": user["expires_at"],
    }


@app.get("/api/yt-search")
async def yt_search(
    q: str = Query(default="AI technology tutorial", max_length=120),
    limit: int = Query(default=16, ge=4, le=30),
    _user: dict = Depends(verify_access),
) -> list[dict]:
    """Search YouTube videos for the built-in full-screen YouTube shell."""
    try:
        return await asyncio.to_thread(search_youtube_videos, q, limit)
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"YouTube qidiruv xatosi: {exc}") from exc


@app.get("/api/yt-details")
async def yt_details(
    url: str = Query(..., min_length=5),
    _user: dict = Depends(verify_access),
) -> dict:
    """Fetch YouTube video description, stats, and top comments."""
    try:
        return await asyncio.to_thread(get_youtube_video_details, url)
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"Video ma'lumotlarini olishda xato: {exc}") from exc


@app.post("/api/init-url")
async def init_url(
    payload: InitUrlRequest,
    _user: dict = Depends(verify_access),
) -> dict:
    """Ingest YouTube via subtitles only (zero audio download) or generic URL via yt-dlp."""
    return await process_url_media(
        payload.url,
        client_transcript=payload.transcript,
        client_title=payload.title,
        client_language=payload.language,
    )


@app.post("/api/init-upload")
async def init_upload(
    file: UploadFile = File(...),
    _user: dict = Depends(verify_access),
) -> dict:
    """Extract mono 16kHz audio from uploaded media, remove raw upload, and chunk."""
    return await process_upload_media(file)


@app.get("/api/history")
async def get_history(_user: dict = Depends(verify_access)) -> list[dict]:
    """Return the latest 20 prepared media jobs."""
    return await asyncio.to_thread(list_recent_media_jobs, 20)


@app.post("/api/chunk")
async def generate_chunk(
    payload: ChunkRequest,
    _user: dict = Depends(verify_access),
) -> dict:
    """Return cached Uzbek MP3 chunk or run Groq Whisper + Uzbek auto-skip + Gemini + Edge-TTS."""
    return await process_media_chunk(
        media_id=payload.media_id,
        chunk_index=payload.chunk_index,
        voice=payload.voice,
    )


@app.post("/api/export")
async def create_export(
    payload: ExportRequest,
    _user: dict = Depends(verify_access),
) -> dict:
    """Start full dubbed MP4 video or MP3 audio export job."""
    return await start_export(
        media_id=payload.media_id,
        voice=payload.voice,
        fmt=payload.format,
        expected_url=payload.expected_url,
    )


@app.get("/api/export/{export_id}")
def check_export(
    export_id: str,
    _user: dict = Depends(verify_access),
) -> dict:
    """Poll progress and download URL for an export job."""
    return get_export_status(export_id)


# Mount PWA frontend last so /api/*, /media/*, and /docs take precedence
if FRONTEND_DIR.is_dir():
    app.mount("/", StaticFiles(directory=str(FRONTEND_DIR), html=True), name="frontend")
