"""Экраны «ссылка на трек или плейлист в личке» (BOT.md §2.14): карточка трека, страница списка, ошибки."""
from __future__ import annotations

from .. import list_shares, share_lookup
from .emoji import e, h
from .ui import Btn, Screen, quote

PAGE = 10
LINE_CLIP = 60    # название и исполнитель в строке списка; 10 строк должны влезать в 4096 знаков Telegram

UNSUPPORTED = ("Такую ссылку я не разбираю. Пришли ссылку на трек или плейлист из Sonar (<code>try-sonar.ru/t/…</code>, "
               "<code>/p/…</code>), SoundCloud, Яндекс Музыки или YouTube.")
LIST_CHANGED = "Список изменился"
NOT_FOUND = "Такой ссылки нет — возможно, её удалили или в коде опечатка."


def notice(text: str) -> Screen:
    return Screen(html=f"{e('info')} {text}")


def _clip(text: str, n: int = LINE_CLIP) -> str:
    return text if len(text) <= n else text[:n - 1] + "…"


def service_rows(card: dict) -> list[list[Btn]]:
    return [[Btn(share_lookup.SERVICE_NAMES[svc], share_lookup.SERVICE_ICONS[svc], url=url)]
            for svc, url in share_lookup.links(card["ids"], card.get("sl"))]


def track_card(card: dict, back_cb: str | None = None) -> Screen:
    """Название, исполнитель, длительность, кто поделился. Кнопки — только найденные точные версии."""
    lines = [f"{e('track')} <b>{h(card['t'])}</b>"]
    if card.get("a"):
        lines.append(h(card["a"]))
    clock = share_lookup.clock(card.get("d"))
    if clock:
        lines.append(f"{e('time')} {clock}")
    if card.get("by"):
        lines.append(f"{e('share')} Поделился: @{h(card['by'])}")
    kb = service_rows(card)
    if back_cb:
        kb.append([Btn("Назад к списку", "back", back_cb)])
    return Screen(html=quote("\n".join(lines)), kb=kb)


def unknown_track(svc: str, ident: str) -> Screen:
    """Сервер ничего не знает о треке: только ссылка на тот же сервис, собранная заново из id (не эхо присланной)."""
    url = share_lookup.service_url(svc, ident, ident if svc == "sc" else None)
    text = (f"{e('info')} Сервер не знает этот трек: ни названия, ни других сервисов. "
            f"Могу только открыть его там, откуда ссылка.")
    kb = [[Btn(share_lookup.SERVICE_NAMES[svc], share_lookup.SERVICE_ICONS[svc], url=url)]] if url else []
    return Screen(html=text, kb=kb)


def pages(d: dict) -> int:
    return max(1, -(-len(d["tracks"]) // PAGE))


def _track_line(n: int, t: dict) -> str:
    line = f"{n}. {h(_clip(t['title']))}"
    if t.get("artist"):
        line += f" — {h(_clip(t['artist']))}"
    clock = share_lookup.clock(round(t["duration_ms"] / 1000)) if t.get("duration_ms") else None
    return line + (f" · {clock}" if clock else "")


def list_page(d: dict, code: str, page: int) -> Screen:
    """Страница списка по 10 треков: нумерованные кнопки треков и ◀ ▶ (одно сообщение, правится)."""
    total_pages = pages(d)
    page = min(max(page, 0), total_pages - 1)
    start = page * PAGE
    chunk = d["tracks"][start:start + PAGE]
    count = d.get("total") or len(d["tracks"])
    head = [f"{e('track')} <b>{h(d['name'])}</b>"]
    author = d.get("artist") or (f"@{d['by']}" if d.get("by") else None)
    if author:
        head.append(f"{'Исполнитель' if d.get('artist') else 'Автор'}: {h(author)}")
    if d.get("artist") and d.get("by"):
        head.append(f"{e('share')} Поделился: @{h(d['by'])}")
    head.append(list_shares.tracks_word(count, "ru") + (f" (в ссылке первые {len(d['tracks'])})" if count > len(d["tracks"]) else ""))
    body = "\n".join(_track_line(start + i + 1, t) for i, t in enumerate(chunk))
    nums = [Btn(str(start + i + 1), cb=f"sh:t:{code}:{start + i}") for i in range(len(chunk))]
    kb = [nums[i:i + 5] for i in range(0, len(nums), 5)]
    if total_pages > 1:
        nav = []
        if page > 0:
            nav.append(Btn("◀", cb=f"sh:p:{code}:{page - 1}"))
        nav.append(Btn(f"{page + 1}/{total_pages}"))
        if page < total_pages - 1:
            nav.append(Btn("▶", cb=f"sh:p:{code}:{page + 1}"))
        kb.append(nav)
    return Screen(html="\n".join(head) + "\n" + quote(body), kb=kb)
