"""«Вместе» (COMMUNITY.md Э3): таблица слушателей, популярные плейлисты, счётчики открытий и сохранений."""
import pytest
from fastapi.testclient import TestClient

from sonar import community, friends, subs
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

H = 3_600_000
DAY = 86_400_000


@pytest.fixture(autouse=True)
def fresh(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))
    community.reset()


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def reg(client, name):
    r = client.post("/api/auth/register", json={"login": name, "password": "secret-pass",
                                               "device": {"id": name, "name": name, "platform": "windows"}}).json()
    return {"Authorization": f"Bearer {r['session']}"}


def uid(con, name):
    return con.execute("SELECT id FROM users WHERE login = ?", (name,)).fetchone()["id"]


def listen(con, user, hours, at=None, n=1, context=None):
    for i in range(n):
        con.execute("INSERT INTO plays (user_id, ref, artist, context, played_at, listened_ms) VALUES (?,?,?,?,?,?)",
                    (user, f"sc:{i}", "A", context, (at or now_ms()) - i, int(hours * H / n)))


def stats(con, user, value):
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'privacy.stats', ?, 1, 0)",
                (user, value))


def get(client, h, **q):
    return client.get("/api/community/listeners", headers=h, params=q)


def test_listeners_sorted_by_hours_with_me_and_rounding(client, con):
    me, a, b = reg(client, "mira"), reg(client, "anna"), reg(client, "boris")
    listen(con, uid(con, "anna"), 5.04, n=3)
    listen(con, uid(con, "boris"), 9)
    listen(con, uid(con, "mira"), 1)
    got = get(client, me).json()
    assert [(i["pos"], i["user"]["username"], i["hours"]) for i in got["items"]] == [(1, "boris", 9.0), (2, "anna", 5.0), (3, "mira", 1.0)]
    assert got["items"][1]["plays"] == 3 and got["me"] == {"pos": 3, "hours": 1.0, "plays": 1}
    assert got["period"] == "week" and got["scope"] == "all" and set(got["items"][0]["user"]) >= {"username", "display_name", "avatar_url", "deep"}
    assert client.get("/api/community/listeners").status_code == 401
    assert get(client, me, period="year").status_code == 400


def test_periods_and_import_not_counted(client, con):
    me = reg(client, "mira")
    reg(client, "anna")
    now = now_ms()
    listen(con, uid(con, "anna"), 2, at=now - 10 * DAY)        # месяц, не неделя
    listen(con, uid(con, "anna"), 3, at=now - 40 * DAY)        # только за всё время
    listen(con, uid(con, "anna"), 50, context="import")        # импорт истории не считается
    assert get(client, me).json()["items"] == []
    assert [i["hours"] for i in get(client, me, period="month").json()["items"]] == [2.0]
    assert [i["hours"] for i in get(client, me, period="all").json()["items"]] == [5.0]
    assert get(client, me, period="all").json()["me"] is None   # у меня прослушиваний нет


def test_closed_stats_hidden_from_others_but_visible_to_self(client, con):
    me, other = reg(client, "mira"), reg(client, "anna")
    listen(con, uid(con, "mira"), 8)
    listen(con, uid(con, "anna"), 3)
    stats(con, uid(con, "mira"), '"nobody"')
    mine = get(client, me).json()
    assert [i["user"]["username"] for i in mine["items"]] == ["mira", "anna"] and mine["me"]["pos"] == 1
    theirs = get(client, other).json()                          # кэш общий, но мира в нём нет
    assert [i["user"]["username"] for i in theirs["items"]] == ["anna"] and theirs["me"]["pos"] == 1
    again = get(client, me).json()                              # и из кэша себя видит
    assert again["me"]["pos"] == 1 and len(again["items"]) == 2
    stats(con, uid(con, "anna"), '"friends"')                   # «друзья» для общего рейтинга — тоже закрыто
    community.reset()
    assert [i["user"]["username"] for i in get(client, other).json()["items"]] == ["anna"]   # себя видит
    assert [i["user"]["username"] for i in get(client, reg(client, "carl")).json()["items"]] == []


def test_banned_not_listed(client, con):
    me = reg(client, "mira")
    reg(client, "anna")
    listen(con, uid(con, "anna"), 4)
    con.execute("UPDATE users SET banned = 1 WHERE login = 'anna'")
    assert get(client, me).json()["items"] == []


def test_friends_scope(client, con):
    me = reg(client, "mira")
    reg(client, "anna"), reg(client, "boris"), reg(client, "carl"), reg(client, "dina")
    for n, h in (("anna", 4), ("boris", 6), ("carl", 9), ("dina", 2), ("mira", 1)):
        listen(con, uid(con, n), h)
    for n in ("anna", "boris", "dina"):
        a, b = friends.pair(uid(con, "mira"), uid(con, n))
        con.execute("INSERT INTO friends (a, b, since) VALUES (?,?,0)", (a, b))
    stats(con, uid(con, "anna"), '"friends"')                   # друзьям видно
    stats(con, uid(con, "boris"), '"nobody"')                   # никому
    got = get(client, me, scope="friends").json()
    assert [i["user"]["username"] for i in got["items"]] == ["anna", "dina", "mira"]   # carl не друг, boris закрыт
    assert got["me"]["pos"] == 3 and got["scope"] == "friends"
    all_ = get(client, me, scope="all").json()                  # в общем «только друзьям» не видно
    assert [i["user"]["username"] for i in all_["items"]] == ["carl", "dina", "mira"]
    con.execute("UPDATE users SET banned = 1 WHERE login = 'dina'")
    community.reset()
    assert [i["user"]["username"] for i in get(client, me, scope="friends").json()["items"]] == ["anna", "mira"]


def test_limit_clamped_and_deep_flag(client, con):
    me = reg(client, "mira")
    for i in range(12):
        reg(client, f"user{i:02d}")
        listen(con, uid(con, f"user{i:02d}"), 1 + i)
    subs.grant(con, uid(con, "user11"), "ping", 30)
    got = get(client, me, limit=1).json()                       # меньше 10 — берём 10
    assert len(got["items"]) == 10 and got["items"][0]["user"]["deep"] is True and got["items"][1]["user"]["deep"] is False
    assert len(get(client, me, limit=500).json()["items"]) == 12


def test_cache_holds_ten_minutes(client, con):
    me = reg(client, "mira")
    reg(client, "anna")
    listen(con, uid(con, "anna"), 1)
    assert get(client, me).json()["items"][0]["hours"] == 1.0
    listen(con, uid(con, "anna"), 5)
    assert get(client, me).json()["items"][0]["hours"] == 1.0   # из кэша
    community.reset()
    assert get(client, me).json()["items"][0]["hours"] == 6.0


# ---- плейлисты ----

SNAP = {"kind": "playlist", "name": "Вечер", "cover": "https://avatars.yandex.net/get-music-content/1/a/200x200",
        "tracks": [{"ref": "ym:1", "title": "t", "artist": "a", "cover_url": "https://i1.sndcdn.com/artworks-1-large.jpg"}]}


def share(client, h, name):
    return client.post("/api/share", headers=h, json={**SNAP, "name": name}).json()["code"]


def test_open_counted_once_a_day_not_from_owner(client, con):
    owner, viewer = reg(client, "mira"), reg(client, "anna")
    code = share(client, owner, "Вечер")
    row = lambda: con.execute("SELECT opens, saves FROM list_shares WHERE code = ?", (code,)).fetchone()
    client.get(f"/api/share/p/{code}", headers=owner)
    assert row()["opens"] == 0                                  # владелец не накручивает
    client.get(f"/api/share/p/{code}", headers=viewer)
    client.get(f"/api/share/p/{code}", headers=viewer)
    assert row()["opens"] == 1                                  # раз в сутки на пользователя
    client.get(f"/api/share/p/{code}")                          # гость — по IP
    client.get(f"/api/share/p/{code}")
    assert row()["opens"] == 2
    con.execute("UPDATE list_share_opens SET day = day - 1")
    client.get(f"/api/share/p/{code}", headers=viewer)          # на следующий день — снова
    assert row()["opens"] == 3
    client.get("/api/share/p/nope123")                          # нет кода — не падаем
    assert client.get("/api/share/p/nope123").status_code == 404


def test_saved_once_per_user(client, con):
    owner, viewer = reg(client, "mira"), reg(client, "anna")
    code = share(client, owner, "Вечер")
    assert client.post(f"/api/share/p/{code}/saved").status_code == 401
    assert client.post("/api/share/p/nope123/saved", headers=viewer).status_code == 404
    assert client.post(f"/api/share/p/{code}/saved", headers=owner).json()["counted"] is False
    assert client.post(f"/api/share/p/{code}/saved", headers=viewer).json() == {"ok": True, "counted": True}
    assert client.post(f"/api/share/p/{code}/saved", headers=viewer).json()["counted"] is False
    assert con.execute("SELECT saves FROM list_shares WHERE code = ?", (code,)).fetchone()["saves"] == 1


def test_playlists_sorted_by_score_and_hide_banned(client, con):
    owner, a, b = reg(client, "mira"), reg(client, "anna"), reg(client, "boris")
    quiet, hot, middle = share(client, owner, "Тихий"), share(client, owner, "Горячий"), share(client, owner, "Средний")
    for h in (a, b):
        client.get(f"/api/share/p/{hot}", headers=h)
    client.post(f"/api/share/p/{hot}/saved", headers=a)
    client.get(f"/api/share/p/{middle}", headers=a)
    got = client.get("/api/community/playlists", headers=a).json()
    assert [i["title"] for i in got["items"]] == ["Горячий", "Средний", "Тихий"]   # тихий — свежий, но без счёта: в конце
    top = got["items"][0]
    assert top["code"] == hot and top["kind"] == "playlist" and top["opens"] == 2 and top["saves"] == 1
    assert top["owner"]["username"] == "mira" and top["track_count"] == 1 and len(top["covers"]) == 2
    assert got["period"] == "week" and quiet == got["items"][2]["code"]
    assert len(client.get("/api/community/playlists", headers=a, params={"limit": 2}).json()["items"]) == 2
    assert client.get("/api/community/playlists", headers=a, params={"period": "month"}).status_code == 400
    assert client.get("/api/community/playlists").status_code == 401
    con.execute("UPDATE users SET banned = 1 WHERE login = 'mira'")
    assert client.get("/api/community/playlists", headers=b).json()["items"] == []


def test_playlists_week_vs_all(client, con):
    owner, a = reg(client, "mira"), reg(client, "anna")
    old, new = share(client, owner, "Старый"), share(client, owner, "Новый")
    con.execute("UPDATE list_shares SET created_at = ?, opens = 10 WHERE code = ?", (now_ms() - 30 * DAY, old))
    client.get(f"/api/share/p/{new}", headers=a)
    week = [i["title"] for i in client.get("/api/community/playlists", headers=a).json()["items"]]
    assert week == ["Новый"]                                    # старый без открытий за неделю не попадает
    every = [i["title"] for i in client.get("/api/community/playlists", headers=a, params={"period": "all"}).json()["items"]]
    assert every == ["Старый", "Новый"]


# ---- ревью: приватность плейлистов, блокировки, дубли, чистка, план запроса ----

def block(con, owner, who):
    con.execute("INSERT INTO user_blocks (user_id, blocked_id, created_at) VALUES (?,?,0)", (uid(con, owner), uid(con, who)))


def test_playlists_respect_privacy_playlists(client, con):
    owner, a = reg(client, "mira"), reg(client, "anna")
    share(client, owner, "Вечер")
    for value in ('"nobody"', '"friends"'):
        con.execute("DELETE FROM sync_rows")
        con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'privacy.playlists', ?, 1, 0)",
                    (uid(con, "mira"), value))
        for period in ("week", "all"):
            assert client.get("/api/community/playlists", headers=a, params={"period": period}).json()["items"] == []
    con.execute("UPDATE sync_rows SET value_json = '\"everyone\"'")
    assert len(client.get("/api/community/playlists", headers=a).json()["items"]) == 1


def test_blockers_hidden_from_both(client, con):
    me, a = reg(client, "mira"), reg(client, "anna")
    reg(client, "boris")
    listen(con, uid(con, "anna"), 5)
    listen(con, uid(con, "boris"), 3)
    listen(con, uid(con, "mira"), 1)
    share(client, a, "Вечер")
    block(con, "anna", "mira")                                  # анна заблокировала миру
    got = get(client, me).json()
    assert [i["user"]["username"] for i in got["items"]] == ["boris", "mira"] and got["me"]["pos"] == 2
    assert [i["user"]["username"] for i in get(client, a).json()["items"]] == ["anna", "boris", "mira"]   # кэш общий — другим анна на месте
    assert client.get("/api/community/playlists", headers=me).json()["items"] == []
    assert len(client.get("/api/community/playlists", headers=reg(client, "carl")).json()["items"]) == 1


def test_friends_cache_not_shared_between_users(client, con):
    me, other = reg(client, "mira"), reg(client, "anna")
    reg(client, "boris")
    listen(con, uid(con, "boris"), 4)
    x, y = friends.pair(uid(con, "mira"), uid(con, "boris"))
    con.execute("INSERT INTO friends (a, b, since) VALUES (?,?,0)", (x, y))
    assert [i["user"]["username"] for i in get(client, me, scope="friends").json()["items"]] == ["boris"]
    assert get(client, other, scope="friends").json()["items"] == []


def test_playlists_one_snapshot_per_name_and_week_counts(client, con):
    owner, a = reg(client, "mira"), reg(client, "anna")
    first = share(client, owner, "Вечер")
    second = client.post("/api/share", headers=owner, json={**SNAP, "name": "Вечер", "tracks": SNAP["tracks"] + [
        {"ref": "ym:2", "title": "u", "artist": "b"}]}).json()["code"]
    client.get(f"/api/share/p/{first}", headers=a)
    got = client.get("/api/community/playlists", headers=a).json()["items"]
    assert [i["code"] for i in got] == [first]                  # лучший счёт из двух одноимённых
    assert got[0]["opens"] == 1 and second != first
    con.execute("UPDATE list_shares SET opens = 40 WHERE code = ?", (first,))
    assert client.get("/api/community/playlists", headers=a).json()["items"][0]["opens"] == 1   # за неделю — недельные
    assert client.get("/api/community/playlists", headers=a, params={"period": "all"}).json()["items"][0]["opens"] == 40


def test_old_open_rows_are_purged(client, con):
    owner, a = reg(client, "mira"), reg(client, "anna")
    code = share(client, owner, "Вечер")
    con.execute("INSERT INTO list_share_opens (code, who, day) VALUES (?, 'ip:1.1.1.1', ?)", (code, now_ms() // DAY - 7))
    client.get(f"/api/share/p/{code}", headers=a)
    assert [r["who"] for r in con.execute("SELECT who FROM list_share_opens")] == [f"u:{uid(con, 'anna')}"]
    assert client.get(f"/api/share/p/{code}", headers=a).headers["cache-control"] == "private, max-age=30"


def test_listeners_query_uses_time_index(con):
    plan = " ".join(str(tuple(r)) for r in con.execute(
        "EXPLAIN QUERY PLAN SELECT user_id, SUM(listened_ms), COUNT(*) FROM plays WHERE (context IS NULL OR context != 'import')"
        " AND played_at >= 1 AND user_id IN (SELECT u.id FROM users u WHERE u.banned = 0) GROUP BY user_id"))
    assert "plays_time" in plan or "plays_user_time" in plan


def test_listeners_carry_nick_style_only_when_set(client, con):
    me, _ = reg(client, "mira"), reg(client, "anna")
    listen(con, uid(con, "anna"), 2)
    listen(con, uid(con, "mira"), 1)
    for key, value in (("profile.nick_effect", '"neon"'), ("profile.color", '"pink"'), ("profile.nick_font", '"evil"')):
        con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', ?, ?, 1, 0)",
                    (uid(con, "anna"), key, value))
    items = get(client, me).json()["items"]
    assert items[0]["user"]["nick"] == {"color": "pink", "nick_effect": "neon"}, "чужой шрифт отброшен"
    assert "nick" not in items[1]["user"], "у ника без стиля поля нет"


def test_playlists_skip_hidden_playlist_by_source(client, con):
    owner, a = reg(client, "mira"), reg(client, "anna")
    client.post("/api/share", headers=owner, json={**SNAP, "name": "Скрытый", "source": "pl:p1"})
    client.post("/api/share", headers=owner, json={**SNAP, "name": "Открытый", "source": "pl:p2"})
    names = lambda: sorted(i["title"] for i in client.get("/api/community/playlists", headers=a).json()["items"])
    assert names() == ["Открытый", "Скрытый"]
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'privacy.hidden_playlists', ?, 1, 0)",
                (uid(con, "mira"), '["p1"]'))
    assert names() == ["Открытый"]
    # на телефоне массив лежит строкой
    con.execute("UPDATE sync_rows SET value_json = ? WHERE key = 'privacy.hidden_playlists'", ('"[\\"p2\\"]"',))
    assert names() == ["Скрытый"]
