"""Access key and device binding authentication dependencies."""

from __future__ import annotations

from datetime import datetime, timezone

from fastapi import Header, HTTPException

from database import bind_or_touch_device, get_user


def _is_expired(expires_at: str | None) -> bool:
    """Return True if expires_at is set and invalid or already in the past (UTC)."""
    if not expires_at:
        return False
    try:
        dt = datetime.fromisoformat(str(expires_at).strip())
    except ValueError:
        return True
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt < datetime.now(timezone.utc)


def verify_access(
    x_access_key: str | None = Header(default=None, alias="X-Access-Key"),
    x_device_id: str | None = Header(default=None, alias="X-Device-Id"),
    x_device_name: str | None = Header(default=None, alias="X-Device-Name"),
) -> dict:
    """Validate X-Access-Key, check expiration, and enforce max_devices limit."""
    key = (x_access_key or "").strip()
    if not key:
        raise HTTPException(status_code=401, detail="Kirish kaliti talab qilinadi")

    user = get_user(key)
    if user is None:
        raise HTTPException(status_code=401, detail="Kirish kaliti noto'g'ri")

    if int(user["is_active"]) == 0:
        raise HTTPException(status_code=401, detail="Kirish kaliti bloklangan")

    if _is_expired(user["expires_at"]):
        raise HTTPException(status_code=401, detail="Kirish kalitining muddati tugagan")

    device_id = (x_device_id or "").strip()
    if not device_id:
        raise HTTPException(status_code=400, detail="X-Device-Id headeri talab qilinadi")

    device_name = (x_device_name or "").strip()
    allowed, devices_used, max_devices = bind_or_touch_device(key, device_id, device_name)
    if not allowed:
        raise HTTPException(status_code=403, detail="Qurilmalar limiti to'lgan")

    return {
        "access_key": key,
        "name": user["name"],
        "max_devices": max_devices,
        "devices_used": devices_used,
        "expires_at": user["expires_at"],
        "device_id": device_id,
    }
