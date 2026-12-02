"""Картинка-превью профиля для ссылок (`GET /api/public/users/{ник}/og.png`, SITE_PROFILE.md «Open Graph»).

1200×630: фон профиля (или баннер, или градиент цвета профиля), аватар (или первая буква), имя, `@ник` и
«N ч музыки» — только если статистика открыта гостю. Коллажа обложек нет: обложки лежат на CDN сервисов, а их
адреса пишет клиент — сервер по чужим адресам не ходит.

Сборка — `inputs()` в потоке запроса (база), рисование — `draw()` в отдельном потоке: Pillow держит процессор
десятки миллисекунд. Готовые картинки — в кэше по входным данным, сменился профиль — сменился ключ.
"""
from __future__ import annotations

import io
import sqlite3
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont, ImageOps

from . import profile_look, public_profile

W, H = 1200, 630
BASE = (14, 15, 18)
TEXT = (244, 244, 245)
DIM = (161, 161, 170)
AVATAR = 240
PAD = 96
NAME_SIZES = (76, 64, 54, 46)
NAME_MAX_W = W - PAD * 2 - AVATAR - 48
# фон профиля — 960×540; больше этого в картинке профиля не бывает, а распаковка огромной — нагрузка на сервер
SOURCE_MAX_PX = 2048 * 2048
CACHE_MAX = 100
FONTS = Path(__file__).parent / "assets"
DEFAULT_COLOR = "#4c8dff"
# цвета профиля — как PROFILE_COLORS в windows/src/lib/profile-look.ts
HEX = {"red": "#ff5a5f", "orange": "#ff9f43", "yellow": "#ffd23f", "lime": "#a3e635", "green": "#2ecc71",
       "teal": "#22d3c5", "blue": "#4c8dff", "violet": "#8b5cf6", "pink": "#f472b6", "white": "#f4f4f5"}
HOURS = {"ru": "{n} ч музыки", "en": "{n} h of music", "uk": "{n} год музики", "es": "{n} h de música",
         "de": "{n} Std. Musik", "pl": "{n} godz. muzyki"}
LANGS = tuple(HOURS)
_cache: dict[tuple, bytes] = {}


@dataclass(frozen=True)
class OgInputs:
    name: str
    nick: str
    color: str
    hours: int | None
    lang: str
    avatar: bytes | None
    backdrop: bytes | None
    key: tuple


def _hours(con: sqlite3.Connection, user_id: str) -> int | None:
    """Часы музыки — как в разделе статистики профиля, и только если её видит гость."""
    settings = public_profile.for_viewer(con, user_id, None, public_profile._settings(con, user_id))
    if not public_profile._open(settings, "stats"):
        return None
    ms = con.execute("SELECT COALESCE(SUM(listened_ms), 0) FROM plays WHERE user_id = ?", (user_id,)).fetchone()[0]
    return int(ms // 3_600_000) or None


def inputs(con: sqlite3.Connection, user: sqlite3.Row, lang: str) -> OgInputs:
    uid = user["id"]
    style = profile_look.nick_styles(con, [uid])[uid]
    avatar = profile_look.image(con, uid, "avatar")
    backdrop = profile_look.image(con, uid, "background") or profile_look.image(con, uid, "banner")
    name = public_profile._text(user["display_name"]) or user["username"]
    color = HEX.get(style.get("color", ""), DEFAULT_COLOR)
    hours = _hours(con, uid)
    lang = lang if lang in LANGS else "en"
    key = (uid, name, user["username"], color, hours, lang,
           avatar[2] if avatar else None, backdrop[2] if backdrop else None)
    return OgInputs(name, user["username"], color, hours, lang,
                    avatar[0] if avatar else None, backdrop[0] if backdrop else None, key)


def cached(data: OgInputs) -> bytes | None:
    return _cache.get(data.key)


def remember(data: OgInputs, png: bytes) -> None:
    if len(_cache) >= CACHE_MAX:
        _cache.pop(next(iter(_cache)))
    _cache[data.key] = png


@lru_cache(maxsize=16)
def _font(weight: int, size: int) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(str(FONTS / f"fira-sans-{weight}.ttf"), size)


# Заведомо отсутствующий в шрифте символ: вместо него Pillow рисует квадрат `.notdef` — с ним и сравниваем.
_NOTDEF = "\U0010fffd"


def _printable(font: ImageFont.FreeTypeFont, text: str) -> str:
    """Без символов, которых нет в шрифте (эмодзи, иероглифы): вместо них Pillow рисует квадраты."""
    box = _mask(font, _NOTDEF)
    kept = "".join(ch for ch in text if ch.isspace() or _mask(font, ch) != box)
    return " ".join(kept.split())


def _mask(font: ImageFont.FreeTypeFont, text: str) -> tuple[tuple[int, int], bytes]:
    mask = font.getmask(text)
    return mask.size, bytes(mask)


def _fit(text: str, weight: int, sizes: tuple[int, ...], max_w: int) -> tuple[str, ImageFont.FreeTypeFont]:
    """Самый крупный размер, в который строка влезает; не влезла и в мелкий — обрезаем с «…»."""
    for size in sizes:
        font = _font(weight, size)
        if font.getlength(text) <= max_w:
            return text, font
    font = _font(weight, sizes[-1])
    while text and font.getlength(text + "…") > max_w:
        text = text[:-1]
    return text.rstrip() + "…", font


def _open(raw: bytes | None) -> Image.Image | None:
    if raw is None:
        return None
    try:
        img = Image.open(io.BytesIO(raw))
        if img.width * img.height > SOURCE_MAX_PX:
            return None
        return img.convert("RGB")
    except (OSError, ValueError, Image.DecompressionBombError):
        return None


def _rgb(hex_color: str) -> tuple[int, int, int]:
    return int(hex_color[1:3], 16), int(hex_color[3:5], 16), int(hex_color[5:7], 16)


def _backdrop(data: OgInputs) -> Image.Image:
    img = _open(data.backdrop)
    if img is not None:
        img = ImageOps.fit(img, (W, H)).filter(ImageFilter.GaussianBlur(6))
        return Image.blend(img, Image.new("RGB", (W, H), BASE), 0.6)
    # без картинки — свечение цвета профиля из левого верхнего угла
    glow = Image.linear_gradient("L").rotate(45, expand=True).resize((W, H)).point(lambda v: int(v * 0.55))
    return Image.composite(Image.new("RGB", (W, H), BASE), Image.new("RGB", (W, H), _rgb(data.color)), glow)


def _avatar(data: OgInputs) -> Image.Image:
    mask = Image.new("L", (AVATAR, AVATAR), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, AVATAR - 1, AVATAR - 1), fill=255)
    img = _open(data.avatar)
    if img is None:
        img = Image.new("RGB", (AVATAR, AVATAR), _rgb(data.color))
        letter = _printable(_font(800, 110), data.name[:1].upper()) or data.nick[:1].upper()
        ImageDraw.Draw(img).text((AVATAR / 2, AVATAR / 2), letter, font=_font(800, 110), fill=BASE, anchor="mm")
    else:
        img = ImageOps.fit(img, (AVATAR, AVATAR))
    out = Image.new("RGBA", (AVATAR, AVATAR))
    out.paste(img, (0, 0), mask)
    return out


def draw(data: OgInputs) -> bytes:
    canvas = _backdrop(data)
    top = (H - AVATAR) // 2 - 20
    avatar = _avatar(data)
    canvas.paste(avatar, (PAD, top), avatar)
    pen = ImageDraw.Draw(canvas)
    x = PAD + AVATAR + 48
    name = _printable(_font(800, NAME_SIZES[0]), data.name) or data.nick
    name, name_font = _fit(name, 800, NAME_SIZES, NAME_MAX_W)
    pen.text((x, top + 40), name, font=name_font, fill=TEXT)
    nick, nick_font = _fit(f"@{data.nick}", 500, (36,), NAME_MAX_W)
    pen.text((x, top + 58 + name_font.size), nick, font=nick_font, fill=DIM)
    if data.hours:
        hours = HOURS[data.lang].format(n=f"{data.hours:,}".replace(",", " "))
        pen.text((x, top + 116 + name_font.size), hours, font=_font(800, 36), fill=_rgb(data.color))
    pen.text((PAD, H - 72), "Sonar", font=_font(800, 32), fill=TEXT)
    pen.text((W - PAD, H - 72), "try-sonar.ru", font=_font(500, 28), fill=DIM, anchor="ra")
    out = io.BytesIO()
    canvas.save(out, "PNG", optimize=True)
    return out.getvalue()
