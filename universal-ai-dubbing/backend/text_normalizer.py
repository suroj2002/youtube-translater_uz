"""Uzbek text normalization for natural Edge-TTS pronunciation."""

from __future__ import annotations

import re

# Unify all apostrophe-like characters used in Uzbek Latin text
_APOSTROPHE_CHARS = "'’‘`ʼˈ´"

_OG_PATTERN = re.compile(rf"([oOgG])[{re.escape(_APOSTROPHE_CHARS)}]")
_GLOTTAL_PATTERN = re.compile(rf"([A-Za-z])[{re.escape(_APOSTROPHE_CHARS)}]([A-Za-z])")

# Bracketed stage annotations like [Music], [Applause], [musiqa]
_BRACKET_BLOCK_RE = re.compile(r"\[[^\]]*\]")

# Currency patterns: $100 -> 100 dollar, 100$ -> 100 dollar
_PREFIX_DOLLAR_RE = re.compile(r"\$\s*(\d+(?:[.,]\d+)?)")
_SUFFIX_DOLLAR_RE = re.compile(r"(\d+(?:[.,]\d+)?)\s*\$")
_PREFIX_EURO_RE = re.compile(r"€\s*(\d+(?:[.,]\d+)?)")
_SUFFIX_EURO_RE = re.compile(r"(\d+(?:[.,]\d+)?)\s*€")
_PERCENT_NUM_RE = re.compile(r"(\d+(?:[.,]\d+)?)\s*%")

# Unwanted markdown / symbol characters
_NOISE_CHARS_RE = re.compile(r"[*#_`~\[\]<>|\\^]+")
_MULTI_SPACE_RE = re.compile(r"\s+")

# Common abbreviations -> phonetic Uzbek pronunciation
_ABBREVIATIONS: tuple[tuple[re.Pattern[str], str], ...] = tuple(
    (re.compile(rf"\b{abbr}\b"), spoken)
    for abbr, spoken in (
        ("HTTPS", "eych-ti-ti-pi-es"),
        ("HTTP", "eych-ti-ti-pi"),
        ("HTML", "eych-ti-em-el"),
        ("JSON", "jeyson"),
        ("CSS", "si-es-es"),
        ("SQL", "es-kyu-el"),
        ("API", "ey-pi-ay"),
        ("URL", "havola"),
        ("APK", "ey-pi-key"),
        ("PDF", "pi-di-ef"),
        ("CPU", "protsessor"),
        ("GPU", "videokarta"),
        ("RAM", "tezkor xotira"),
        ("AI", "sunʼiy intellekt"),
        ("IT", "ay-ti"),
        ("UI", "yu-ay"),
        ("UX", "yu-iks"),
    )
)


def _replace_og(match: re.Match[str]) -> str:
    """Convert o'/g' variants to standard Uzbek oʻ/gʻ modifier letter."""
    return f"{match.group(1)}\u02bb"


def normalize_uzbek_for_tts(text: str) -> str:
    """Normalize Uzbek text so Edge-TTS pronounces letters, symbols, and terms cleanly."""
    if not text:
        return ""

    cleaned = _BRACKET_BLOCK_RE.sub(" ", text)

    # Currency & percentage symbols
    cleaned = _PREFIX_DOLLAR_RE.sub(r"\1 dollar", cleaned)
    cleaned = _SUFFIX_DOLLAR_RE.sub(r"\1 dollar", cleaned)
    cleaned = cleaned.replace("$", " dollar ")

    cleaned = _PREFIX_EURO_RE.sub(r"\1 yevro", cleaned)
    cleaned = _SUFFIX_EURO_RE.sub(r"\1 yevro", cleaned)
    cleaned = cleaned.replace("€", " yevro ")

    cleaned = _PERCENT_NUM_RE.sub(r"\1 foiz", cleaned)
    cleaned = cleaned.replace("%", " foiz ")

    # 1) Uzbek oʻ / gʻ and glottal stop (tutuq belgisi ʼ) before stripping stray backticks
    cleaned = _OG_PATTERN.sub(_replace_og, cleaned)
    cleaned = _GLOTTAL_PATTERN.sub("\\1\u02bc\\2", cleaned)

    # 2) Remove markdown & special symbols (_, *, #, etc.) so word boundaries work cleanly
    cleaned = _NOISE_CHARS_RE.sub(" ", cleaned)

    # 3) Expand abbreviations into natural Uzbek speech
    for pattern, spoken in _ABBREVIATIONS:
        cleaned = pattern.sub(spoken, cleaned)

    cleaned = _MULTI_SPACE_RE.sub(" ", cleaned).strip()
    return cleaned
