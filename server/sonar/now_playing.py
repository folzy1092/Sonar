"""Сериализация состояния плеера для публичных профилей и интеграций."""

import re
from urllib.parse import urlsplit

# Клиент шлёт состояние раз в 30 с, пока играет (ПК `HEARTBEAT_MS`, iPhone так же). Тишина дольше —
# приложение закрыли или пропала сеть: показываем паузу, а не трек, который «играет» вечно.
STALE_MS = 90_000
SOURCES = {"sc": "soundcloud", "ym": "yandex", "yt": "youtube", "vk": "vk", "sp": "spotify", "local": "local"}
# Каноническая ссылка трека приходит от клиента: принимаем только https-адреса своего сервиса (ключ — префикс ref).
URL_MAX = 400
URL_HOSTS = {
    "sc": {"soundcloud.com", "www.soundcloud.com", "m.soundcloud.com", "on.soundcloud.com"},
    "ym": {"music.yandex.ru", "music.yandex.com", "music.yandex.by", "music.yandex.kz"},
    "sp": {"open.spotify.com"},
    "yt": {"music.youtube.com", "www.youtube.com", "youtube.com", "m.youtube.com", "youtu.be"},
    "vk": {"vk.com"},
}
_URL_BAD_CHARS = re.compile(r"""[\s\x00-\x1f\x7f"'<>`\\]""")


def _int(v, default: int = 0) -> int:
    return int(v) if isinstance(v, (int, float)) and not isinstance(v, bool) else default


def _text(v) -> str:
    return v if isinstance(v, str) else ""


def clean_url(value, source: str) -> str | None:
    """Ссылка клиента на трек сервиса `source` (префикс ref) или None: только https, без логина / пароля / порта, хост —
    из белого списка этого сервиса, длина ≤ 400. Сервер ссылку сам не строит и из id не выводит."""
    hosts = URL_HOSTS.get(source)
    if not hosts or not isinstance(value, str) or not value or len(value) > URL_MAX or _URL_BAD_CHARS.search(value):
        return None
    try:
        u = urlsplit(value)
        port = u.port
    except ValueError:
        return None
    if u.scheme != "https" or u.username is not None or u.password is not None or port is not None:
        return None
    return value if (u.hostname or "") in hosts else None


def _played(state: dict, prefix: str) -> tuple[str | None, str | None]:
    """(played_source, played_url): откуда реально идёт звук, если не с выбранного сервиса (фолбэк), иначе (None, None)."""
    played = state.get("played")
    if not isinstance(played, dict):
        return None, None
    src = played.get("source")
    if not isinstance(src, str) or src not in SOURCES or src == prefix:
        return None, None
    return SOURCES[src], clean_url(played.get("url"), src)


def now_json(state: dict | None, heartbeat_at: int | None, now: int) -> dict:
    """Ответ `/oauth/now` в формате, который ждут внешние виджеты, из последнего PlayerState (чистая функция — для тестов).

    `id` / `track_id` / `source` — выбранный трек и его сервис; `url` — его ссылка на этом сервисе (от клиента, может быть
    None); `played_source` / `played_url` — сервис, откуда реально идёт звук, только при фолбэке (иначе None).
    `position_ms` — позиция на момент `updated_at` (когда пришёл снимок), досчитывает читатель.
    Сервер сам не прибавляет `now − updated_at`, иначе читатель прибавит ещё раз и будет спешить на возраст снимка."""
    updated = heartbeat_at or now
    ref = state.get("ref") if state else None
    if not isinstance(ref, str) or ":" not in ref:
        return {"is_playing": False, "position_ms": 0, "state": "stopped", "track": None, "updated_at": updated}
    prefix, track_id = ref.split(":", 1)
    meta = state.get("track") if isinstance(state.get("track"), dict) else {}
    playing = bool(state.get("is_playing")) and now - updated <= STALE_MS
    duration_ms = max(_int(meta.get("duration_ms")), 0)
    position = _int(state.get("position_ms"))
    if duration_ms:
        position = min(position, duration_ms)
    position = max(position, 0)
    cover = meta.get("cover_url")
    album = meta.get("album")
    album_title = _text(album.get("title")) if isinstance(album, dict) else ""
    played_source, played_url = _played(state, prefix)
    track = {
        "album": {"title": album_title} if album_title else None,
        "artist": _text(meta.get("artist")),
        "context": state.get("context") if isinstance(state.get("context"), str) else None,
        "cover_art": cover if isinstance(cover, str) and cover else None,
        "duration": duration_ms // 1000,
        "duration_ms": duration_ms,
        "id": track_id,
        "is_playing": playing,
        "played_source": played_source,
        "played_url": played_url,
        "position_ms": position,
        "source": SOURCES.get(prefix, prefix),
        "title": _text(meta.get("title")),
        "track_id": track_id,
        "updated_at": updated,
        "url": clean_url(meta.get("url"), prefix),
    }
    return {"is_playing": playing, "position_ms": position, "state": "playing" if playing else "paused",
            "track": track, "updated_at": updated}
