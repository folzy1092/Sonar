"""X04. Считаем обращения к SQLite отдельно от времени загруженного хоста."""
import sqlite3

import pytest

from scripts.profile_reads import NOW, cold, populate, reads, trace_read
from sonar import collab, dm, friends, groups, profile_look, public_profile, rooms, subs, sync


@pytest.fixture
def library(con):
    cold()
    populate(con, 50)
    yield con
    cold()


@pytest.mark.parametrize(("case", "max_selects"), [
    ("snapshot", 2), ("likes", 2), ("collab", 5), ("room", 6), ("friends", 3),
    ("playing", 5), ("group", 7), ("dm", 5),
])
def test_read_page_budget(library, case, max_selects):
    read = reads(library)[case]
    first, cold_sql = trace_read(library, read)
    again, warm_sql = trace_read(library, read)
    assert first and again == first
    assert len(cold_sql) <= max_selects
    assert len(warm_sql) <= max_selects


def test_member_cards_keep_order_owner_and_invalidated_avatars(library):
    con = library
    con.execute("UPDATE users SET display_name='' WHERE id='u002'")
    sync.put(con, "u002", "setting", "profile.avatar", None, NOW)
    sync.put(con, "u003", "setting", "profile.avatar", "data:image/png;base64,AAAA", NOW)
    ids = collab.participants(con, "p")
    cold()
    actual = collab.playlist_json(con, "p", "u000")
    room = rooms.for_member(con, "r", "u000")
    expected = [friends.member(con, friends.user_row(con, uid)) for uid in ids]
    assert actual["owner"] == expected[0]
    assert actual["collaborators"] == expected[1:]
    assert room["members"] == [
        {**card, "queue_editor": False, "vote_entry": None, "next_ready": None} for card in expected[:8]
    ]
    assert expected[1]["avatar_url"] and expected[2]["avatar_url"] is expected[3]["avatar_url"] is None
    assert expected[2]["display_name"] == "u002"
    sync.put(con, "u001", "setting", "profile.avatar", None, NOW)
    assert rooms.for_member(con, "r", "u000")["members"][1]["avatar_url"] is None
    assert collab.decorate(con, "missing", {}) == {"owner": None, "collaborators": []}
    assert profile_look._cache_bytes <= profile_look.CACHE_BYTES


def test_same_page_gates_and_ranks(library):
    con = library
    con.execute("INSERT INTO user_blocks VALUES ('u000','u001',?)", (NOW,))
    con.execute("INSERT INTO user_blocks VALUES ('u002','u000',?)", (NOW,))
    con.execute("UPDATE users SET banned=1 WHERE id='u003'")
    # Место занятого раньше участника вне страницы тоже учитывается при понижении тарифа.
    con.execute("INSERT INTO sub_seats VALUES ('u001','u052',?) ON CONFLICT(member_id)"
                " DO UPDATE SET owner_id=excluded.owner_id, added_at=excluded.added_at", (NOW-1,))
    con.execute("UPDATE subscriptions SET ends_at=2 WHERE user_id='u054'")
    ids = [f"u{i:03}" for i in range(1, 51)]
    assert subs.deep_ids(con, ids, NOW) == {u for u in ids if subs.effective(con, u, NOW)}
    messages = groups.messages(con, "u000", "public", None)
    assert len(messages) == 49 and all(m["from"] != "u001" for m in messages)
    assert [m["from"] for m in messages] == list(reversed(ids[1:]))
    assert not messages[-1]["author"]["deep"]
    assert messages[-2]["author"]["deep"]
    assert not messages[-3]["author"]["deep"]
    assert [m["username"] for m in friends.listing(con, "u000", "u000")] == [ids[0], *ids[3:]]
    with pytest.raises(groups.GroupError):
        groups.messages(con, "u000", "deep", None)
    with pytest.raises(dm.DMError):
        dm.message_page(con, "u002", "d", None, 5, None)
    with pytest.raises(rooms.RoomError):
        rooms.for_member(con, "r", "u050")
    sync.put(con, "u000", "setting", "privacy.likes", "nobody", NOW)
    assert public_profile.likes_page(con, "u000", "u001", 0, 50) is None


def test_friend_feed_uses_independent_permissions_and_current_device(library):
    con = library
    con.execute("UPDATE player_state SET device_id='a' WHERE user_id IN ('u001','u002')")
    con.execute("INSERT INTO sessions (id,user_id,token_hash,device_id,device_name,platform,created_at,last_seen_at)"
                " VALUES ('a','u001','fixture1','a','a','android',1,1),('b','u001','fixture2','b','b','ios',2,2),"
                " ('c','u002','fixture3','a','a','ios',1,1)")
    sync.put(con, "u001", "setting", "privacy.now_playing", "nobody", NOW)
    sync.put(con, "u002", "setting", "privacy.online", False, NOW)
    sync.put(con, "u002", "setting", "privacy.device", "nobody", NOW)
    sync.put(con, "u002", "setting", "privacy.now_playing", "friends", NOW)
    con.execute("INSERT INTO user_blocks VALUES ('u003','u000',?)", (NOW,))
    items = friends.now_listening(con, "u000", NOW)
    by_name = {r["user"]["username"]: r for r in items}
    assert "u003" not in by_name
    assert by_name["u001"]["device"] == "android"
    assert by_name["u001"]["now_playing"] is None and by_name["u001"]["presence"]["online"]
    assert by_name["u002"]["now_playing"]["ref"] == "sc:2"
    assert by_name["u002"]["device"] is None and by_name["u002"]["presence"] is None
    assert items[-1]["user"]["username"] == "u001"


def test_friend_feed_does_not_expand_an_unconfirmed_relationship(library):
    con = library
    # Выдача списка исторически ищет оба направления. Право «Друзья» подтверждает только пара из are_friends.
    con.execute("UPDATE friends SET a='u001',b='u000' WHERE a='u000' AND b='u001'")
    sync.put(con, "u001", "setting", "privacy.now_playing", "friends", NOW)
    assert not friends.visible(con, "u001", "u000", "friends")
    card = next(r for r in friends.now_listening(con, "u000", NOW) if r["user"]["username"] == "u001")
    assert card["now_playing"] is card["presence"] is None


def test_friend_pages_beyond_one_batch(con):
    cold()
    try:
        populate(con, 251)
        items, statements = trace_read(con, reads(con)["playing"])
        assert len(statements) <= 9
        assert [r["now_playing"]["ref"] for r in items] == [f"sc:{i}" for i in range(1, 252)]
    finally:
        cold()


@pytest.mark.parametrize("plan, slots", [("ping", 0), ("echo", 1), ("pod", 2), ("fleet", 3)])
def test_deep_ids_use_full_seat_order_and_current_plan(library, plan, slots):
    con = library
    owner = "u051"
    ids = ["u001", "u002", "u003", "u004"]
    # Время одинаково. Участника u001 нет на странице, но он занимает первое место.
    con.executemany("UPDATE sub_seats SET owner_id=?, added_at=? WHERE member_id=?",
                    [(owner, NOW-1, uid) for uid in reversed(ids)])
    con.execute("UPDATE subscriptions SET plan=?, ends_at=? WHERE user_id=?", (plan, NOW+1, owner))
    con.execute("INSERT INTO subscriptions (user_id,plan,kind,source,started_at,ends_at,created_at)"
                " VALUES (?, 'fleet', 'renew', 'fixture', ?, ?, ?)", (owner, NOW+1, NOW+3, NOW))
    assert subs.valid_seats(con, owner, NOW) == set(ids[:slots])
    for now in (NOW, NOW+1, NOW+3):
        valid = subs.valid_seats(con, owner, now)
        assert subs.deep_ids(con, ids, now) == valid
        assert subs.deep_ids(con, ids[1:], now) == valid.intersection(ids[1:])


def test_device_join_is_unique(library):
    con = library
    insert = ("INSERT INTO sessions (id,user_id,token_hash,device_id,device_name,platform,created_at,last_seen_at)"
              " VALUES (?, 'u001', ?, 'phone', 'test', ?, ?, 1)")
    con.execute(insert, ("first", "fixture-first", "android", 1))
    with pytest.raises(sqlite3.IntegrityError, match=r"sessions\.user_id, sessions\.device_id"):
        con.execute(insert, ("second", "fixture-next", "ios", 2))
