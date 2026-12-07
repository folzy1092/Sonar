"""Разбор `t.me/SonarMusicApp?start=…` (FIXES Э8 п. 3): каждой ссылке из сайта и приложений — свой обработчик."""

import asyncio
import re
from pathlib import Path
from types import SimpleNamespace

import pytest

from sonar.bot import handlers as H

ROOT = Path(__file__).resolve().parents[2]


@pytest.mark.parametrize("arg, action", [
    ("report", "report"), ("link_abc", "link"), ("tg_abc", "link"), ("ref_x", "home"), ("", "home"), ("reportx", "home"),
])
def test_start_action(arg, action):
    assert H.start_action(arg) == action


def test_every_start_link_in_clients_is_handled():
    found = set()
    for folder, exts in (("site/src", {".ts", ".astro", ".md", ".mdx"}), ("windows/src", {".ts", ".svelte"}),
                         ("ios/Sonar", {".swift"})):
        for path in (ROOT / folder).rglob("*"):
            if path.suffix in exts and path.is_file():
                text = path.read_text(encoding="utf-8", errors="ignore")
                found |= set(re.findall(r"SonarMusicApp\?start=([a-z]+_?)", text))
    assert "report" in found
    for arg in found:
        if arg == "ref_":      # метка приглашения: своего экрана нет, ведёт на главную (handlers.py, start ref_)
            continue
        assert H.start_action(arg if arg.endswith("_") is False else arg + "x") != "home", arg


class Shower:
    def __init__(self):
        self.shown = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append(screen)


def ctx(user):
    return SimpleNamespace(settings=None, shower=Shower(), accounts=SimpleNamespace(by_tg=lambda tg: user),
                           support=SimpleNamespace(staff_chat=1, block_of=lambda tg: None, open_ticket=lambda tg: None))


def msg(uid=5):
    return SimpleNamespace(chat=SimpleNamespace(id=uid), from_user=SimpleNamespace(id=uid))


def test_report_link_opens_bug_or_idea_for_linked_user():
    c = ctx(SimpleNamespace(login="mira"))
    asyncio.run(H.start_report(c, msg()))
    assert "Баг" in c.shower.shown[-1].html and any("report" in (b.cb or "") for row in c.shower.shown[-1].kb for b in row)


def test_report_link_asks_guest_to_link_account():
    c = ctx(None)
    asyncio.run(H.start_report(c, msg()))
    assert "Привяжи аккаунт" in c.shower.shown[-1].html
