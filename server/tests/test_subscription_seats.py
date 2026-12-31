"""Срок действия места при временном переходе на тариф с большей вместимостью."""

from sonar import subs


def test_extra_seat_expires_at_end_of_upgrade_not_end_of_owners_subscription(con):
    owner, first, second = "owner", "first", "second"
    for number, uid in enumerate((owner, first, second), 1):
        con.execute("INSERT INTO users (id, number, login, username, display_name, created_at)"
                    " VALUES (?,?,?,?,?,1)", (uid, number, uid, uid, uid))
    for member in (first, second):
        a, b = sorted((owner, member))
        con.execute("INSERT INTO friends (a, b, since) VALUES (?,?,1)", (a, b))

    start = 1_800_000_000_000
    upgrade = start + subs.DAY_MS
    back_to_echo = upgrade + 5 * subs.DAY_MS
    end = start + 35 * subs.DAY_MS
    subs.grant(con, owner, "echo", 30, now=start)
    subs.add_seat(con, owner, first, now=start)
    subs.grant(con, owner, "pod", 5, now=upgrade)
    subs.add_seat(con, owner, second, now=upgrade)

    # Остаток Echo после Pod сохраняет первое место, но не второе.
    before = back_to_echo - 1
    assert subs.effective(con, owner, before) == subs.Deep("pod", end, "own")
    assert subs.effective(con, first, before) == subs.Deep("pod", end, "seat", owner)
    assert subs.effective(con, second, before) == subs.Deep("pod", back_to_echo, "seat", owner)
    for uid in (owner, first):
        assert subs.schedule_json(con, uid, before, subs.effective(con, uid, before)) == {
            "plan_ends_at": back_to_echo, "subscription_ends_at": end,
            "next_plan": "echo", "next_plan_starts_at": back_to_echo}
    assert subs.schedule_json(con, second, before, subs.effective(con, second, before)) == {
        "plan_ends_at": back_to_echo, "subscription_ends_at": back_to_echo,
        "next_plan": None, "next_plan_starts_at": None}
    assert subs.effective(con, second, back_to_echo) is None
    assert subs.deep_ids(con, [owner, first, second], back_to_echo) == {owner, first}
    assert subs.all_deep_ids(con, back_to_echo) == {owner, first}

    # Место не удалено. Освобождение первого сразу возвращает другу доступ до конца Echo.
    assert subs.seat_members(con, owner) == [first, second]
    assert subs.remove_seat(con, owner, first)
    assert subs.effective(con, first, back_to_echo) is None
    assert subs.effective(con, second, back_to_echo) == subs.Deep("echo", end, "seat", owner)
    assert subs.all_deep_ids(con, end) == set()
