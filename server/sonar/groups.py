"""Групповые чаты «Общий» и «Deep» (docs/COMMUNITY.md Э4, API.md «Групповые чаты»): хранение 30 дней,
без сквозного шифрования (как у ЛС, dm.py).

- `public` — читают и пишут все вошедшие; `deep` — только с действующей подпиской Sonar Deep (`subs.py`), владелец и
  помощники (`staff`) — всегда;
- кончилась подписка — чат пропадает из списка, история не отдаётся (403 `deep_required`);
- лимит: 1 сообщение в `MIN_GAP_S` и `PER_MINUTE` в минуту на человека (429 `too_fast`, `retry_after`);
- мут (`group_mutes`) — 403 `muted` с `until`; ставят и снимают только модераторы (владелец и `moderation`);
- ссылки в тексте — только `try-sonar.ru` и сервисы музыки, иначе 400 `link_not_allowed`;
- вложения — только `track` (как у ЛС), правка — своё и не старше 48 ч, удалить — своё или модератором;
- автора, которого получатель заблокировал, получатель не видит (ни в ленте, ни в живых событиях, ни в «непрочитанных»);
- прочитанность — отметка времени на человека и чат (`group_reads`);
- чистка — раз в час при работе (`prune`), как у ЛС.
"""
from __future__ import annotations

import re
import secrets
import sqlite3
import time
from collections import defaultdict, deque
from urllib.parse import urlsplit

from . import dm, staff, subs
from . import friends as F
from .admin.users import audit
from .db import now_ms, tx

CHATS = {"public": "Общий", "deep": "Deep"}
TEXT_MAX = dm.TEXT_MAX
ATTACH_MAX = dm.ATTACH_MAX
EDIT_MS = dm.EDIT_MS
RETENTION_MS = dm.RETENTION_MS
PAGE = 50
MIN_GAP_S = 2.0
PER_MINUTE = 20
MUTE_MAX_MIN = 366 * 24 * 60
REASON_MAX = 200
MENTIONS_MAX = 5
PRUNE_EVERY_S = 3600
_ID = re.compile(r"m_[A-Za-z0-9_-]{6,40}")

# Разрешённые для ссылок домены (сам домен и любые поддомены).
LINK_DOMAINS = ("try-sonar.ru", "soundcloud.com", "music.yandex.ru", "music.yandex.com", "open.spotify.com",
                "music.youtube.com", "youtube.com", "youtu.be", "music.apple.com")
# Любой токен «хост.зона» с буквенной зоной (вкл. кириллицу и punycode) и любой IP — ссылка. Расширения файлов
# («трек.mp3» без схемы и пути) — не ссылка. Зоны, совпадающие с расширениями (.zip, .md, .mov), в список не входят.
FILE_EXT = frozenset("mp3 flac wav m4a ogg opus aac txt jpg jpeg png gif webp pdf doc docx mp4 mkv json csv".split())
_TOKEN = re.compile(r"(?<![\w-])(?:[\w-]+\.)+[\w-]+")
_IP = re.compile(r"\d{1,3}(?:\.\d{1,3}){3}")
_NESTED = re.compile(r"//([^\s/?#]+)")
# Картинки вложений — только с CDN сервисов, чужой адрес = трекер и утечка IP (cover_url иначе None).
COVER_EXACT = ("avatars.yandex.net", "i.scdn.co", "i.ytimg.com")
COVER_SUFFIX = ("sndcdn.com", "googleusercontent.com", "mzstatic.com")
_MENTION = re.compile(r"(?<![\w@])@([A-Za-z0-9_]{2,32})")

_clock = time.monotonic              # подменяется в тестах
_hits: dict[str, deque[float]] = defaultdict(deque)
_last_prune = 0.0


class GroupError(Exception):
    def __init__(self, status: int, code: str, message: str, extra: dict | None = None):
        super().__init__(message)
        self.status, self.code, self.message, self.extra = status, code, message, extra


# ---- доступ ----

def is_owner(con: sqlite3.Connection, user_id: str, owner_tg_id: int | None) -> bool:
    if not owner_tg_id:
        return False
    return con.execute("SELECT 1 FROM users WHERE id = ? AND tg_id = ?", (user_id, owner_tg_id)).fetchone() is not None


def is_moderator(con: sqlite3.Connection, user_id: str, owner_tg_id: int | None) -> bool:
    """Владелец или помощник с правом `moderation` (заблокированный помощник прав не имеет)."""
    return is_owner(con, user_id, owner_tg_id) or "moderation" in staff.perms_of_user(con, user_id)


def _privileged(con: sqlite3.Connection, user_id: str, owner_tg_id: int | None) -> bool:
    """Владелец и любые помощники видят `deep` и без подписки."""
    return is_owner(con, user_id, owner_tg_id) or bool(staff.perms_of_user(con, user_id))


def can_read(con: sqlite3.Connection, user_id: str, chat: str, owner_tg_id: int | None, now: int | None = None) -> bool:
    if chat not in CHATS:
        return False
    if chat != "deep":
        return True
    return subs.effective(con, user_id, now) is not None or _privileged(con, user_id, owner_tg_id)


def _need_read(con, user_id, chat, owner_tg_id, now=None) -> None:
    if chat not in CHATS:
        raise GroupError(404, "not_found", "Такого чата нет")
    if not can_read(con, user_id, chat, owner_tg_id, now):
        raise GroupError(403, "deep_required", "Чат открыт только с подпиской Sonar Deep")


def readers(con: sqlite3.Connection, chat: str, user_ids, owner_tg_id: int | None, now: int | None = None) -> set[str]:
    """Кто из этих пользователей может читать чат — одним проходом (для живой рассылки и пушей)."""
    ids = set(user_ids)
    if chat not in CHATS or not ids:
        return set()
    if chat != "deep":
        return ids
    now = now or now_ms()
    q = ",".join("?" * len(ids))
    ok = subs.deep_ids(con, ids, now)
    ok |= {r[0] for r in con.execute(f"SELECT user_id FROM staff WHERE user_id IN ({q})", tuple(ids))
           if staff.perms_of_user(con, r[0])}
    if owner_tg_id:
        ok |= {r[0] for r in con.execute(f"SELECT id FROM users WHERE id IN ({q}) AND tg_id = ?", (*ids, owner_tg_id))}
    return ok & ids


# ---- сообщения ----

def clean_attachments(raw) -> list[dict]:
    if raw is None:
        return []
    if not isinstance(raw, list) or len(raw) > ATTACH_MAX:
        raise GroupError(400, "too_many_attachments", f"Не больше {ATTACH_MAX} вложений")
    out = [a for a in (dm.clean_attachment(x) for x in raw) if a and a["kind"] == "track"]   # в чатах — только треки
    for a in out:
        if a.get("cover_url") and not _cover_ok(a["cover_url"]):
            a["cover_url"] = None
    return out


def _clean_text(text) -> str:
    try:
        return dm.clean_text(text)
    except dm.DMError as e:
        raise GroupError(e.status, e.code, e.message) from None


def _host_allowed(host: str) -> bool:
    host = host.removeprefix("www.")
    return any(host == d or host.endswith("." + d) for d in LINK_DOMAINS)


def _host_bad(host: str, bare: bool) -> bool:
    """Хост не из списка: IP и «имя.буквенная_зона» — да; числа («3.14»), одиночные буквы («т.е») и,
    без схемы и пути, расширения файлов — нет."""
    host = host.lower().rstrip(".")
    if _host_allowed(host):
        return False
    if _IP.fullmatch(host):
        return True
    last = host.rsplit(".", 1)[-1]
    if not (last.isalpha() or last.startswith("xn--")) or (len(last) < 2 and not last.startswith("xn--")):
        return False
    return not (bare and last in FILE_EXT)


def check_links(text: str) -> None:
    """Любой адрес в тексте — только с разрешённого домена, иначе 400 `link_not_allowed`. Обратные слэши считаются
    прямыми (браузер так и делает), схема не нужна: проверяется каждый токен «хост.зона»."""
    for chunk in text.replace("\\", "/").split():
        bare = "/" not in chunk
        for m in _TOKEN.finditer(chunk):
            if _host_bad(m.group(0), bare):
                raise GroupError(400, "link_not_allowed", "Ссылки — только на try-sonar.ru и сервисы музыки")
            rest = chunk[m.end():]
            if rest.startswith("/"):     # дальше путь разрешённого сайта; ловим лишь вложенный адрес (`/r?u=//evil.ru`)
                for n in _NESTED.finditer(rest):
                    h = n.group(1).split("@")[-1].split(":")[0]
                    if "." in h and _host_bad(h, False):
                        raise GroupError(400, "link_not_allowed", "Ссылки — только на try-sonar.ru и сервисы музыки")
                break


def _cover_ok(url: str) -> bool:
    try:
        u = urlsplit(url)
        host = (u.hostname or "").lower()
    except ValueError:
        return False
    return u.scheme == "https" and (host in COVER_EXACT or any(host == d or host.endswith("." + d) for d in COVER_SUFFIX))


def _authors(con: sqlite3.Connection, rows, now: int) -> dict[str, dict]:
    """Авторы страницы одним запросом: {id: {username, display_name, avatar_url, deep}}."""
    ids = sorted({r["from_id"] for r in rows})
    if not ids:
        return {}
    q = ",".join("?" * len(ids))
    deep = subs.deep_ids(con, ids, now)
    users = con.execute(f"SELECT id, username, display_name FROM users WHERE id IN ({q})", ids).fetchall()
    return {u["id"]: {**card, "deep": u["id"] in deep} for u, card in zip(users, F.members(con, users))}


def _gone() -> dict:
    return {"username": None, "display_name": "—", "avatar_url": None, "deep": False}


def _render(rows, authors: dict[str, dict]) -> list[dict]:
    import json
    out = []
    for r in rows:
        a = authors.get(r["from_id"]) or _gone()
        atts = [] if r["deleted"] else json.loads(r["attachments"] or "[]")
        out.append({"id": r["id"], "chat_id": r["chat_id"], "from": a["username"], "author": a, "text": r["text"],
                    "attachments": atts, "reply_to": r["reply_to"], "sent_at": r["sent_at"],
                    "edited_at": r["edited_at"], "deleted": bool(r["deleted"])})
    return out


def render_rows(con: sqlite3.Connection, rows) -> list[dict]:
    return _render(rows, _authors(con, rows, now_ms()))


def get_message(con: sqlite3.Connection, mid: str) -> dict | None:
    r = con.execute("SELECT * FROM group_messages WHERE id = ?", (mid,)).fetchone()
    return render_rows(con, [r])[0] if r else None


_NOT_BLOCKED = " AND from_id NOT IN (SELECT blocked_id FROM user_blocks WHERE user_id = ?)"


def messages(con: sqlite3.Connection, me: str, chat: str, owner_tg_id: int | None, before: int | None = None,
             limit: int = PAGE, before_id: str | None = None) -> list[dict]:
    """Страница ленты (старые первыми); курсор — как у ЛС. Заблокированных мной авторов в ней нет."""
    _need_read(con, me, chat, owner_tg_id)
    t = before if before else 2**62
    rows = con.execute("SELECT * FROM group_messages WHERE chat_id = ? AND (sent_at < ? OR (sent_at = ? AND id < ?))"
                       + _NOT_BLOCKED + " ORDER BY sent_at DESC, id DESC LIMIT ?",
                       (chat, t, t, before_id or "", me, max(1, min(limit, PAGE)))).fetchall()
    return render_rows(con, list(reversed(rows)))


def chats(con: sqlite3.Connection, me: str, owner_tg_id: int | None) -> list[dict]:
    """Доступные чаты: последнее сообщение и непрочитанные (один запрос на подсчёт, по запросу на последнее — чатов три)."""
    open_ = [c for c in CHATS if can_read(con, me, c, owner_tg_id)]
    if not open_:
        return []
    now = now_ms()
    # первый заход в чат — «прочитано до сих пор»: новичок не получает 30 дней непрочитанного
    con.executemany("INSERT OR IGNORE INTO group_reads (user_id, chat_id, read_at) VALUES (?,?,?)",
                    [(me, c, now) for c in open_])
    read_at = {r[0]: r[1] for r in con.execute("SELECT chat_id, read_at FROM group_reads WHERE user_id = ?", (me,))}
    # по запросу на чат (их два), отметка — константой: идёт индекс (chat_id, sent_at)
    unread = {c: con.execute("SELECT COUNT(*) FROM group_messages WHERE chat_id = ? AND sent_at > ? AND from_id != ?"
                             " AND deleted = 0" + _NOT_BLOCKED, (c, read_at.get(c, 0), me, me)).fetchone()[0] for c in open_}
    lasts = []
    for c in open_:
        row = con.execute("SELECT * FROM group_messages WHERE chat_id = ?" + _NOT_BLOCKED
                          + " ORDER BY sent_at DESC, id DESC LIMIT 1", (c, me)).fetchone()
        lasts.append(row)
    rendered = iter(render_rows(con, [r for r in lasts if r]))
    return [{"id": c, "title": CHATS[c], "last": next(rendered) if lasts[i] else None, "unread": unread.get(c, 0),
             "my_read_at": read_at.get(c, 0), "can_write": True} for i, c in enumerate(open_)]


def muted_until(con: sqlite3.Connection, user_id: str, now: int | None = None) -> tuple[bool, int | None]:
    """→ (в муте, до когда); `until = NULL` — навсегда. Истёкший мут стирается."""
    now = now or now_ms()
    r = con.execute("SELECT until FROM group_mutes WHERE user_id = ?", (user_id,)).fetchone()
    if r is None:
        return False, None
    if r["until"] is not None and r["until"] <= now:
        con.execute("DELETE FROM group_mutes WHERE user_id = ?", (user_id,))
        return False, None
    return True, r["until"]


def _need_not_muted(con, me, now) -> None:
    on, until = muted_until(con, me, now)
    if on:
        r = con.execute("SELECT reason FROM group_mutes WHERE user_id = ?", (me,)).fetchone()
        raise GroupError(403, "muted", "Тебе запрещено писать в чатах", {"until": until, "reason": r["reason"]})


def _rate(me: str) -> None:
    """1 сообщение в `MIN_GAP_S`, не больше `PER_MINUTE` в минуту; превышение → 429 с `retry_after` (секунды)."""
    t = _clock()
    q = _hits[me]
    while q and t - q[0] > 60:
        q.popleft()
    wait = 0.0
    if q and t - q[-1] < MIN_GAP_S:
        wait = MIN_GAP_S - (t - q[-1])
    if len(q) >= PER_MINUTE:
        wait = max(wait, 60 - (t - q[0]))
    if wait > 0:
        n = max(1, int(wait + 0.999))
        raise GroupError(429, "too_fast", "Слишком часто — подожди немного", {"retry_after": n})
    q.append(t)
    if len(_hits) > 5000:
        for k in [k for k, v in _hits.items() if not v or t - v[-1] > 60]:
            del _hits[k]


def send(con: sqlite3.Connection, me: str, chat: str, body: dict, owner_tg_id: int | None,
         now: int | None = None) -> tuple[dict, bool]:
    """→ (сообщение, новое ли). Повтор с тем же `id` — то же сообщение, `False`."""
    import json
    # Одновременные повторы должны видеть уже записанный ID до расхода лимита.
    with tx(con):
        now = now or now_ms()
        _need_read(con, me, chat, owner_tg_id, now)
        mid = body.get("id")
        if isinstance(mid, str) and _ID.fullmatch(mid):
            old = con.execute("SELECT chat_id, from_id FROM group_messages WHERE id = ?", (mid,)).fetchone()
            if old is not None:
                if old["chat_id"] != chat or old["from_id"] != me:
                    raise GroupError(409, "id_taken", "Такой id уже занят")
                return get_message(con, mid), False
        else:
            mid = "m_" + secrets.token_urlsafe(12)
        _need_not_muted(con, me, now)
        text = _clean_text(body.get("text"))
        atts = clean_attachments(body.get("attachments"))
        if not text and not atts:
            raise GroupError(400, "empty", "Пустое сообщение")
        check_links(text)
        reply = body.get("reply_to") if isinstance(body.get("reply_to"), str) else None
        if reply and con.execute("SELECT 1 FROM group_messages WHERE id = ? AND chat_id = ?", (reply, chat)).fetchone() is None:
            reply = None
        _rate(me)
        con.execute("INSERT INTO group_messages (id, chat_id, from_id, text, reply_to, attachments, sent_at, edited_at, deleted)"
                    " VALUES (?,?,?,?,?,?,?,NULL,0)",
                    (mid, chat, me, text, reply, json.dumps(atts, ensure_ascii=False), now))
        con.execute("INSERT INTO group_reads (user_id, chat_id, read_at) VALUES (?,?,?)"
                    " ON CONFLICT(user_id, chat_id) DO UPDATE SET read_at = MAX(read_at, excluded.read_at)", (me, chat, now))
    maybe_prune(con)
    return get_message(con, mid), True


def _row(con: sqlite3.Connection, mid: str) -> sqlite3.Row:
    r = con.execute("SELECT * FROM group_messages WHERE id = ?", (mid,)).fetchone()
    if r is None:
        raise GroupError(404, "not_found", "Такого сообщения нет")
    return r


def edit(con: sqlite3.Connection, me: str, chat: str, mid: str, text, owner_tg_id: int | None,
         now: int | None = None) -> dict:
    now = now or now_ms()
    r = _row(con, mid)
    if r["chat_id"] != chat or r["from_id"] != me:
        raise GroupError(404, "not_found", "Такого сообщения нет")
    _need_read(con, me, chat, owner_tg_id, now)
    _need_not_muted(con, me, now)
    if r["deleted"]:
        raise GroupError(409, "deleted", "Сообщение удалено")
    if now - r["sent_at"] > EDIT_MS:
        raise GroupError(409, "too_old", "Править можно только 48 часов")
    t = _clean_text(text)
    has_atts = bool(r["attachments"]) and r["attachments"] != "[]"
    if not t and not has_atts:
        raise GroupError(400, "empty", "Пустое сообщение")
    check_links(t)
    _rate(me)     # правки считаются в том же лимите, что и сообщения
    con.execute("UPDATE group_messages SET text = ?, edited_at = ? WHERE id = ?", (t, now, mid))
    return get_message(con, mid)


def delete(con: sqlite3.Connection, me: str, chat: str, mid: str, owner_tg_id: int | None) -> dict:
    """Своё — в любое время; чужое — модератор. Место в ленте остаётся (`deleted`)."""
    r = _row(con, mid)
    if r["chat_id"] != chat:
        raise GroupError(404, "not_found", "Такого сообщения нет")
    _need_read(con, me, chat, owner_tg_id)
    if r["from_id"] != me and not is_moderator(con, me, owner_tg_id):
        raise GroupError(403, "not_allowed", "Чужие сообщения удаляют только модераторы")
    con.execute("UPDATE group_messages SET deleted = 1, text = '', attachments = '[]' WHERE id = ?", (mid,))
    if r["from_id"] != me:
        audit(con, _who(con, me), "group_delete", r["from_id"], chat=chat, message=mid)
    return get_message(con, mid)


def read(con: sqlite3.Connection, me: str, chat: str, at, owner_tg_id: int | None) -> int:
    _need_read(con, me, chat, owner_tg_id)
    at = at if isinstance(at, int) and not isinstance(at, bool) else now_ms()
    at = min(at, now_ms())
    con.execute("INSERT INTO group_reads (user_id, chat_id, read_at) VALUES (?,?,?)"
                " ON CONFLICT(user_id, chat_id) DO UPDATE SET read_at = MAX(read_at, excluded.read_at)", (me, chat, at))
    return con.execute("SELECT read_at FROM group_reads WHERE user_id = ? AND chat_id = ?", (me, chat)).fetchone()[0]


# ---- мут ----

def _who(con: sqlite3.Connection, user_id: str) -> str:
    """Подпись в журнале админки (`admin_audit.admin`): ник модератора."""
    u = F.user_row(con, user_id)
    return f"@{u['username']}" if u else user_id


def mute(con: sqlite3.Connection, by: str, owner_tg_id: int | None, username, minutes, reason, now: int | None = None) -> dict:
    if not is_moderator(con, by, owner_tg_id):
        raise GroupError(403, "not_allowed", "Только для модераторов")
    if not isinstance(username, str) or not username.strip():
        raise GroupError(400, "bad_request", "Нужен username")
    if not isinstance(minutes, int) or isinstance(minutes, bool) or not 1 <= minutes <= MUTE_MAX_MIN:
        raise GroupError(400, "bad_request", "minutes — от 1 до 527040")
    try:
        target = F.user_by_name(con, username)
    except F.FriendError:
        raise GroupError(404, "not_found", "Такого пользователя нет") from None
    if target["id"] == by or is_moderator(con, target["id"], owner_tg_id):
        raise GroupError(400, "bad_target", "Этого человека замутить нельзя")
    now = now or now_ms()
    until = now + minutes * 60_000
    why = reason.strip()[:REASON_MAX] if isinstance(reason, str) and reason.strip() else None
    con.execute("INSERT INTO group_mutes (user_id, until, reason, by, created_at) VALUES (?,?,?,?,?)"
                " ON CONFLICT(user_id) DO UPDATE SET until = excluded.until, reason = excluded.reason,"
                " by = excluded.by, created_at = excluded.created_at", (target["id"], until, why, by, now))
    audit(con, _who(con, by), "group_mute", target["id"], minutes=minutes, reason=why)
    return {"username": target["username"], "until": until, "reason": why}


def unmute(con: sqlite3.Connection, by: str, owner_tg_id: int | None, username: str) -> None:
    if not is_moderator(con, by, owner_tg_id):
        raise GroupError(403, "not_allowed", "Только для модераторов")
    try:
        target = F.user_by_name(con, username, with_banned=True)
    except F.FriendError:
        raise GroupError(404, "not_found", "Такого пользователя нет") from None
    if not con.execute("DELETE FROM group_mutes WHERE user_id = ?", (target["id"],)).rowcount:
        raise GroupError(404, "not_found", "Он не в муте")
    audit(con, _who(con, by), "group_unmute", target["id"])


# ---- доставка ----

def live_targets(con: sqlite3.Connection, chat: str, author_id: str, online, owner_tg_id: int | None) -> list[str]:
    """Кому из подключённых слать событие: у кого есть доступ к чату и кто не заблокировал автора."""
    ids = set(online)
    if not ids:
        return []
    ok = readers(con, chat, ids, owner_tg_id)
    blockers = {r[0] for r in con.execute("SELECT user_id FROM user_blocks WHERE blocked_id = ?", (author_id,))}
    if ok:
        q = ",".join("?" * len(ok))
        blockers |= {r[0] for r in con.execute(f"SELECT id FROM users WHERE banned = 1 AND id IN ({q})", tuple(ok))}
    return sorted(ok - blockers)


def mentioned(con: sqlite3.Connection, text: str) -> list[sqlite3.Row]:
    names = []
    for m in _MENTION.finditer(text or ""):
        n = m.group(1).lower()
        if n not in names:
            names.append(n)
        if len(names) >= MENTIONS_MAX:
            break
    if not names:
        return []
    q = ",".join("?" * len(names))
    return con.execute(f"SELECT id, username, display_name, tg_id FROM users WHERE username IN ({q}) AND banned = 0", names).fetchall()


def push_targets(con: sqlite3.Connection, chat: str, msg_text: str, author_id: str, online, owner_tg_id: int | None) -> list[tuple[sqlite3.Row, bool]]:
    """Кому уйдёт пуш ботом → [(получатель, это упоминание)]. Упомянутому — если у него включён `notify.messages`;
    остальным — только с `notify.group_chats = true`. Онлайн, заблокировавшим автора и без доступа — нет."""
    online = set(online)
    out: dict[str, tuple[sqlite3.Row, bool]] = {}
    for u in mentioned(con, msg_text):
        if F.setting(con, u["id"], "notify.messages", True) is not False:
            out[u["id"]] = (u, True)
    for u in con.execute("SELECT u.id, u.username, u.display_name, u.tg_id FROM sync_rows s JOIN users u ON u.id = s.user_id"
                         " WHERE s.type = 'setting' AND s.key = 'notify.group_chats' AND s.value_json = 'true' AND u.banned = 0"):
        out.setdefault(u["id"], (u, False))
    if not out:
        return []
    ok = readers(con, chat, out.keys(), owner_tg_id)
    blockers = {r[0] for r in con.execute("SELECT user_id FROM user_blocks WHERE blocked_id = ?", (author_id,))}
    return [(u, m) for uid, (u, m) in out.items()
            if uid != author_id and uid in ok and uid not in blockers and uid not in online and u["tg_id"]]


def notice_message(con: sqlite3.Connection, chat: str, mid: str, author_id: str, uid: str,
                   tg_id: int, mention: bool, owner_tg_id: int | None) -> dict | None:
    """Перед отправкой проверяем одного адресата и актуальное содержимое сообщения."""
    with tx(con, immediate=False):
        now = now_ms()
        row = con.execute(
            "SELECT m.* FROM group_messages m"
            " JOIN users a ON a.id=m.from_id AND a.banned=0"
            " JOIN users u ON u.id=? AND u.tg_id=? AND u.banned=0"
            " LEFT JOIN group_reads r ON r.user_id=u.id AND r.chat_id=m.chat_id"
            " WHERE m.id=? AND m.chat_id=? AND m.from_id=? AND m.deleted=0"
            " AND (r.read_at IS NULL OR r.read_at<m.sent_at)"
            " AND NOT EXISTS (SELECT 1 FROM user_blocks WHERE user_id=u.id AND blocked_id=a.id)"
            " AND NOT EXISTS (SELECT 1 FROM group_mutes WHERE user_id=a.id AND (until IS NULL OR until>?))",
            (uid, tg_id, mid, chat, author_id, now),
        ).fetchone()
        if row is None or not can_read(con, uid, chat, owner_tg_id, now):
            return None
        if mention:
            if F.setting(con, uid, "notify.messages", True) is False:
                return None
            if not any(u["id"] == uid for u in mentioned(con, row["text"])):
                return None
        elif F.setting(con, uid, "notify.group_chats", False) is not True:
            return None
        return render_rows(con, [row])[0]


# ---- чистка ----

def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    """Стереть сообщения старше 30 дней и истёкшие муты."""
    now = now or now_ms()
    with tx(con):
        n = con.execute("DELETE FROM group_messages WHERE sent_at < ?", (now - RETENTION_MS,)).rowcount
        con.execute("DELETE FROM group_mutes WHERE until IS NOT NULL AND until <= ?", (now,))
    return n


def maybe_prune(con: sqlite3.Connection) -> None:
    global _last_prune
    if time.monotonic() - _last_prune >= PRUNE_EVERY_S:
        _last_prune = time.monotonic()
        prune(con)
