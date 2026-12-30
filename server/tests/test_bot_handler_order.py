"""Порядок обработчиков бота: aiogram берёт первый подходящий, а модули h_* регистрируются порядком импорта в handlers.py.

Если тест упал — кто-то импортировал `h_*` раньше `handlers` или переставил импорты: шаги ввода и команды окажутся
после «запасных» any_message / group_message.
"""
from sonar.bot import handlers as H

MESSAGE_ORDER = [
    "cmd_slavik",
    "cmd_start_group", "cmd_start", "cmd_giveaway", "cmd_update", "cmd_admin", "cmd_status",
    "post_message", "post_button_text", "post_button_url", "rel_url", "rel_version", "rel_notes", "rel_targets",
    "login_name", "login_password", "reg_login", "reg_password", "reg_again",
    "cmd_emoji_pack", "report_first", "cmd_pack", "pack_done", "pack_add", "any_message", "group_message",
]


def names(observer):
    return [h.callback.__name__ for h in observer.handlers]


def test_message_handlers_keep_registration_order():
    assert names(H.router.message) == MESSAGE_ORDER


def test_callback_and_join_handlers_registered_once():
    assert names(H.router.callback_query) == ["on_button"]
    assert names(H.router.chat_join_request) == ["deep_join"]
