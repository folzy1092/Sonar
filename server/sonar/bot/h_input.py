"""Шаги ввода в личке: вход и регистрация (логин, пароль, повтор)."""
from __future__ import annotations

import asyncio

from aiogram import F
from aiogram.fsm.context import FSMContext
from aiogram.types import Message

from ..accounts import AccountError
from . import screens as S
from .h_base import Ctx, Login, Reg, delete_quietly, router, say

@router.message(Login.login, F.text)
async def login_name(msg: Message, state: FSMContext, ctx: Ctx):
    login = msg.text.strip().lstrip("@")
    if not ctx.accounts.by_login(login):
        await state.clear()
        return await ctx.shower.send(msg.chat.id, S.no_user())
    await state.update_data(login=login)
    await state.set_state(Login.password)
    await ctx.shower.send(msg.chat.id, S.password_ask())


@router.message(Login.password, F.text)
async def login_password(msg: Message, state: FSMContext, ctx: Ctx):
    await delete_quietly(msg)  # пароль не остаётся в чате
    data = await state.get_data()
    try:
        user = await ctx.accounts.verify(data.get("login", ""), msg.text, tg_id=msg.from_user.id)
    except AccountError as err:
        if err.code in ("too_many", "no_user"):
            await state.clear()
        return await say(ctx, msg.chat.id, S.ERRORS.get(err.code, S.ERRORS["bad_password"]))
    await state.clear()
    user = ctx.accounts.link_tg(user, msg.from_user.id, msg.from_user.username)
    await ctx.logs.event("🔑", "Вход в боте", msg.from_user, [f"Аккаунт: <code>@{user.username}</code> · #{user.number}"])
    await ctx.shower.send(msg.chat.id, S.success_linked(user.login))
    await asyncio.sleep(1.5)
    await ctx.shower.send(msg.chat.id, S.main(user, ctx.settings))


@router.message(Reg.login, F.text)
async def reg_login(msg: Message, state: FSMContext, ctx: Ctx):
    try:
        login = ctx.accounts.check_login(msg.text)
    except AccountError as err:
        return await say(ctx, msg.chat.id, S.ERRORS[err.code])
    await state.update_data(login=login)
    await state.set_state(Reg.password)
    await ctx.shower.send(msg.chat.id, S.register_password(login))


@router.message(Reg.password, F.text)
async def reg_password(msg: Message, state: FSMContext, ctx: Ctx):
    await delete_quietly(msg)
    if len(msg.text) < 8:
        return await say(ctx, msg.chat.id, S.ERRORS["password_short"])
    await state.update_data(password=msg.text)
    await state.set_state(Reg.again)
    await ctx.shower.send(msg.chat.id, S.register_again())


@router.message(Reg.again, F.text)
async def reg_again(msg: Message, state: FSMContext, ctx: Ctx):
    await delete_quietly(msg)
    data = await state.get_data()
    if msg.text != data.get("password"):
        await state.set_state(Reg.password)
        return await say(ctx, msg.chat.id, S.ERRORS["password_mismatch"])
    if not ctx.settings.registration_open:
        await state.clear()
        return await say(ctx, msg.chat.id, S.ERRORS["registration_closed"])
    try:
        user = await ctx.accounts.register(data["login"], msg.text, referred_code=data.get("ref"))
    except AccountError as err:
        await state.set_state(Reg.login)
        return await say(ctx, msg.chat.id, S.ERRORS[err.code])
    await state.clear()
    user = ctx.accounts.link_tg(user, msg.from_user.id, msg.from_user.username)
    await ctx.logs.event("👋", "Регистрация", msg.from_user, [f"Аккаунт: <code>@{user.username}</code> · #{user.number}",
                                                            "По приглашению" if data.get("ref") else None])
    await ctx.shower.send(msg.chat.id, S.registered(user.login, ctx.settings))
    await asyncio.sleep(1.5)
    await ctx.shower.send(msg.chat.id, S.main(user, ctx.settings))
