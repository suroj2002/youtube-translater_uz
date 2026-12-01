"""Periodic background cleanup removing storage audio/video files older than 7 days."""

from __future__ import annotations

import asyncio
import logging
import time
from pathlib import Path

from database import get_connection
from export_service import get_exports_dir
from media_service import get_storage_dirs

logger = logging.getLogger("uad.cleanup")

CLEANUP_INTERVAL_SEC = 6 * 3600  # 6 hours
DEFAULT_MAX_AGE_DAYS = 7


def cleanup_old_storage(max_age_days: int = DEFAULT_MAX_AGE_DAYS) -> int:
    """Delete temporary audio/export files older than max_age_days and prune stale cache rows."""
    sources_dir, chunks_dir = get_storage_dirs()
    exports_dir = get_exports_dir()
    cutoff = time.time() - (max_age_days * 86400)
    removed = 0

    for folder in (sources_dir, chunks_dir, exports_dir):
        if not folder.is_dir():
            continue
        for item in folder.iterdir():
            if not item.is_file():
                continue
            try:
                if item.stat().st_mtime < cutoff:
                    item.unlink(missing_ok=True)
                    removed += 1
            except OSError:
                continue

    # Prune SQLite audio_cache rows whose backing file no longer exists
    conn = get_connection()
    try:
        rows = conn.execute("SELECT media_id, chunk_index, voice, audio_path FROM audio_cache").fetchall()
        for r in rows:
            if not Path(r["audio_path"]).is_file():
                conn.execute(
                    "DELETE FROM audio_cache WHERE media_id = ? AND chunk_index = ? AND voice = ?",
                    (r["media_id"], r["chunk_index"], r["voice"]),
                )
    finally:
        conn.close()

    return removed


async def cleanup_loop(max_age_days: int = DEFAULT_MAX_AGE_DAYS) -> None:
    """Run cleanup_old_storage every 6 hours until cancelled."""
    while True:
        try:
            count = await asyncio.to_thread(cleanup_old_storage, max_age_days)
            if count:
                logger.info("Cleanup: %d ta eski fayl o'chirildi.", count)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            logger.warning("Cleanup xatosi: %s", exc)
        await asyncio.sleep(CLEANUP_INTERVAL_SEC)
