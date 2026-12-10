"""Обработчики бота @SonarMusicApp (BOT.md): команды, кнопки, шаги ввода, обращения.

Точка входа и ре-экспорт: код разнесён по модулям `h_*.py`. Все модули вешают обработчики на один общий `router`
(`h_base.router`), поэтому ПОРЯДОК ИМПОРТА НИЖЕ — это порядок регистрации: aiogram берёт первый подходящий обработчик
(шаги ввода по состояниям FSM раньше «запасных» `any_message` / `group_message`). Не переставлять.
"""
from __future__ import annotations

import asyncio  # noqa: F401 — тесты подменяют `handlers.asyncio.create_task`, `handlers.time.monotonic`
import time  # noqa: F401

from .h_base import (  # noqa: F401
    Ctx,
    delete_quietly,
    home,
    LINK_TTL_S,
    Login,
    PackAdd,
    Post,
    profile_screen,
    Reg,
    RelAdd,
    Report,
    report_gate,
    router,
    say,
    staff_only,
    STATUS_GROUP_GAP_S,
)
from .h_commands import cmd_start, cmd_start_group, start_action, _start_group_last, start_report  # noqa: F401
from .h_link import (  # noqa: F401
    dm_button,
    dm_notice,
    friend_button,
    friend_notice,
    group_notice,
    link_button,
    LINK_GONE,
    quick_link,
    reaction_notice,
    start_link,
    telegram_linked,
)
from .h_admin import (  # noqa: F401
    admin_button,
    _admin_menu,
    _admin_url,
    announce_part,
    announce_update,
    _audit,
    cmd_admin,
    cmd_status,
    cmd_update,
    deep_join,
    _delete_later,
    _https_base,
    PASSWORD_SHOWN_S,
    _status_group_last,
    status_screen,
    update_button,
)
from .h_releases import (  # noqa: F401
    post_button,
    post_button_text,
    post_button_url,
    post_footer,
    post_markup,
    post_message,
    preset_url,
    preview_options_of,
    published,
    published_url,
    rel_admin_screen,
    rel_button,
    rel_notes,
    rel_targets,
    rel_url,
    rel_version,
    report_url,
    send_alert,
    send_post,
    staff_button,
    _tg_handle,
    versions_screen,
)
from .h_input import login_name, login_password, reg_again, reg_login, reg_password  # noqa: F401
from .h_buttons import GUEST_OK, on_button, report_button  # noqa: F401
from .h_emoji import (  # noqa: F401
    BADGE_SRC,
    cmd_emoji_pack,
    copy_picked,
    drop_unused,
    own_ids,
    PACK_EMOJI,
    patient,
    swap_badges,
)
from .h_share import share_button, share_message, share_screen  # noqa: F401
from .h_support import ack, _albums, report_first  # noqa: F401
from .h_pack import cmd_pack, pack_add, pack_done, PACK_HELP, _placeholder  # noqa: F401
from .h_tail import any_message, group_message, reply_result_text, _started  # noqa: F401
