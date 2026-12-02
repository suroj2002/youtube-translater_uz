"""SQLite database helpers for Universal AI Tarjimon v3."""

from __future__ import annotations

import json
import os
import sqlite3
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent


def _get_db_path() -> Path:
    """Resolve the SQLite database file path from DB_PATH or default."""
    return Path(os.getenv("DB_PATH", str(BASE_DIR / "app.db")))


def get_connection() -> sqlite3.Connection:
    """Open a configured SQLite connection with foreign keys and WAL enabled."""
    db_path = _get_db_path()
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path), timeout=15.0, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON;")
    conn.execute("PRAGMA journal_mode = WAL;")
    return conn


def init_db() -> None:
    """Create database tables if missing and seed the default admin user."""
    conn = get_connection()
    try:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS users (
                access_key TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                max_devices INTEGER NOT NULL DEFAULT 2,
                expires_at TEXT
            );

            CREATE TABLE IF NOT EXISTS user_devices (
                access_key TEXT NOT NULL,
                device_id TEXT NOT NULL,
                device_name TEXT NOT NULL DEFAULT '',
                last_seen TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (access_key, device_id),
                FOREIGN KEY (access_key) REFERENCES users(access_key) ON DELETE CASCADE
            );

            CREATE TABLE IF NOT EXISTS media_jobs (
                media_id TEXT PRIMARY KEY,
                source_type TEXT NOT NULL CHECK(source_type IN ('youtube', 'url', 'upload')),
                title TEXT NOT NULL DEFAULT '',
                duration_sec REAL NOT NULL DEFAULT 0,
                source_audio_path TEXT NOT NULL DEFAULT '',
                chunks_json TEXT NOT NULL DEFAULT '[]',
                source_url TEXT NOT NULL DEFAULT '',
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            );

            CREATE TABLE IF NOT EXISTS audio_cache (
                media_id TEXT NOT NULL,
                chunk_index INTEGER NOT NULL,
                voice TEXT NOT NULL,
                audio_path TEXT NOT NULL,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (media_id, chunk_index, voice)
            );
            """
        )
        conn.execute(
            """
            INSERT OR IGNORE INTO users (access_key, name, is_active, max_devices, expires_at)
            VALUES ('ADMIN-2026', 'Admin', 1, 100, NULL)
            """
        )
        conn.execute(
            """
            UPDATE users SET max_devices = 100
            WHERE access_key = 'ADMIN-2026' AND max_devices < 100
            """
        )
        cols = {r["name"] for r in conn.execute("PRAGMA table_info(media_jobs)").fetchall()}
        if "source_url" not in cols:
            conn.execute("ALTER TABLE media_jobs ADD COLUMN source_url TEXT NOT NULL DEFAULT ''")
    finally:
        conn.close()


def get_user(access_key: str) -> dict | None:
    """Fetch a single user record by access_key."""
    conn = get_connection()
    try:
        row = conn.execute(
            "SELECT access_key, name, is_active, max_devices, expires_at FROM users WHERE access_key = ?",
            (access_key,),
        ).fetchone()
        return dict(row) if row else None
    finally:
        conn.close()


def create_user(
    access_key: str,
    name: str,
    max_devices: int = 2,
    expires_at: str | None = None,
) -> dict:
    """Insert a new access key into users and return the created record."""
    conn = get_connection()
    try:
        conn.execute(
            """
            INSERT INTO users (access_key, name, is_active, max_devices, expires_at)
            VALUES (?, ?, 1, ?, ?)
            """,
            (access_key, name, max_devices, expires_at),
        )
        row = conn.execute(
            "SELECT access_key, name, is_active, max_devices, expires_at FROM users WHERE access_key = ?",
            (access_key,),
        ).fetchone()
        return dict(row)
    finally:
        conn.close()


def list_users() -> list[dict]:
    """List all users with their currently bound device counts."""
    conn = get_connection()
    try:
        rows = conn.execute(
            """
            SELECT
                u.access_key,
                u.name,
                u.is_active,
                u.max_devices,
                u.expires_at,
                COUNT(d.device_id) AS devices_used
            FROM users u
            LEFT JOIN user_devices d ON u.access_key = d.access_key
            GROUP BY u.access_key
            ORDER BY u.name ASC, u.access_key ASC
            """
        ).fetchall()
        return [dict(r) for r in rows]
    finally:
        conn.close()


def set_user_active(access_key: str, is_active: bool) -> bool:
    """Enable or block an access key; returns True if a row was updated."""
    conn = get_connection()
    try:
        cur = conn.execute(
            "UPDATE users SET is_active = ? WHERE access_key = ?",
            (1 if is_active else 0, access_key),
        )
        return cur.rowcount > 0
    finally:
        conn.close()


def reset_user_devices(access_key: str) -> int:
    """Remove all bound devices for an access key and return deleted row count."""
    conn = get_connection()
    try:
        cur = conn.execute(
            "DELETE FROM user_devices WHERE access_key = ?",
            (access_key,),
        )
        return cur.rowcount
    finally:
        conn.close()


def bind_or_touch_device(
    access_key: str, device_id: str, device_name: str = ""
) -> tuple[bool, int, int]:
    """Bind a device to a key or refresh its last_seen within max_devices limit."""
    conn = get_connection()
    try:
        conn.execute("BEGIN IMMEDIATE")
        user_row = conn.execute(
            "SELECT max_devices FROM users WHERE access_key = ?",
            (access_key,),
        ).fetchone()
        if not user_row:
            conn.execute("ROLLBACK")
            return False, 0, 0

        max_devices = int(user_row["max_devices"])
        existing = conn.execute(
            "SELECT 1 FROM user_devices WHERE access_key = ? AND device_id = ?",
            (access_key, device_id),
        ).fetchone()

        count_row = conn.execute(
            "SELECT COUNT(*) AS cnt FROM user_devices WHERE access_key = ?",
            (access_key,),
        ).fetchone()
        count = int(count_row["cnt"])

        if existing:
            if device_name:
                conn.execute(
                    """
                    UPDATE user_devices
                    SET last_seen = CURRENT_TIMESTAMP, device_name = ?
                    WHERE access_key = ? AND device_id = ?
                    """,
                    (device_name, access_key, device_id),
                )
            else:
                conn.execute(
                    """
                    UPDATE user_devices
                    SET last_seen = CURRENT_TIMESTAMP
                    WHERE access_key = ? AND device_id = ?
                    """,
                    (access_key, device_id),
                )
            conn.execute("COMMIT")
            return True, count, max_devices

        if count >= max_devices:
            conn.execute("COMMIT")
            return False, count, max_devices

        conn.execute(
            """
            INSERT INTO user_devices (access_key, device_id, device_name, last_seen)
            VALUES (?, ?, ?, CURRENT_TIMESTAMP)
            """,
            (access_key, device_id, device_name or ""),
        )
        conn.execute("COMMIT")
        return True, count + 1, max_devices
    except Exception:
        try:
            conn.execute("ROLLBACK")
        except sqlite3.Error:
            pass
        raise
    finally:
        conn.close()


def get_media_job(media_id: str) -> dict | None:
    """Fetch a media_jobs record by media_id with parsed chunks."""
    conn = get_connection()
    try:
        row = conn.execute(
            """
            SELECT media_id, source_type, title, duration_sec, source_audio_path, chunks_json, source_url, created_at
            FROM media_jobs
            WHERE media_id = ?
            """,
            (media_id,),
        ).fetchone()
        if row is None:
            return None
        data = dict(row)
        data["chunks"] = json.loads(data["chunks_json"] or "[]")
        return data
    finally:
        conn.close()


def save_media_job(
    media_id: str,
    source_type: str,
    title: str,
    duration_sec: float,
    source_audio_path: str,
    chunks: list[dict],
    source_url: str = "",
) -> dict:
    """Insert or replace a media_jobs record and return the stored row."""
    chunks_json = json.dumps(chunks, ensure_ascii=False)
    conn = get_connection()
    try:
        conn.execute(
            """
            INSERT OR REPLACE INTO media_jobs (
                media_id, source_type, title, duration_sec, source_audio_path, chunks_json, source_url, created_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
            """,
            (
                media_id,
                source_type,
                title,
                round(float(duration_sec), 2),
                source_audio_path,
                chunks_json,
                source_url,
            ),
        )
    finally:
        conn.close()
    job = get_media_job(media_id)
    assert job is not None
    return job


def list_recent_media_jobs(limit: int = 20) -> list[dict]:
    """Return the most recent media_jobs entries up to limit."""
    conn = get_connection()
    try:
        rows = conn.execute(
            """
            SELECT media_id, source_type, title, duration_sec, chunks_json, source_url, created_at
            FROM media_jobs
            ORDER BY created_at DESC, rowid DESC
            LIMIT ?
            """,
            (limit,),
        ).fetchall()
        return [
            {
                "media_id": r["media_id"],
                "source_type": r["source_type"],
                "title": r["title"],
                "duration": float(r["duration_sec"]),
                "chunks": json.loads(r["chunks_json"] or "[]"),
                "source_url": r["source_url"] or "",
                "created_at": r["created_at"],
            }
            for r in rows
        ]
    finally:
        conn.close()


def get_cached_chunk(media_id: str, chunk_index: int, voice: str) -> dict | None:
    """Fetch a cached chunk MP3 entry from audio_cache if present."""
    conn = get_connection()
    try:
        row = conn.execute(
            """
            SELECT media_id, chunk_index, voice, audio_path, created_at
            FROM audio_cache
            WHERE media_id = ? AND chunk_index = ? AND voice = ?
            """,
            (media_id, chunk_index, voice),
        ).fetchone()
        return dict(row) if row else None
    finally:
        conn.close()


def save_cached_chunk(media_id: str, chunk_index: int, voice: str, audio_path: str) -> None:
    """Insert or replace a synthesized chunk MP3 path in audio_cache."""
    conn = get_connection()
    try:
        conn.execute(
            """
            INSERT OR REPLACE INTO audio_cache (media_id, chunk_index, voice, audio_path, created_at)
            VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
            """,
            (media_id, chunk_index, voice, audio_path),
        )
    finally:
        conn.close()
