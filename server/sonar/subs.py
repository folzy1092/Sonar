"""Подписка Sonar Deep на сервере: периоды, выдача и продление (вручную из админки, потом — платёжкой).

Тарифы и цены — зеркало `windows/src/lib/subscription.ts` (помесячно, ₽). Один период — одна строка
`subscriptions`; продление начинается с конца текущего периода, тариф с бо́льшим числом мест — сразу, а остаток
текущего переезжает за него (`_make_room`): дни не теряются.
"""
from __future__ import annotations

import sqlite3
from dataclasses import dataclass

from . import friends
from .db import now_ms, tx

DAY_MS = 86400_000
MONTH_DAYS = 30
PLANS = {"ping": ("Ping", 1, 150), "echo": ("Echo", 2, 285), "pod": ("Pod", 3, 425), "fleet": ("Fleet", 4, 570)}
PLAN_ORDER = list(PLANS)


class SubError(Exception):
    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


@dataclass
class Active:
    plan: str
    ends_at: int


def active(con: sqlite3.Connection, user_id: str, now: int | None = None) -> Active | None:
    """Действующая подписка: тариф — у периода, что идёт сейчас, конец — у последнего подряд идущего."""
    now = now or now_ms()
    cur = con.execute("SELECT plan, ends_at FROM subscriptions WHERE user_id = ? AND started_at <= ? AND ends_at > ?"
                      " ORDER BY started_at DESC LIMIT 1", (user_id, now, now)).fetchone()
    if cur is None:
        return None
    end = con.execute("SELECT MAX(ends_at) AS e FROM subscriptions WHERE user_id = ? AND ends_at > ?",
                      (user_id, now)).fetchone()["e"]
    return Active(cur["plan"], end)


def grant(con: sqlite3.Connection, user_id: str, plan: str, days: int, amount: int = 0, source: str = "manual",
          note: str | None = None, now: int | None = None) -> int:
    """Выдать или продлить. kind: new — первая подписка у человека, renew — была раньше. Вернёт id строки."""
    if plan not in PLANS:
        raise SubError("bad_plan")
    if not 1 <= days <= 3660:
        raise SubError("bad_days")
    if amount < 0:
        raise SubError("bad_amount")
    now = now or now_ms()
    last = con.execute("SELECT MAX(ends_at) AS e, COUNT(*) AS n FROM subscriptions WHERE user_id = ?", (user_id,)).fetchone()
    start = max(now, last["e"] or 0)
    cur = active(con, user_id, now)
    if cur is not None and PLANS[plan][1] > PLANS[cur.plan][1]:
        _make_room(con, user_id, days * DAY_MS, now)
        start = now
    kind = "renew" if last["n"] else "new"
    cur = con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, amount, note, created_at)"
                      " VALUES (?,?,?,?,?,?,?,?,?)",
                      (user_id, plan, kind, source, start, start + days * DAY_MS, amount, note, now))
    return cur.lastrowid


def silence_ended(con: sqlite3.Connection, user_id: str, now: int) -> None:
    """Подписку оборвали намеренно (возврат денег, снятие из админки) — бот не пишет «Sonar Deep закончилась».
    Напоминание ключуется по (человек, конец, вид): помечаем «закончилась» для нынешнего конца как уже отправленное.
    Если после обрыва у человека ещё что-то идёт или стоит в очереди, конец другой и напомним о нём как обычно."""
    end = con.execute("SELECT MAX(ends_at) AS e FROM subscriptions WHERE user_id = ?", (user_id,)).fetchone()["e"]
    if end is not None and end <= now:
        con.execute("INSERT OR IGNORE INTO deep_reminders (user_id, ends_at, kind, sent_at) VALUES (?,?,'ended',?)",
                    (user_id, end, now))


def revoke(con: sqlite3.Connection, user_id: str, now: int | None = None) -> int:
    """Снять подписку сейчас (админка): идущий период кончается сию минуту, ещё не начавшиеся — отменяются
    (схлопываются в ноль на «сейчас», строки остаются в истории и за заказами). Места друзей отдельно не трогаем:
    они действуют, только пока идёт подписка владельца (`valid_seats`), — как и при обычном окончании.
    Вернёт, сколько периодов тронуто. Ошибка: no_subscription — снимать нечего."""
    now = now or now_ms()
    n = con.execute("UPDATE subscriptions SET started_at = MIN(started_at, ?), ends_at = ? WHERE user_id = ? AND ends_at > ?",
                    (now, now, user_id, now)).rowcount
    if not n:
        raise SubError("no_subscription")
    silence_ended(con, user_id, now)
    return n


def _make_room(con: sqlite3.Connection, user_id: str, shift: int, now: int) -> None:
    """Тариф с бо́льшим числом мест начинается сразу: остаток текущего периода и всё, что в очереди, переезжает
    за новый срок — оплаченные дни не теряются. Строка периода остаётся той же (к ней привязан заказ — возврат
    по-прежнему её обрывает), а прожитая часть ложится в историю отдельной строкой."""
    rows = con.execute("SELECT * FROM subscriptions WHERE user_id = ? AND ends_at > ?", (user_id, now)).fetchall()
    for r in rows:
        if r["started_at"] < now:
            con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, amount, note,"
                        " created_at) VALUES (?,?,?,?,?,?,0,?,?)",
                        (user_id, r["plan"], r["kind"], "upgrade", r["started_at"], now, "до перехода на тариф больше", now))
            con.execute("UPDATE subscriptions SET started_at = ?, ends_at = ? WHERE id = ?",
                        (now + shift, r["ends_at"] + shift, r["id"]))
        else:
            con.execute("UPDATE subscriptions SET started_at = started_at + ?, ends_at = ends_at + ? WHERE id = ?",
                        (shift, shift, r["id"]))


def history(con: sqlite3.Connection, user_id: str) -> list[sqlite3.Row]:
    return con.execute("SELECT * FROM subscriptions WHERE user_id = ? ORDER BY started_at DESC", (user_id,)).fetchall()


# ---- места в подписке (юр-текст «Тарифы и места»: Ping — только ты, Echo — ты и ещё 1, …) ----

@dataclass(frozen=True)
class Deep:
    """Действующий Sonar Deep: своя подписка (`via = own`) или место в чужой (`via = seat`, `owner_id` — чья)."""
    plan: str
    ends_at: int
    via: str
    owner_id: str | None = None


def seats_of(plan: str) -> int:
    """Сколько мест раздаёт владелец, кроме себя."""
    return PLANS[plan][1] - 1


def seat_members(con: sqlite3.Connection, owner_id: str) -> list[str]:
    """Все, кому владелец отдал место, по порядку выдачи (лишние после понижения тарифа — в конце и не действуют)."""
    return [r[0] for r in con.execute("SELECT member_id FROM sub_seats WHERE owner_id = ? ORDER BY added_at, member_id",
                                      (owner_id,))]


def valid_seats(con: sqlite3.Connection, owner_id: str, now: int | None = None) -> set[str]:
    """Чьи места сейчас действуют: подписка владельца идёт, и место — в пределах его тарифа."""
    act = active(con, owner_id, now)
    if act is None:
        return set()
    return set(seat_members(con, owner_id)[:seats_of(act.plan)])


def effective(con: sqlite3.Connection, user_id: str, now: int | None = None) -> Deep | None:
    now = now or now_ms()
    own = active(con, user_id, now)
    if own is not None:
        return Deep(own.plan, own.ends_at, "own")
    return effective_seat(con, user_id, now)


def effective_seat(con: sqlite3.Connection, user_id: str, now: int | None = None) -> Deep | None:
    """Место друга независимо от того, есть ли у получателя ещё и свой тариф."""
    now = now or now_ms()
    row = con.execute("SELECT owner_id FROM sub_seats WHERE member_id = ?", (user_id,)).fetchone()
    if row is None:
        return None
    owner_id = row[0]
    owner = active(con, owner_id, now)
    if owner is None:
        return None
    members = seat_members(con, owner_id)[:seats_of(owner.plan)]
    if user_id not in members:
        return None
    # После временного повышения тарифа остаток прежнего может не покрывать это место.
    # Срок владельца и места с меньшим номером при этом не меняются.
    rank = members.index(user_id) + 1
    end = owner.ends_at
    for plan, start in con.execute("SELECT plan, started_at FROM subscriptions WHERE user_id = ?"
                                   " AND started_at > ? AND started_at < ends_at ORDER BY started_at", (owner_id, now)):
        if seats_of(plan) < rank:
            end = start
            break
    return Deep(owner.plan, end, "seat", owner_id)


def schedule_json(con: sqlite3.Connection, user_id: str, now: int, deep: Deep | None) -> dict:
    """Display dates only: keep legacy effective()/active() and signed entitlement unchanged.

    Follow the existing current row and contiguous non-overlapping periods. Coalesce
    adjacent identical plans; a gap, overlap, or lost seat is not a promised renewal.
    """
    result = {"plan_ends_at": None, "subscription_ends_at": None,
              "next_plan": None, "next_plan_starts_at": None}
    if deep is None:
        return result
    owner = user_id if deep.via == "own" else deep.owner_id
    if owner is None:
        return result
    rank = 0
    if deep.via == "seat":
        members = seat_members(con, owner)
        if user_id not in members:
            return result
        rank = members.index(user_id) + 1
    rows = con.execute("SELECT plan, started_at, ends_at FROM subscriptions WHERE user_id = ?"
                       " AND ends_at > ? AND started_at < ends_at ORDER BY started_at, id",
                       (owner, now)).fetchall()
    current = [r for r in rows if r["started_at"] <= now]
    if len(current) != 1 or current[0]["plan"] != deep.plan:
        return result
    end = plan_end = min(current[0]["ends_at"], deep.ends_at)
    if deep.via == "seat":
        # A seat is revocable. Do not expose the owner's later paid periods or
        # promise membership in a future tariff, even if its rank would fit.
        for row in rows:
            if now < row["started_at"] < end:
                end = row["started_at"]
                break
        return {"plan_ends_at": end, "subscription_ends_at": end,
                "next_plan": None, "next_plan_starts_at": None}
    next_plan = next_start = None
    for row in rows:
        start, stop, plan = row["started_at"], row["ends_at"], row["plan"]
        if start <= now:
            continue
        if start < end:
            # Data overlapping this promised interval is ambiguous; never advertise it.
            end = start
            plan_end = min(plan_end, end)
            if next_start is not None and next_start >= end:
                next_plan = next_start = None
            break
        if start != end or start >= deep.ends_at or plan not in PLANS or seats_of(plan) < rank:
            break
        if next_plan is None:
            if plan == deep.plan:
                plan_end = min(stop, deep.ends_at)
            else:
                next_plan, next_start = plan, start
        end = min(stop, deep.ends_at)
    return {"plan_ends_at": plan_end, "subscription_ends_at": end,
            "next_plan": next_plan, "next_plan_starts_at": next_start}


def deep_ids(con: sqlite3.Connection, user_ids, now: int | None = None) -> set[str]:
    """У кого из этих людей сейчас Sonar Deep (своя подписка или место) — одним проходом для списков."""
    ids = sorted(set(user_ids))
    if not ids:
        return set()
    now = now or now_ms()
    q = ",".join("?" * len(ids))
    with tx(con, immediate=False):
        out = {r[0] for r in con.execute(f"SELECT DISTINCT user_id FROM subscriptions WHERE user_id IN ({q})"
                                         " AND started_at <= ? AND ends_at > ?", (*ids, now, now))}
        rest = [i for i in ids if i not in out]
        if not rest:
            return out
        q = ",".join("?" * len(rest))
        # Действующий тариф каждого владельца выбираем в том же порядке, что active().
        seats = {owner: seats_of(plan) for owner, plan in con.execute(
            "SELECT u.id, (SELECT plan FROM subscriptions WHERE user_id = u.id AND started_at <= ? AND ends_at > ?"
            " ORDER BY started_at DESC LIMIT 1) FROM users u"
            f" WHERE u.id IN (SELECT owner_id FROM sub_seats WHERE member_id IN ({q}))",
            (now, now, *rest),
        ) if plan is not None}
        if not seats:
            return out
        q = ",".join("?" * len(seats))
        wanted = set(rest)
        # Считаем места по всем участникам владельца до фильтра страницы, включая участников с личной подпиской.
        for owner, member in con.execute(
            f"SELECT owner_id, member_id FROM sub_seats WHERE owner_id IN ({q}) ORDER BY owner_id, added_at, member_id",
            tuple(seats),
        ):
            if seats[owner] > 0:
                seats[owner] -= 1
                if member in wanted:
                    out.add(member)
        return out


def all_deep_ids(con: sqlite3.Connection, now: int | None = None) -> set[str]:
    """Все, у кого Sonar Deep действует сейчас: свои подписки и места в действующих чужих — без перебора всех людей."""
    now = now or now_ms()
    out = {r[0] for r in con.execute("SELECT DISTINCT user_id FROM subscriptions WHERE started_at <= ? AND ends_at > ?",
                                     (now, now))}
    for (owner,) in con.execute("SELECT DISTINCT owner_id FROM sub_seats").fetchall():
        out |= valid_seats(con, owner, now)
    return out


def add_seat(con: sqlite3.Connection, owner_id: str, member_id: str, now: int | None = None) -> None:
    """Отдать место — только взаимному другу (решение владельца 2026-12-06).
    Место у другого владельца мешает, только пока оно действует: недействующее переходит к новому.
    Ошибки: no_subscription · self · not_friends · already · seat_taken · no_free_seats."""
    now = now or now_ms()
    act = active(con, owner_id, now)
    if act is None:
        raise SubError("no_subscription")
    if member_id == owner_id:
        raise SubError("self")
    if not friends.are_friends(con, owner_id, member_id):
        raise SubError("not_friends")
    row = con.execute("SELECT owner_id FROM sub_seats WHERE member_id = ?", (member_id,)).fetchone()
    if row is not None and row[0] == owner_id:
        raise SubError("already")
    if effective_seat(con, member_id, now) is not None:
        raise SubError("seat_taken")
    if len(seat_members(con, owner_id)) >= seats_of(act.plan):
        raise SubError("no_free_seats")
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)"
                " ON CONFLICT(member_id) DO UPDATE SET owner_id = excluded.owner_id, added_at = excluded.added_at",
                (member_id, owner_id, now))


def remove_seat(con: sqlite3.Connection, owner_id: str, member_id: str) -> bool:
    """Забрать место (владелец) или уйти самому (owner_id — тот, чьё место). Вернёт, было ли что убирать."""
    return con.execute("DELETE FROM sub_seats WHERE owner_id = ? AND member_id = ?", (owner_id, member_id)).rowcount > 0
