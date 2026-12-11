"""Сайт: вкладка «Безопасность» кабинета (WEB_ACCOUNT Э4, API.md «Сайт: веб-сессии»).

Пароль, привязка Telegram, приватность, устройства и удаление аккаунта — по cookie `sonar_web`. Логика та же, что у
приложений (`api/me.py`, `api/auth.py`), только сессия — веб; CSRF по Origin — на весь роутер.
"""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response

from .. import friends, rooms, sessions, sync, web_sessions
from ..accounts import AccountError, User
from ..db import now_ms, tx
from ..sessions import REVOKE_DELAY_MS, Session
from .auth import account_error, body
from .errors import ApiError
from .web import same_origin, web_session

router = APIRouter(prefix="/web", dependencies=[Depends(same_origin)])

PASSWORD_MAX = 256
EVERYONE, FRIENDS, NOBODY, FOF = friends.EVERYONE, friends.FRIENDS, friends.NOBODY, friends.FOF

# Что можно ставить в `privacy.*`: ключ → (допустимые значения, умолчание). Правило живёт ещё в ПК и iPhone
# (`windows/src/lib/settings.svelte.ts`, docs/SETTINGS.md «Приватность»).
_AUDIENCE = (EVERYONE, FRIENDS, NOBODY)
PRIVACY: dict[str, tuple[tuple[str, ...], str]] = {
    "privacy.friend_requests": ((EVERYONE, FOF, NOBODY), EVERYONE),
    "privacy.playlists": (_AUDIENCE, EVERYONE),
    "privacy.likes": (_AUDIENCE, EVERYONE),
    "privacy.now_playing": (_AUDIENCE, EVERYONE),
    "privacy.stats": (_AUDIENCE, EVERYONE),
    "privacy.messages": ((FRIENDS, NOBODY), FRIENDS),
    "privacy.room_invites": (_AUDIENCE, FRIENDS),
    "privacy.room_visible": (_AUDIENCE, FRIENDS),
    "privacy.friends": (_AUDIENCE, EVERYONE),
    "privacy.online": (_AUDIENCE, FRIENDS),
    "privacy.device": (_AUDIENCE, FRIENDS),
    "privacy.queue_add": ((FRIENDS, NOBODY), FRIENDS),
}
_PREFIX = "privacy."


def _user(request: Request, s: Session) -> User:
    user = request.app.state.accounts.by_id(s.user_id)
    if user is None:
        raise ApiError(401, "unauthorized", "Нет или неверная сессия")
    return user


# ---- пароль ----

@router.put("/password", status_code=204)
async def put_password(request: Request, s: Session = Depends(web_session)):
    """Сменить или задать пароль. При смене остальные сессии (приложения и браузеры) закрываются, эта остаётся;
    первый пароль их не закрывает (иначе свежая сессия угонщика выкинула бы владельца)."""
    data = await body(request)
    new, old = data.get("new_password"), data.get("old_password")
    if not isinstance(new, str) or (old is not None and not isinstance(old, str)):
        raise ApiError(400, "bad_request", "new_password — строка")
    st = request.app.state
    user = _user(request, s)
    had_password = user.has_password       # до set_password: у User после него поле не обновится, но так нагляднее
    try:
        await st.accounts.set_password(user, new[:PASSWORD_MAX], old[:PASSWORD_MAX] if old else None)
    except AccountError as err:
        if err.code == "bad_password":
            raise ApiError(403, "bad_password", "Старый пароль не подходит") from None
        raise account_error(err) from None
    if had_password:       # смена (старый проверен) — остальные выходят; первый пароль чужих сессий не трогает
        sessions.drop_others(st.con, s)
    return Response(status_code=204)


# ---- Telegram ----

@router.post("/telegram/link/start")
async def telegram_link_start(request: Request, s: Session = Depends(web_session)):
    """Привязать Telegram к аккаунту: ссылка в бота (`?start=tg_<код>`), завершает бот."""
    st = request.app.state
    sessions.purge(st.con)
    code, link = sessions.new_link(st.con, "tg_link", {}, s.user_id)
    return {"request_id": code, "link": f"https://t.me/{st.bot_username}?start=tg_{code}", "expires_at": link.expires_at}


@router.get("/telegram/link/poll/{request_id}")
async def telegram_link_poll(request: Request, request_id: str, s: Session = Depends(web_session)):
    st = request.app.state
    link = sessions.get_link(st.con, request_id)
    if link is None or link.kind != "tg_link" or link.user_id != s.user_id:
        raise ApiError(404, "not_found", "Запрос не найден")
    if link.status != "approved":
        return {"status": link.status}
    return {"status": "approved", "user": sessions.user_json(st.con, _user(request, s))}


@router.delete("/telegram", status_code=204)
async def telegram_unlink(request: Request, s: Session = Depends(web_session)):
    _check_revoke_rule(s)   # свежая сессия (угон) Telegram не отвязывает — как чужие устройства
    st = request.app.state
    try:
        st.accounts.unlink_tg(_user(request, s))
    except AccountError as err:
        if err.code == "no_password":
            raise ApiError(403, "no_password", "Последний способ входа отвязать нельзя — сначала задай пароль") from None
        raise account_error(err) from None
    return Response(status_code=204)


# ---- приватность ----

def _normal(key: str, value) -> str:
    """Значение из синка → одно из допустимых; старые (bool, `visible`) и мусор — как читают сервер и клиенты."""
    allowed, default = PRIVACY[key]
    if value in allowed:
        return value
    if value is False and NOBODY in allowed:
        return NOBODY
    if (value is True or value == "visible") and EVERYONE in allowed:
        return EVERYONE
    return default


def _privacy(request: Request, user_id: str) -> dict[str, str]:
    con = request.app.state.con
    return {key: _normal(key, friends.setting(con, user_id, key, default)) for key, (_, default) in PRIVACY.items()}


def _checked(data: dict) -> dict[str, str]:
    """Тело PUT → проверенные значения; неизвестный ключ или значение — 400 до любой записи."""
    for key, value in data.items():
        allowed = PRIVACY.get(key)
        if allowed is None:
            raise ApiError(400, "bad_request", f"Неизвестная настройка: {str(key)[:64]}")
        if not isinstance(value, str) or value not in allowed[0]:
            raise ApiError(400, "bad_request", f"{key}: допустимо {' / '.join(allowed[0])}")
    return data


@router.get("/privacy")
async def get_privacy(request: Request, s: Session = Depends(web_session)):
    return _privacy(request, s.user_id)


@router.put("/privacy")
async def put_privacy(request: Request, s: Session = Depends(web_session)):
    """Записать в `sync_rows` (type `setting`): приложения увидят значения при следующем синке."""
    data = _checked(await body(request))
    con = request.app.state.con
    now = now_ms()
    with tx(con):
        for key, value in data.items():
            sync.put(con, s.user_id, "setting", key, value, now)
    return _privacy(request, s.user_id)


# ---- устройства ----

def _too_new(s: Session) -> bool:
    return now_ms() - s.created_at < REVOKE_DELAY_MS


def _check_revoke_rule(s: Session) -> None:
    """Правило 24 часов (как в `api/me.py`): только что вошедший чужие сессии не завершает."""
    if _too_new(s):
        raise ApiError(403, "session_too_new", "Вход был недавно — завершать другие сессии можно через 24 часа")


@router.get("/devices")
async def devices(request: Request, s: Session = Depends(web_session)):
    return sessions.devices(request.app.state.con, s)


@router.post("/devices/revoke-others", status_code=204)
async def revoke_others(request: Request, s: Session = Depends(web_session)):
    _check_revoke_rule(s)
    sessions.drop_others(request.app.state.con, s)
    return Response(status_code=204)


@router.delete("/devices/{device_id}", status_code=204)
async def revoke_device(request: Request, device_id: str, s: Session = Depends(web_session)):
    con = request.app.state.con
    row = sessions.device_row(con, s.user_id, device_id)
    if row is None:
        raise ApiError(404, "not_found", "Устройство не найдено")
    own = row["id"] == s.id
    if not own:
        _check_revoke_rule(s)
    sessions.drop(con, row["id"])
    response = Response(status_code=204)
    if own:
        web_sessions.clear_cookie(response)   # вышел из этой же вкладки — cookie больше не нужна
    return response


# ---- удаление аккаунта ----

def _same_nick(typed: str, user: User) -> bool:
    return typed.strip().lstrip("@").casefold() == user.username.casefold()


@router.delete("/account", status_code=204)
async def delete_account(request: Request, s: Session = Depends(web_session)):
    """Стереть аккаунт целиком. Подтверждение — ник (и пароль, если он есть). Cookie стирается."""
    data = await body(request)
    typed, password = data.get("username"), data.get("password")
    if not isinstance(typed, str) or (password is not None and not isinstance(password, str)):
        raise ApiError(400, "bad_request", "username — строка")
    st = request.app.state
    user = _user(request, s)
    if not _same_nick(typed, user):
        raise ApiError(400, "confirm_mismatch", "Ник не совпал — аккаунт не удалён")
    if not user.has_password:
        _check_revoke_rule(s)   # пароля нет — подтверждать нечем, значит, нужна не свежая сессия (как для чужих устройств)
    else:
        if not password:
            raise ApiError(400, "bad_request", "Нужен пароль")
        try:
            await st.accounts.confirm_password(user, password[:PASSWORD_MAX])
        except AccountError as err:
            if err.code == "bad_password":
                raise ApiError(403, "bad_password", "Пароль не подходит") from None
            raise account_error(err) from None
    await rooms.leave_all(st.con, st.hub, user.id)      # оставшимся в комнатах — `room.state` без него, пока он ещё есть в базе
    st.accounts.delete(user)
    response = Response(status_code=204)
    web_sessions.clear_cookie(response)
    return response
