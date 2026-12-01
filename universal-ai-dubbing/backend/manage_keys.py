"""CLI tool to manage access keys and device bindings."""

from __future__ import annotations

import argparse
import secrets
import sys
from datetime import datetime, timedelta, timezone

from database import (
    create_user,
    get_user,
    init_db,
    list_users,
    reset_user_devices,
    set_user_active,
)


def _generate_key() -> str:
    """Generate a random key in UZ-XXXX-XXXX format."""
    part1 = secrets.token_hex(2).upper()
    part2 = secrets.token_hex(2).upper()
    return f"UZ-{part1}-{part2}"


def cmd_add(args: argparse.Namespace) -> int:
    """Create a new user access key."""
    key = (args.key or "").strip() or _generate_key()
    if get_user(key) is not None:
        print(f"Xato: '{key}' kaliti allaqachon mavjud.", file=sys.stderr)
        return 1

    expires_at: str | None = None
    if args.days is not None:
        expires_at = (datetime.now(timezone.utc) + timedelta(days=args.days)).isoformat()

    user = create_user(
        access_key=key,
        name=args.name.strip(),
        max_devices=args.devices,
        expires_at=expires_at,
    )
    print(
        f"Yaratildi: key={user['access_key']} | ism={user['name']} "
        f"| max_devices={user['max_devices']} | expires_at={user['expires_at'] or 'cheksiz'}"
    )
    return 0


def cmd_list(_args: argparse.Namespace) -> int:
    """Print all users and their device counts."""
    users = list_users()
    if not users:
        print("Foydalanuvchilar topilmadi.")
        return 0

    header = f"{'KEY':<16} {'ISM':<20} {'HOLAT':<10} {'QURILMA':<10} {'MUDDAT'}"
    print(header)
    print("-" * len(header))
    for u in users:
        status = "faol" if u["is_active"] else "blok"
        devices = f"{u['devices_used']}/{u['max_devices']}"
        expires = u["expires_at"] or "cheksiz"
        print(f"{u['access_key']:<16} {u['name']:<20} {status:<10} {devices:<10} {expires}")
    return 0


def cmd_block(args: argparse.Namespace) -> int:
    """Block an access key."""
    if not set_user_active(args.key, False):
        print(f"Xato: '{args.key}' kaliti topilmadi.", file=sys.stderr)
        return 1
    print(f"Bloklandi: {args.key}")
    return 0


def cmd_unblock(args: argparse.Namespace) -> int:
    """Unblock an access key."""
    if not set_user_active(args.key, True):
        print(f"Xato: '{args.key}' kaliti topilmadi.", file=sys.stderr)
        return 1
    print(f"Faollashtirildi: {args.key}")
    return 0


def cmd_reset_devices(args: argparse.Namespace) -> int:
    """Clear all bound devices for an access key."""
    if get_user(args.key) is None:
        print(f"Xato: '{args.key}' kaliti topilmadi.", file=sys.stderr)
        return 1
    removed = reset_user_devices(args.key)
    print(f"Tozalandi ({args.key}): {removed} ta qurilma o'chirildi.")
    return 0


def build_parser() -> argparse.ArgumentParser:
    """Configure CLI argument parser."""
    parser = argparse.ArgumentParser(description="Universal AI Tarjimon v3 kalit boshqaruvi")
    sub = parser.add_subparsers(dest="command", required=True)

    p_add = sub.add_parser("add", help="Yangi kalit qo'shish")
    p_add.add_argument("name", help="Foydalanuvchi ismi")
    p_add.add_argument("--days", type=int, default=None, help="Amal qilish muddati (kun)")
    p_add.add_argument("--devices", type=int, default=2, help="Maksimal qurilmalar soni")
    p_add.add_argument("--key", type=str, default=None, help="Ixtiyoriy maxsus kalit")
    p_add.set_defaults(func=cmd_add)

    p_list = sub.add_parser("list", help="Barcha kalitlar ro'yxati")
    p_list.set_defaults(func=cmd_list)

    p_block = sub.add_parser("block", help="Kalitni bloklash")
    p_block.add_argument("key", help="Kirish kaliti")
    p_block.set_defaults(func=cmd_block)

    p_unblock = sub.add_parser("unblock", help="Kalitni faollashtirish")
    p_unblock.add_argument("key", help="Kirish kaliti")
    p_unblock.set_defaults(func=cmd_unblock)

    p_reset = sub.add_parser("reset-devices", help="Bog'langan qurilmalarni tozalash")
    p_reset.add_argument("key", help="Kirish kaliti")
    p_reset.set_defaults(func=cmd_reset_devices)

    return parser


def main() -> int:
    """Run CLI command."""
    init_db()
    parser = build_parser()
    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
