"""Тексты и кнопки экранов бота по docs/BOT.md (вид сверен с макетом server/bot/mockup).

Экраны разложены по модулям: `s_base` (общее), `s_account` (вход, профиль, сервисы, друзья, сообщения), `s_releases`
(версии, релизы, пост), `s_builds` (выпуск сборок), `s_admin` (статус, обновление, /admin). Здесь — одна точка входа:
снаружи берут `screens.xxx` / `S.xxx`, имена те же, что до разбиения. Новый экран — в подходящий `s_*.py`; имя
подхватится само (star-импорт), приватные (`_x`) — добавить в списки ниже.
"""
from __future__ import annotations

from .s_account import *  # noqa: F401,F403
from .s_admin import *  # noqa: F401,F403
from .s_base import *  # noqa: F401,F403
from .s_builds import *  # noqa: F401,F403
from .s_releases import *  # noqa: F401,F403
# приватные имена star-импорт не берёт
from .s_account import _when  # noqa: F401
from .s_admin import _mark, _sha, _st, _tree, _update_lines  # noqa: F401
from .s_builds import _build_buttons, _build_line, _ver  # noqa: F401
from .s_releases import _audience, _latest_release  # noqa: F401
