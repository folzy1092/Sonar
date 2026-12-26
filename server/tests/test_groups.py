"""Групповые чаты «Общий» / «Deep» (groups.py, api/groups.py, docs/COMMUNITY.md Э4)."""
import pytest
from fastapi.testclient import TestClient

from sonar import groups, subs
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

DEV = {"id": "d1", "name": "PC", "platform": "windows"}
NAMES = ("owner", "mira", "kostya", "lev", "mod")


@pytest.fixture(autouse=True)
def fresh(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))
    groups._hits.clear()


class Clock:
    t = 1000.0

    def __call__(self):
        return self.t


@pytest.fixture
def clock(monkeypatch):
    c = Clock()
    monkeypatch.setattr(groups, "_clock", c)
    return c


@pytest.fixture
def client(con, tmp_path, clock):
    with TestClient(create_app(con, Settings(data_dir=tmp_path, owner_tg_id=777)), base_url="http://testserver") as c:
        yield c


def h(tok):
    return {"Authorization": f"Bearer {tok}"}


@pytest.fixture
def tok(client, con):
    out = {}
    for name in NAMES:
        out[name] = client.post("/api/auth/register", json={"login": name, "password": "secret-pass", "device": {**DEV, "id": name}}).json()["session"]
    con.execute("UPDATE users SET tg_id = 777 WHERE username = 'owner'")
    uid = con.execute("SELECT id FROM users WHERE username = 'mod'").fetchone()["id"]
    con.execute("INSERT INTO staff (user_id, perms, granted_at, granted_by) VALUES (?, 'moderation', 0, 'x')", (uid,))
    return out


def uid(con, name):
    return con.execute("SELECT id FROM users WHERE username = ?", (name,)).fetchone()["id"]


def give_deep(con, name, days=30, now=None):
    subs.grant(con, uid(con, name), "ping", days, now=now)


def send(client, clock, tok, who, chat="public", **body):
    clock.t += 3          # мимо лимита «1 в 2 секунды»
    return client.post(f"/api/groups/{chat}/messages", headers=h(tok[who]), json=body)


def feed(client, tok, who, chat="public", **q):
    return client.get(f"/api/groups/{chat}/messages", headers=h(tok[who]), params=q)


def settle(done, tries=50):
    import time
    for _ in range(tries):
        if done():
            return
        time.sleep(0.02)


def test_chats_seeded(con):
    assert [r["id"] for r in con.execute("SELECT id FROM group_chats ORDER BY id")] == ["deep", "public"]


def test_list_and_deep_access(client, con, tok, clock):
    ids = lambda who: [c["id"] for c in client.get("/api/groups", headers=h(tok[who])).json()["chats"]]
    assert ids("mira") == ["public"]
    r = feed(client, tok, "mira", "deep")
    assert r.status_code == 403 and r.json()["error"]["code"] == "deep_required"
    assert send(client, clock, tok, "mira", "deep", text="я тут").status_code == 403
    give_deep(con, "mira")
    assert ids("mira") == ["public", "deep"]
    assert send(client, clock, tok, "mira", "deep", text="привет").status_code == 201
    assert feed(client, tok, "mira", "deep").json()["messages"][0]["text"] == "привет"
    # владелец и помощник — без подписки
    assert "deep" in ids("owner") and "deep" in ids("mod")
    assert "deep" not in ids("kostya")


def test_deep_expired_subscription_hides_chat_and_history(client, con, tok, clock):
    give_deep(con, "mira", days=1, now=now_ms() - 3 * 86_400_000)    # кончилась позавчера
    assert "deep" not in [c["id"] for c in client.get("/api/groups", headers=h(tok["mira"])).json()["chats"]]
    give_deep(con, "lev")
    send(client, clock, tok, "lev", "deep", text="секрет")
    assert feed(client, tok, "mira", "deep").status_code == 403
    con.execute("UPDATE subscriptions SET ends_at = ? WHERE user_id = ?", (now_ms() - 1, uid(con, "lev")))
    assert feed(client, tok, "lev", "deep").status_code == 403


def test_unknown_chat(client, tok):
    assert feed(client, tok, "mira", "nope").status_code == 404


def test_news_chat_is_gone(client, tok, clock):
    assert feed(client, tok, "mira", "news").status_code == 404
    assert send(client, clock, tok, "mod", "news", text="x").status_code == 404
    chats = client.get("/api/groups", headers=h(tok["mira"])).json()["chats"]
    assert "news" not in [c["id"] for c in chats] and all(c["can_write"] for c in chats)


def test_migration_drops_news(con, tok):
    from sonar.db import _migrate
    u = uid(con, "mira")
    con.execute("INSERT INTO group_chats (id, kind, created_at) VALUES ('news', 'news', 0)")
    con.execute("INSERT INTO group_messages (id, chat_id, from_id, text, sent_at) VALUES ('n1', 'news', ?, 'старое', 1)", (u,))
    con.execute("INSERT INTO group_messages (id, chat_id, from_id, text, sent_at) VALUES ('p1', 'public', ?, 'живое', 1)", (u,))
    con.execute("INSERT INTO group_reads (user_id, chat_id, read_at) VALUES (?, 'news', 5)", (u,))
    for _ in range(2):
        _migrate(con)
    assert [r["id"] for r in con.execute("SELECT id FROM group_chats ORDER BY id")] == ["deep", "public"]
    assert [r["id"] for r in con.execute("SELECT id FROM group_messages")] == ["p1"]
    assert con.execute("SELECT COUNT(*) FROM group_reads WHERE chat_id = 'news'").fetchone()[0] == 0


def test_message_shape_author_and_attachments(client, con, tok, clock):
    give_deep(con, "mira")
    r = send(client, clock, tok, "mira", text="  лови  ", attachments=[
        {"kind": "track", "ref": "sc:1", "title": "zombie", "artist": "A", "evil": 1},
        {"kind": "playlist", "id": "p", "title": "нельзя"}, {"kind": "junk"}])
    m = r.json()
    assert r.status_code == 201 and m["text"] == "лови"
    assert m["attachments"] == [{"kind": "track", "ref": "sc:1", "title": "zombie", "artist": "A", "cover_url": None}]
    assert m["author"]["username"] == "mira" and m["author"]["deep"] is True and "avatar_url" in m["author"]
    assert send(client, clock, tok, "kostya", text="я").json()["author"]["deep"] is False
    assert send(client, clock, tok, "mira", text=" ").json()["error"]["code"] == "empty"
    assert send(client, clock, tok, "mira", text="я" * 2001).json()["error"]["code"] == "too_long"
    assert send(client, clock, tok, "mira", attachments=[{"kind": "track", "ref": "a", "title": "b"}] * 5).json()["error"]["code"] == "too_many_attachments"
    # ответ на сообщение другого чата не цепляется
    rep = send(client, clock, tok, "kostya", text="ответ", reply_to=m["id"]).json()
    assert rep["reply_to"] == m["id"]
    assert send(client, clock, tok, "mira", "deep", text="x", reply_to=m["id"]).json()["reply_to"] is None


def test_same_client_id_not_duplicated(client, tok, clock):
    a = send(client, clock, tok, "mira", id="m_abcdef12", text="раз")
    b = send(client, clock, tok, "mira", id="m_abcdef12", text="раз")
    assert a.status_code == 201 and b.status_code == 200 and a.json()["id"] == b.json()["id"]
    assert len(feed(client, tok, "mira").json()["messages"]) == 1
    assert send(client, clock, tok, "kostya", id="m_abcdef12", text="чужой").json()["error"]["code"] == "id_taken"


def test_rate_limits(client, tok, clock):
    ok = client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": "раз"})
    assert ok.status_code == 201
    clock.t += 1
    r = client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": "два"})
    e = r.json()["error"]
    assert r.status_code == 429 and e["code"] == "too_fast" and e["retry_after"] == 1 and r.headers["retry-after"] == "1"
    # другой человек не страдает
    assert client.post("/api/groups/public/messages", headers=h(tok["kostya"]), json={"text": "я"}).status_code == 201
    # 20 в минуту: первое уже было + 19 = 20, 21-е — нет
    clock.t += 3
    for i in range(19):
        clock.t += 2.5 if i % 2 else 2.0
        assert client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": f"{i}"}).status_code == 201
    clock.t += 2
    r = client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": "лишнее"})
    assert r.status_code == 429 and r.json()["error"]["retry_after"] >= 1
    clock.t += 61
    assert client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": "снова"}).status_code == 201


def test_invalid_message_does_not_spend_limit(client, tok, clock):
    assert client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": ""}).status_code == 400
    assert client.post("/api/groups/public/messages", headers=h(tok["mira"]), json={"text": "ок"}).status_code == 201


def test_mute(client, con, tok, clock):
    r = client.post("/api/groups/mute", headers=h(tok["mira"]), json={"username": "kostya", "minutes": 10})
    assert r.status_code == 403
    r = client.post("/api/groups/mute", headers=h(tok["mod"]), json={"username": "kostya", "minutes": 10, "reason": "спам"})
    assert r.status_code == 200 and r.json()["reason"] == "спам"
    until = r.json()["until"]
    w = send(client, clock, tok, "kostya", text="я")
    e = w.json()["error"]
    assert w.status_code == 403 and e["code"] == "muted" and e["until"] == until and e["reason"] == "спам"
    assert feed(client, tok, "kostya").status_code == 200      # читать можно
    # нельзя замутить владельца и себя
    assert client.post("/api/groups/mute", headers=h(tok["mod"]), json={"username": "owner", "minutes": 5}).json()["error"]["code"] == "bad_target"
    assert client.post("/api/groups/mute", headers=h(tok["owner"]), json={"username": "mod", "minutes": 5}).json()["error"]["code"] == "bad_target"
    assert client.post("/api/groups/mute", headers=h(tok["mod"]), json={"username": "mod", "minutes": 5}).status_code == 400
    assert client.post("/api/groups/mute", headers=h(tok["mod"]), json={"username": "kostya", "minutes": 0}).status_code == 400
    # снять
    assert client.delete("/api/groups/mute/kostya", headers=h(tok["mira"])).status_code == 403
    assert client.delete("/api/groups/mute/kostya", headers=h(tok["owner"])).status_code == 200
    acts = [r[0] for r in con.execute("SELECT action FROM admin_audit WHERE action LIKE 'group_%' ORDER BY id")]
    assert acts == ["group_mute", "group_unmute"]
    assert send(client, clock, tok, "kostya", text="я").status_code == 201
    assert client.delete("/api/groups/mute/kostya", headers=h(tok["owner"])).status_code == 404


def test_mute_expires(client, con, tok, clock):
    client.post("/api/groups/mute", headers=h(tok["owner"]), json={"username": "lev", "minutes": 1})
    con.execute("UPDATE group_mutes SET until = ?", (now_ms() - 1,))
    assert send(client, clock, tok, "lev", text="я").status_code == 201
    assert con.execute("SELECT COUNT(*) FROM group_mutes").fetchone()[0] == 0


@pytest.mark.parametrize("text", [
    "смотри https://soundcloud.com/a/b", "http://www.youtube.com/watch?v=1", "https://youtu.be/xyz",
    "https://music.yandex.ru/album/1", "https://music.yandex.com/a", "https://open.spotify.com/track/1",
    "https://music.youtube.com/watch?v=1", "https://try-sonar.ru/t/#abc", "www.soundcloud.com/x", "soundcloud.com/x/y",
    "https://m.soundcloud.com/x", "я.е. привет. ок", "https://music.apple.com/ru/album/x", "скинь трек.mp3 и v1.2 или 3.14",
    "https://soundcloud.com/user/track.name?x=1", "https://SoundCloud.com/A",
])
def test_links_allowed(client, tok, clock, text):
    assert send(client, clock, tok, "mira", text=text).status_code == 201


@pytest.mark.parametrize("text", [
    "https://evil.ru/x", "http://t.me/x", "https://soundcloud.com.evil.ru/x", "https://notyoutube.com/x",
    "зайди на evil.com", "https://try-sonar.ru.evil.io", "ok https://soundcloud.com/a и https://bad.xyz",
    "https://evil.ru\\@soundcloud.com/x", "xhttps://evil.ru", "_https://evil.ru", "ftp://evil.ru", "//evil.ru/x",
    "https:/evil.ru", "evil.de/x", "evil.lv", "пример.рф", "127.0.0.1:8080", "https://xn--e1afmkfd.xn--p1ai/",
    "https://soundcloud.com.evil.com/x", "https://soundcloud.com@evil.ru/", "https://soundcloud.com/r?u=//evil.ru",
    "https://evil.ru/x.mp3",
])
def test_links_rejected(client, tok, clock, text):
    r = send(client, clock, tok, "mira", text=text)
    assert r.status_code == 400 and r.json()["error"]["code"] == "link_not_allowed"


def test_edit_48h_and_ownership(client, con, tok, clock):
    m = send(client, clock, tok, "mira", text="раз").json()
    url = f"/api/groups/public/messages/{m['id']}"
    clock.t += 3
    r = client.patch(url, headers=h(tok["mira"]), json={"text": "два"})
    assert r.status_code == 200 and r.json()["text"] == "два" and r.json()["edited_at"]
    assert client.patch(url, headers=h(tok["kostya"]), json={"text": "взлом"}).status_code == 404
    assert client.patch(url, headers=h(tok["mira"]), json={"text": "https://evil.ru"}).json()["error"]["code"] == "link_not_allowed"
    assert client.patch(url, headers=h(tok["mira"]), json={"text": " "}).json()["error"]["code"] == "empty"
    con.execute("UPDATE group_messages SET sent_at = ?", (now_ms() - 49 * 3600_000,))
    assert client.patch(url, headers=h(tok["mira"]), json={"text": "поздно"}).json()["error"]["code"] == "too_old"
    # в другом чате такого сообщения нет
    assert client.patch(f"/api/groups/deep/messages/{m['id']}", headers=h(tok["mira"]), json={"text": "x"}).status_code == 404


def test_edit_goes_through_rate_limit(client, tok, clock):
    m = send(client, clock, tok, "mira", text="раз").json()
    url = f"/api/groups/public/messages/{m['id']}"
    r = client.patch(url, headers=h(tok["mira"]), json={"text": "два"})        # сразу за отправкой — рано
    assert r.status_code == 429 and r.json()["error"]["code"] == "too_fast"
    clock.t += 3
    assert client.patch(url, headers=h(tok["mira"]), json={"text": "два"}).status_code == 200
    assert client.patch(url, headers=h(tok["mira"]), json={"text": "три"}).status_code == 429


def test_cover_only_from_service_cdn(client, tok, clock):
    def cover(url):
        a = {"kind": "track", "ref": "sc:1", "title": "t", "cover_url": url}
        return send(client, clock, tok, "mira", attachments=[a]).json()["attachments"][0]["cover_url"]
    for ok in ("https://i1.sndcdn.com/a.jpg", "https://avatars.yandex.net/x", "https://i.scdn.co/image/1",
               "https://lh3.googleusercontent.com/x", "https://i.ytimg.com/vi/1/a.jpg", "https://is1-ssl.mzstatic.com/a.jpg"):
        assert cover(ok) == ok
    for bad in ("https://evil.ru/pixel.png", "http://i1.sndcdn.com/a.jpg", "https://sndcdn.com.evil.ru/a.jpg",
                "https://evil.ru/?x=i.scdn.co", "javascript:alert(1)"):
        assert cover(bad) is None


def test_delete_own_and_by_moderator(client, con, tok, clock):
    a = send(client, clock, tok, "mira", text="моё", attachments=[{"kind": "track", "ref": "a", "title": "b"}]).json()
    b = send(client, clock, tok, "kostya", text="грубость").json()
    assert client.delete(f"/api/groups/public/messages/{b['id']}", headers=h(tok["mira"])).status_code == 403
    r = client.delete(f"/api/groups/public/messages/{b['id']}", headers=h(tok["mod"]))
    assert r.status_code == 200 and r.json()["deleted"] and r.json()["text"] == ""
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action = 'group_delete' AND admin = '@mod'").fetchone()[0] == 1
    assert client.delete(f"/api/groups/public/messages/{a['id']}", headers=h(tok["mira"])).json()["attachments"] == []
    feed_ = feed(client, tok, "lev").json()["messages"]
    assert [m["deleted"] for m in feed_] == [True, True]       # место в ленте остаётся
    assert client.patch(f"/api/groups/public/messages/{a['id']}", headers=h(tok["mira"]), json={"text": "x"}).json()["error"]["code"] == "deleted"


def test_block_hides_author_from_blocker(client, con, tok, clock):
    client.get("/api/groups", headers=h(tok["mira"]))      # первый заход: «прочитано»
    con.execute("UPDATE group_reads SET read_at = read_at - 5")
    send(client, clock, tok, "kostya", text="от заблокированного")
    send(client, clock, tok, "lev", text="от нормального")
    assert client.post("/api/users/kostya/block", headers=h(tok["mira"])).status_code in (200, 201, 204)
    assert [m["text"] for m in feed(client, tok, "mira").json()["messages"]] == ["от нормального"]
    assert len(feed(client, tok, "lev").json()["messages"]) == 2
    chat = client.get("/api/groups", headers=h(tok["mira"])).json()["chats"][0]
    assert chat["last"]["text"] == "от нормального" and chat["unread"] == 1


def _open_lists(client, tok, con, *names):
    """Первый заход в чаты (ставит «прочитано»), затем отметка чуть назад — чтобы следующие сообщения точно были новее."""
    for n in names:
        client.get("/api/groups", headers=h(tok[n]))
    con.execute("UPDATE group_reads SET read_at = read_at - 5")


def test_unread_and_read(client, con, tok, clock):
    _open_lists(client, tok, con, "mira", "lev")
    send(client, clock, tok, "mira", text="раз")
    send(client, clock, tok, "mira", text="два")
    send(client, clock, tok, "kostya", text="три")
    pub = lambda who: client.get("/api/groups", headers=h(tok[who])).json()["chats"][0]
    assert pub("mira")["unread"] == 1 and pub("lev")["unread"] == 3 and pub("lev")["last"]["text"] == "три"
    at = client.post("/api/groups/public/read", headers=h(tok["lev"]), json={}).json()["at"]
    assert at > 0 and pub("lev")["unread"] == 0 and pub("lev")["my_read_at"] == at
    con.execute("UPDATE group_reads SET read_at = read_at - 5")
    send(client, clock, tok, "mira", text="четыре")
    assert pub("lev")["unread"] == 1
    assert client.post("/api/groups/deep/read", headers=h(tok["lev"]), json={}).status_code == 403


def test_newcomer_has_no_old_unread(client, con, tok, clock):
    send(client, clock, tok, "mira", text="давно")
    con.execute("UPDATE group_messages SET sent_at = sent_at - 10000")
    pub = lambda: client.get("/api/groups", headers=h(tok["lev"])).json()["chats"][0]
    assert pub()["unread"] == 0 and pub()["last"]["text"] == "давно"
    con.execute("UPDATE group_reads SET read_at = read_at - 5")
    send(client, clock, tok, "mira", text="свежее")
    assert pub()["unread"] == 1


def test_list_reports_mute(client, tok):
    assert client.get("/api/groups", headers=h(tok["lev"])).json()["muted_until"] is None
    until = client.post("/api/groups/mute", headers=h(tok["mod"]), json={"username": "lev", "minutes": 5}).json()["until"]
    r = client.get("/api/groups", headers=h(tok["lev"])).json()
    assert r["muted"] is True and r["muted_until"] == until


def test_pagination(client, tok, clock):
    for i in range(5):
        send(client, clock, tok, "mira", text=str(i))
    page = feed(client, tok, "kostya", limit=2).json()["messages"]
    assert [m["text"] for m in page] == ["3", "4"]
    older = feed(client, tok, "kostya", limit=10, before=page[0]["sent_at"], before_id=page[0]["id"]).json()["messages"]
    assert [m["text"] for m in older] == ["0", "1", "2"]


def test_live_delivery(client, con, tok, clock):
    give_deep(con, "lev")
    with client.websocket_connect("/api/live", headers=h(tok["kostya"])) as k, \
         client.websocket_connect("/api/live", headers=h(tok["lev"])) as lv:
        assert k.receive_json()["type"] == "hello" and lv.receive_json()["type"] == "hello"
        m = send(client, clock, tok, "mira", text="всем").json()
        got = k.receive_json()
        assert got["type"] == "group.message" and got["message"]["id"] == m["id"] and got["message"]["author"]["username"] == "mira"
        assert lv.receive_json()["message"]["id"] == m["id"]
        clock.t += 3
        client.patch(f"/api/groups/public/messages/{m['id']}", headers=h(tok["mira"]), json={"text": "правка"})
        assert k.receive_json()["type"] == "group.edit"
        client.delete(f"/api/groups/public/messages/{m['id']}", headers=h(tok["mira"]))
        assert k.receive_json()["type"] == "group.delete"
        # deep — только тому, у кого есть доступ: kostya следующим событием получит уже публичное
        assert [lv.receive_json()["type"] for _ in range(2)] == ["group.edit", "group.delete"]
        d = send(client, clock, tok, "lev", "deep", text="только свои").json()
        assert lv.receive_json()["message"]["id"] == d["id"]
        p = send(client, clock, tok, "mira", text="публичное").json()
        assert k.receive_json()["message"]["id"] == p["id"]


def test_live_targets_filter(con):
    c = con
    for i, n in enumerate(("a", "b", "c", "d")):
        c.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,0)", (n, i + 1, n, n, n))
    subs.grant(c, "b", "ping", 30)
    c.execute("INSERT INTO user_blocks (user_id, blocked_id, created_at) VALUES ('c', 'a', 0)")
    assert groups.live_targets(c, "deep", "a", ["b", "c", "d"], None) == ["b"]
    assert groups.live_targets(c, "public", "a", ["b", "c", "d"], None) == ["b", "d"]   # c заблокировал автора


def test_live_targets_skip_banned(con):
    for i, n in enumerate(("a", "b", "c")):
        con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,0)", (n, i + 1, n, n, n))
    con.execute("UPDATE users SET banned = 1 WHERE id = 'c'")
    assert groups.live_targets(con, "public", "a", ["b", "c"], None) == ["b"]


def test_mention_push_capped_per_author(client, con, tok, clock):
    from sonar.api import groups as api_groups
    api_groups._pushed.clear()
    api_groups._mentions.clear()
    got = []

    async def hook(tg_id, chat, msg, mention):
        got.append(tg_id)
    client.app.state.on_group = hook
    for i, n in enumerate(NAMES):
        if n != "mira":
            con.execute("UPDATE users SET tg_id = ? WHERE username = ?", (100 + i, n))
    con.execute("UPDATE users SET tg_id = 777 WHERE username = 'owner'")
    send(client, clock, tok, "mira", text="@owner @kostya @lev @mod")
    settle(lambda: len(got) >= 4)
    assert len(got) == 4
    got.clear()
    api_groups._pushed.clear()          # другой чат / другой человек — но у автора осталась одна из пяти
    send(client, clock, tok, "mira", text="@owner @kostya")
    settle(lambda: len(got) >= 1)
    assert len(got) == 1


def test_mention_push(client, con, tok, clock):
    got = []

    async def hook(tg_id, chat, msg, mention):
        got.append((tg_id, chat, mention, msg["text"]))
    client.app.state.on_group = hook
    for n, t in (("kostya", 11), ("lev", 22), ("mod", 33)):
        con.execute("UPDATE users SET tg_id = ? WHERE username = ?", (t, n))
    send(client, clock, tok, "mira", text="@kostya глянь и @lev")
    settle(lambda: len(got) >= 2)
    assert sorted((g[0], g[2]) for g in got) == [(11, True), (22, True)]
    # упоминание тому же человеку в том же чате — не чаще раза в 10 минут
    got.clear()
    send(client, clock, tok, "mira", text="@kostya ещё раз")
    settle(lambda: got, 5)
    assert got == []


def test_group_push_settings_and_online(client, con, tok, clock):
    from sonar.api import groups as api_groups
    api_groups._pushed.clear()
    got = []

    async def hook(tg_id, chat, msg, mention):
        got.append((tg_id, mention))
    client.app.state.on_group = hook
    for n, t in (("kostya", 11), ("lev", 22)):
        con.execute("UPDATE users SET tg_id = ? WHERE username = ?", (t, n))
    # группа без упоминаний: только у кого notify.group_chats = true
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'notify.group_chats', 'true', 1, 0)", (uid(con, "kostya"),))
    # lev упомянут, но notify.messages выключен
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'notify.messages', 'false', 1, 0)", (uid(con, "lev"),))
    send(client, clock, tok, "mira", text="привет @lev")
    settle(lambda: got)
    assert got == [(11, False)]
    # подключён к Sonar — пуша нет
    api_groups._pushed.clear()
    got.clear()
    with client.websocket_connect("/api/live", headers=h(tok["kostya"])) as ws:
        ws.receive_json()
        send(client, clock, tok, "mira", text="ещё")
        ws.receive_json()
    assert got == []
    # kostya без подписки не получает пуш о Deep
    api_groups._pushed.clear()
    give_deep(con, "mira")
    send(client, clock, tok, "mira", "deep", text="@kostya тест")
    settle(lambda: got, 5)
    assert got == []


def test_prune_30_days(client, con, tok, clock):
    send(client, clock, tok, "mira", text="старое")
    send(client, clock, tok, "mira", text="новое")
    old = con.execute("SELECT id FROM group_messages ORDER BY sent_at LIMIT 1").fetchone()["id"]
    con.execute("UPDATE group_messages SET sent_at = ? WHERE id = ?", (now_ms() - 31 * 86_400_000, old))
    con.execute("INSERT INTO group_mutes (user_id, until, created_at) VALUES (?, ?, 0)", (uid(con, "lev"), now_ms() - 5))
    assert groups.prune(con) == 1
    assert [m["text"] for m in feed(client, tok, "mira").json()["messages"]] == ["новое"]
    assert con.execute("SELECT COUNT(*) FROM group_mutes").fetchone()[0] == 0


def test_requires_login(client):
    assert client.get("/api/groups").status_code == 401


@pytest.mark.parametrize("change", ["lost_access", "relinked", "muted", "quiet", "blocked", "read", "online",
                                    "deleted", "edited", "removed_mention", "mentions_off", "banned"])
def test_delayed_group_notice(con, monkeypatch, clock, change):
    import asyncio
    from types import SimpleNamespace
    from sonar.api import groups as api
    from sonar.live import Hub

    for i, name in enumerate(("mira", "kostya"), 1):
        con.execute("INSERT INTO users(id,number,username,login,display_name,created_at,tg_id) VALUES (?,?,?,?,?,1,?)",
                    (name, i, name, name, name, i))
        give_deep(con, name)
    if change == "quiet":
        con.execute("INSERT INTO sync_rows(user_id,type,key,value_json,rev,client_ts)"
                    " VALUES ('kostya','setting','notify.group_chats','true',1,0)")
    waiting, sent = [], []

    async def hook(tg, chat, msg, mention):
        sent.append((tg, chat, msg["text"], mention))

    state = SimpleNamespace(con=con, on_group=hook, hub=Hub(), settings=SimpleNamespace(owner_tg_id=None))
    req = SimpleNamespace(app=SimpleNamespace(state=state))
    monkeypatch.setattr(api, "_keep", lambda request, task: waiting.append(task))
    monkeypatch.setattr(api, "_mentions", {})
    monkeypatch.setattr(api, "_pushed", {})
    text = "до" if change == "quiet" else "@kostya до"
    msg, _ = groups.send(con, "mira", "deep", {"text": text}, None)
    api._publish(req, "deep", {"type": "group.message", "message": msg}, "mira", push=True)
    assert len(waiting) == 1
    if change == "lost_access":
        con.execute("DELETE FROM subscriptions WHERE user_id='kostya'")
    elif change == "relinked":
        con.execute("UPDATE users SET tg_id=33 WHERE id='kostya'")
    elif change == "muted":
        con.execute("INSERT INTO group_mutes(user_id) VALUES ('mira')")
    elif change == "quiet":
        con.execute("DELETE FROM sync_rows")
    elif change == "blocked":
        con.execute("INSERT INTO user_blocks(user_id,blocked_id,created_at) VALUES ('kostya','mira',1)")
    elif change == "read":
        groups.read(con, "kostya", "deep", msg["sent_at"], None)
    elif change == "online":
        state.hub.users["kostya"] = {object()}
    elif change == "deleted":
        groups.delete(con, "mira", "deep", msg["id"], None)
    elif change in ("edited", "removed_mention"):
        clock.t += 3
        groups.edit(con, "mira", "deep", msg["id"], "@kostya после" if change == "edited" else "после", None)
    elif change == "mentions_off":
        con.execute("INSERT INTO sync_rows(user_id,type,key,value_json,rev,client_ts)"
                    " VALUES ('kostya','setting','notify.messages','false',1,0)")
    elif change == "banned":
        con.execute("UPDATE users SET banned=1 WHERE id='kostya'")
    asyncio.run(waiting.pop())
    assert sent == ([(2, "deep", "@kostya после", True)] if change == "edited" else [])
    if not sent:
        assert not api._pushed and not api._mentions


def test_concurrent_group_retry(tmp_path, clock):
    from sonar.db import connect
    path = tmp_path / "group.sqlite"
    con, other = connect(path), connect(path)
    try:
        con.execute("INSERT INTO users(id,number,username,login,display_name,created_at)"
                    " VALUES ('mira',1,'mira','mira','mira',1)")
        data = {"id": "m_repeat01", "text": "один раз"}
        first = []

        def competing(sql):
            if sql == "BEGIN IMMEDIATE" and not first:
                clock.t += 3
                first.append(groups.send(other, "mira", "public", data, None))

        con.set_trace_callback(competing)
        msg, fresh = groups.send(con, "mira", "public", data, None)
        assert not fresh and first == [(msg, True)]
        assert groups.messages(con, "mira", "public", None) == [msg]
    finally:
        con.close()
        other.close()


@pytest.mark.parametrize("action", ["send", "edit", "read", "mute"])
def test_delayed_group_write_after_logout(client, con, tok, clock, monkeypatch, action):
    from sonar import sessions
    from sonar.api import groups as api
    who = "owner" if action == "mute" else "mira"
    session = sessions.app_session(con, tok[who])
    original = api.small_body
    mid = send(client, clock, tok, "mira", text="до").json()["id"]
    clock.t += 3

    async def delayed(request):
        data = await original(request)
        sessions.drop(con, session.id)
        return data

    def snapshot():
        return [[tuple(row) for row in con.execute(f"SELECT * FROM {table} ORDER BY 1")]
                for table in ("group_messages", "group_reads", "group_mutes")]

    before = snapshot()
    monkeypatch.setattr(api, "small_body", delayed)
    routes = {"send": "public/messages", "edit": f"public/messages/{mid}", "read": "public/read", "mute": "mute"}
    call = client.patch if action == "edit" else client.post
    r = call("/api/groups/" + routes[action], headers=h(tok[who]),
             json={"text": "после", "username": "kostya", "minutes": 5})
    assert r.status_code == 401
    assert snapshot() == before
