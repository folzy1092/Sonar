"""Вебхуки (PACK_2 §8): каждое правило безопасности из спеки — отдельной проверкой. Адреса (https, внутренние сети,
обёртки IPv6), DNS при соединении, редиректы, предел ответа и таймаут, подпись, секрет один раз, 3 на человека,
повторы 1/10/60 с, выключение после 20 неудач, формат Discord, тело ≤ 4 КБ, события из синка и плеера."""
import asyncio
import hashlib
import hmac
import json
import time

import pytest
from aiohttp import web
from cryptography.fernet import Fernet
from fastapi.testclient import TestClient

from sonar import sync, webhooks
from sonar.db import now_ms
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
CARD = {"ref": "ym:123", "title": "Star Shopping", "artist": "Lil Peep", "duration_ms": 142000,
        "cover_url": "https://avatars.yandex.net/get-music-content/1/a/400x400"}


async def public_dns(host, port, family):
    return ["93.184.216.34"]


@pytest.fixture
def api(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    data = tmp_path / "data"
    data.mkdir()
    app = create_app(con, Settings(data_dir=data))
    app.state.webhooks.lookup = public_dns
    c = TestClient(app, base_url="http://testserver")
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    return c, {"Authorization": f"Bearer {token}"}, app


# ---- адреса ----

@pytest.mark.parametrize("url", ["http://hook.example/x", "ftp://hook.example/x", "hook.example/x", "//hook.example"])
def test_only_https(url):
    with pytest.raises(webhooks.WebhookError):
        webhooks.check_url(url)


@pytest.mark.parametrize("url", [
    "https://user:pass@hook.example/x", "https://hook.example/a b", "https://hook.example/\x00",
    "https://hook.example:99999/x", "https:///x", "https://" + "a" * 500 + ".example/",
    "https://localhost/x", "https://api.localhost/x", "https://printer.local/x", "https://intranet/x",
])
def test_bad_urls(url):
    with pytest.raises(webhooks.WebhookError):
        webhooks.check_url(url)


@pytest.mark.parametrize("ip", [
    "127.0.0.1", "127.8.8.8", "::1",                       # loopback
    "10.0.0.1", "172.16.5.5", "192.168.1.1", "fd00::1",    # частные
    "169.254.169.254", "fd00:ec2::254", "fe80::1",         # metadata и link-local
    "100.64.0.1", "100.127.255.254",                       # CGNAT
    "0.0.0.0", "::",                                       # пустой адрес
    "224.0.0.1", "ff02::1",                                # multicast
    "240.0.0.1", "255.255.255.255",                        # зарезервированные
    "::ffff:10.0.0.1", "::ffff:127.0.0.1",                 # IPv4-mapped
    "2002:7f00:1::", "2002:a00:1::",                       # 6to4 с внутренним IPv4
    "64:ff9b::7f00:1", "64:ff9b::a00:1",                   # NAT64
    "::127.0.0.1",                                         # IPv4-compatible
    "2001:0::1",                                           # Teredo
    "fe80::1%eth0", "not-an-ip",
])
def test_internal_ips_blocked(ip):
    assert webhooks.ip_blocked(ip)
    if ":" not in ip or ip.startswith(("::ffff", "64:ff9b", "2002")):
        literal = f"[{ip}]" if ":" in ip else ip
        if ip != "not-an-ip" and "%" not in ip:
            with pytest.raises(webhooks.WebhookError):
                webhooks.check_url(f"https://{literal}/hook")


@pytest.mark.parametrize("ip", ["93.184.216.34", "1.1.1.1", "2606:4700:4700::1111", "::ffff:8.8.8.8"])
def test_public_ips_allowed(ip):
    assert not webhooks.ip_blocked(ip)


def test_good_url_passes():
    assert webhooks.check_url("  https://hooks.example.com:8443/sonar?x=1 ") == "https://hooks.example.com:8443/sonar?x=1"


# ---- DNS при соединении ----

def test_resolver_blocks_dns_to_private_ip():
    async def rebinding(host, port, family):
        return ["93.184.216.34", "10.0.0.5"]   # хоть один внутренний — отказ целиком

    res = asyncio.run(webhooks.send("https://rebind.example/hook", b"{}", {}, lookup=rebinding))
    assert not res.ok and res.status == 0 and "внутреннюю" in res.error


def test_resolver_returns_checked_addresses():
    r = webhooks.SafeResolver(public_dns)
    out = asyncio.run(r.resolve("hook.example", 443))
    assert [x["host"] for x in out] == ["93.184.216.34"] and out[0]["hostname"] == "hook.example"


def test_create_checks_dns(api):
    c, h, app = api

    async def private(host, port, family):
        return ["192.168.0.10"]

    app.state.webhooks.lookup = private
    r = c.post("/api/webhooks", json={"url": "https://home.example/hook", "events": ["track.started"]}, headers=h)
    assert r.status_code == 400 and "внутреннюю" in r.json()["error"]["message"]

    async def missing(host, port, family):
        raise OSError("nxdomain")

    app.state.webhooks.lookup = missing
    r = c.post("/api/webhooks", json={"url": "https://nope.example/hook", "events": ["track.started"]}, headers=h)
    assert r.status_code == 400


# ---- настоящий HTTP: редиректы, предел ответа, таймаут, подпись ----

async def _serve(handler, monkeypatch, fn):
    """Локальный http-сервер на 127.0.0.1; адресные проверки здесь отключены — их проверяют тесты выше."""
    app = web.Application()
    app.router.add_route("*", "/{tail:.*}", handler)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    monkeypatch.setattr(webhooks, "check_url", lambda u: u)
    monkeypatch.setattr(webhooks, "ip_blocked", lambda a: False)

    async def loopback(host, p, family):
        return ["127.0.0.1"]
    try:
        return await fn(f"http://hook.test:{port}", loopback)
    finally:
        await runner.cleanup()


def test_redirect_not_followed(monkeypatch):
    hits = []

    async def handler(req):
        hits.append(req.path)
        if req.path == "/hook":
            raise web.HTTPFound("/internal")
        return web.Response(text="ok")

    async def run(base, lookup):
        return await webhooks.send(base + "/hook", b"{}", {}, lookup=lookup)

    res = asyncio.run(_serve(handler, monkeypatch, run))
    assert res.status == 302 and not res.ok and hits == ["/hook"]


def test_response_read_capped(monkeypatch):
    async def handler(req):
        resp = web.StreamResponse()
        await resp.prepare(req)
        await resp.write(b"x" * 4096)
        await asyncio.sleep(5)   # дальше не шлёт: если бы читали всё — упёрлись бы в таймаут
        return resp

    async def run(base, lookup):
        t = time.monotonic()
        res = await webhooks.send(base + "/hook", b"{}", {}, lookup=lookup, timeout=3)
        return res, time.monotonic() - t

    res, took = asyncio.run(_serve(handler, monkeypatch, run))
    assert res.ok and took < 2


def test_timeout(monkeypatch):
    assert webhooks.TIMEOUT_S == 5

    async def handler(req):
        await asyncio.sleep(3)
        return web.Response(text="late")

    async def run(base, lookup):
        return await webhooks.send(base + "/hook", b"{}", {}, lookup=lookup, timeout=0.3)

    res = asyncio.run(_serve(handler, monkeypatch, run))
    assert res.status == 0 and "Не ответил" in res.error


def test_signature_and_headers(monkeypatch):
    got = {}

    async def handler(req):
        got["body"] = await req.read()
        got["headers"] = dict(req.headers)
        return web.Response(status=204)

    secret = "whsec_test"
    raw = webhooks.body("track.started", "mira", webhooks.track_json(CARD), at=1)

    async def run(base, lookup):
        return await webhooks.send(base + "/hook", raw, webhooks.headers("track.started", secret, raw), lookup=lookup)

    res = asyncio.run(_serve(handler, monkeypatch, run))
    assert res.ok and res.status == 204 and got["body"] == raw
    want = "sha256=" + hmac.new(secret.encode(), raw, hashlib.sha256).hexdigest()
    assert got["headers"]["X-Sonar-Signature"] == want
    assert got["headers"]["X-Sonar-Event"] == "track.started"
    assert got["headers"]["Content-Type"] == "application/json"
    assert json.loads(raw) == {"event": "track.started", "at": 1, "user": {"username": "mira"}, "track": {
        "ref": "ym:123", "title": "Star Shopping", "artist": "Lil Peep", "cover_url": CARD["cover_url"],
        "duration_ms": 142000, "url": "https://music.yandex.ru/track/123"}}


# ---- тело ----

def test_body_at_most_4kb():
    card = {**CARD, "title": "Т" * 5000, "artist": "А" * 5000, "cover_url": "https://x.example/" + "c" * 480}
    raw = webhooks.body("track.liked", "mira", webhooks.track_json(card))
    assert len(raw) <= webhooks.BODY_MAX


def test_body_drops_insecure_links():
    t = webhooks.track_json({**CARD, "ref": "sc:42", "cover_url": "http://i1.sndcdn.com/a.jpg", "url": "javascript:alert(1)"})
    assert t["cover_url"] is None and t["url"] is None


def test_discord_format():
    url = "https://discord.com/api/webhooks/1/abc"
    assert webhooks.is_discord(url) and not webhooks.is_discord("https://discord.com/channels/1")
    d = json.loads(webhooks.body("track.started", "mira", webhooks.track_json(CARD), discord=True))
    assert d["username"] == "Sonar"
    e = d["embeds"][0]
    assert e["title"] == "Star Shopping" and e["description"] == "Lil Peep"
    assert e["url"] == "https://music.yandex.ru/track/123" and e["thumbnail"]["url"] == CARD["cover_url"]
    assert "@mira" in e["footer"]["text"]
    t = json.loads(webhooks.body("test", "mira", None, discord=True))
    assert "content" in t and "embeds" not in t


# ---- API: секрет один раз, 3 на человека ----

def test_secret_shown_once(api):
    c, h, _ = api
    r = c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": ["track.started", "track.liked"]}, headers=h)
    assert r.status_code == 200
    made = r.json()
    assert made["secret"].startswith("whsec_") and made["events"] == ["track.started", "track.liked"]
    listed = c.get("/api/webhooks", headers=h).json()
    assert listed["items"][0]["id"] == made["id"] and "secret" not in listed["items"][0]
    stored = c.app.state.con.execute("SELECT secret_enc FROM webhooks").fetchone()["secret_enc"]
    assert made["secret"] not in stored


DISCORD = "https://discord.com/api/webhooks/123456789/SeCrEtToKeN-abcdefghijklmnop"


def test_url_encrypted_in_db_and_masked_in_api(api):
    c, h, _ = api
    made = c.post("/api/webhooks", json={"url": DISCORD, "events": ["track.liked"]}, headers=h).json()
    row = c.app.state.con.execute("SELECT url, url_enc FROM webhooks").fetchone()
    assert row["url"] == "" and "SeCrEtToKeN" not in row["url_enc"] and "discord.com" not in row["url_enc"]
    assert c.app.state.webhooks.fernet.decrypt(row["url_enc"].encode()).decode() == DISCORD
    listed = c.get("/api/webhooks", headers=h).json()["items"][0]
    for hook in (made, listed):   # ни создание, ни список полного адреса не отдают
        assert hook["url"] == "https://discord.com/.../mnop" and hook["discord"] is True
        assert "SeCrEtToKeN" not in json.dumps(hook)


def test_mask_url():
    assert webhooks.mask_url("https://hooks.example/a") == "https://hooks.example/..."   # короткий путь — без хвоста
    assert webhooks.mask_url("https://ha.example:8123/api/webhook/abcdefgh") == "https://ha.example:8123/.../efgh"
    assert webhooks.mask_url("https://x.example/hook?key=ZZZZ1234") == "https://x.example/.../1234"


def test_old_plain_url_encrypted_on_start(con):
    uid = _user(con)
    con.execute("INSERT INTO webhooks (id, user_id, url, secret_enc, events, enabled, fails, created_at)"
                " VALUES ('0123456789abcdef', ?, ?, 'x', 'track.liked', 1, 0, 0)", (uid, DISCORD))
    fernet = Fernet(Fernet.generate_key())
    hooks = webhooks.Webhooks(con, fernet)
    row = con.execute("SELECT url, url_enc FROM webhooks").fetchone()
    assert row["url"] == "" and "SeCrEtToKeN" not in row["url_enc"]
    assert fernet.decrypt(row["url_enc"].encode()).decode() == DISCORD
    assert hooks.get(uid, "0123456789abcdef")["url"] == "https://discord.com/.../mnop"
    assert hooks.encrypt_old_urls() == 0   # повторный запуск ничего не меняет
    assert webhooks.Webhooks(con, fernet).get(uid, "0123456789abcdef")["discord"] is True
    assert con.execute("SELECT url_enc FROM webhooks").fetchone()["url_enc"] == row["url_enc"]


def test_send_uses_full_url(con, monkeypatch):
    uid = _user(con)
    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()))
    hook, _ = hooks.create(uid, DISCORD, ["track.liked"])
    got = []

    async def ok(url, raw, hdrs, **kw):
        got.append((url, json.loads(raw)))
        return webhooks.Result(200, None)

    monkeypatch.setattr(webhooks, "send", ok)
    assert asyncio.run(hooks.test(uid, hook["id"])).ok
    assert got[0][0] == DISCORD and "content" in got[0][1]   # полный адрес, и тело — в формате Discord


def test_max_three(api):
    c, h, _ = api
    for i in range(3):
        assert c.post("/api/webhooks", json={"url": f"https://hooks.example/{i}", "events": ["track.liked"]},
                      headers=h).status_code == 200
    r = c.post("/api/webhooks", json={"url": "https://hooks.example/4", "events": ["track.liked"]}, headers=h)
    assert r.status_code == 409


def test_bad_events_and_url(api):
    c, h, _ = api
    assert c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": []}, headers=h).status_code == 400
    assert c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": ["user.deleted"]}, headers=h).status_code == 400
    assert c.post("/api/webhooks", json={"url": "http://hooks.example/a", "events": ["track.liked"]}, headers=h).status_code == 400
    assert c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": ["track.liked"]}).status_code == 401


def test_delete_only_own(api):
    c, h, _ = api
    hook = c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": ["track.liked"]}, headers=h).json()
    other = c.post("/api/auth/register", json={"login": "nika", "password": "secret-pass", "device": PC}).json()["session"]
    oh = {"Authorization": f"Bearer {other}"}
    assert c.delete(f"/api/webhooks/{hook['id']}", headers=oh).status_code == 404
    assert c.post(f"/api/webhooks/{hook['id']}/test", headers=oh).status_code == 404
    assert c.delete(f"/api/webhooks/{hook['id']}", headers=h).status_code == 204
    assert c.get("/api/webhooks", headers=h).json()["items"] == []


def test_test_endpoint_reenables(api, monkeypatch):
    c, h, _ = api
    hook = c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": ["track.liked"]}, headers=h).json()
    c.app.state.con.execute("UPDATE webhooks SET enabled = 0, fails = 20")
    seen = []

    async def ok(url, raw, hdrs, **kw):
        seen.append(json.loads(raw))
        return webhooks.Result(200, None)

    monkeypatch.setattr(webhooks, "send", ok)
    r = c.post(f"/api/webhooks/{hook['id']}/test", headers=h).json()
    assert r["ok"] and r["webhook"]["enabled"] and r["webhook"]["fails"] == 0
    assert seen[0]["event"] == "test" and "track" not in seen[0]


# ---- доставка: повторы и выключение ----

def _user(con):
    con.execute("INSERT INTO users (id, number, login, username, display_name, password_hash, created_at)"
                " VALUES ('u1', 1, 'mira', 'mira', 'Mira', 'x', 0)")
    return "u1"


def test_retries_1_10_60(con, monkeypatch):
    uid = _user(con)
    delays = []

    async def sleep(s):
        delays.append(s)

    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()), sleep=sleep)
    hook, _ = hooks.create(uid, "https://hooks.example/a", ["track.liked"])
    calls = []

    async def fail(url, raw, hdrs, **kw):
        calls.append(url)
        return webhooks.Result(500, "Ответ 500")

    monkeypatch.setattr(webhooks, "send", fail)
    res = asyncio.run(hooks.deliver(hook["id"], "track.liked", webhooks.track_json(CARD)))
    assert not res.ok and len(calls) == 4 and delays == [1, 10, 60]
    row = hooks.get(uid, hook["id"])
    assert row["fails"] == 1 and row["last_status"] == 500 and row["enabled"]


def test_retry_succeeds_resets_fails(con, monkeypatch):
    uid = _user(con)

    async def sleep(s):
        return None

    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()), sleep=sleep)
    hook, _ = hooks.create(uid, "https://hooks.example/a", ["track.liked"])
    con.execute("UPDATE webhooks SET fails = 7")
    answers = iter([webhooks.Result(0, "Не ответил"), webhooks.Result(200, None)])

    async def flaky(url, raw, hdrs, **kw):
        return next(answers)

    monkeypatch.setattr(webhooks, "send", flaky)
    assert asyncio.run(hooks.deliver(hook["id"], "track.liked", webhooks.track_json(CARD))).ok
    assert hooks.get(uid, hook["id"])["fails"] == 0


def test_twenty_failures_disable(con, monkeypatch):
    uid = _user(con)

    async def sleep(s):
        return None

    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()), sleep=sleep)
    hook, _ = hooks.create(uid, "https://hooks.example/a", ["track.liked"])
    con.execute("UPDATE webhooks SET fails = ?", (webhooks.FAILS_OFF - 1,))

    async def fail(url, raw, hdrs, **kw):
        return webhooks.Result(0, "Не соединился")

    monkeypatch.setattr(webhooks, "send", fail)
    asyncio.run(hooks.deliver(hook["id"], "track.liked", webhooks.track_json(CARD)))
    row = hooks.get(uid, hook["id"])
    assert row["fails"] == webhooks.FAILS_OFF and not row["enabled"]
    # выключенному больше не шлём
    assert hooks.emit(uid, "track.liked", CARD) == 0


def test_retries_stop_when_deleted(con, monkeypatch):
    uid = _user(con)
    hooks = None
    calls = []

    async def sleep(s):
        hooks.delete(uid, hook["id"])

    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()), sleep=sleep)
    hook, _ = hooks.create(uid, "https://hooks.example/a", ["track.liked"])

    async def fail(url, raw, hdrs, **kw):
        calls.append(1)
        return webhooks.Result(500, "Ответ 500")

    monkeypatch.setattr(webhooks, "send", fail)
    asyncio.run(hooks.deliver(hook["id"], "track.liked", webhooks.track_json(CARD)))
    assert calls == [1]


def test_emit_filters_events_and_runs_in_background(con, monkeypatch):
    uid = _user(con)
    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()))
    a, _ = hooks.create(uid, "https://hooks.example/a", ["track.liked"])
    hooks.create(uid, "https://hooks.example/b", ["track.started"])
    got = []

    async def ok(url, raw, hdrs, **kw):
        got.append((url, hdrs["X-Sonar-Event"]))
        return webhooks.Result(200, None)

    monkeypatch.setattr(webhooks, "send", ok)

    async def run():
        assert hooks.emit(uid, "track.liked", CARD) == 1
        assert hooks.emit(uid, "track.liked", {"title": "без ref"}) == 0
        await asyncio.gather(*hooks.pending)

    asyncio.run(run())
    assert got == [("https://hooks.example/a", "track.liked")]
    assert hooks.emit(uid, "track.liked", CARD) == 0   # без цикла событий — тихо ничего


# ---- события из синка и плеера ----

def test_like_and_player_emit(api):
    c, h, app = api
    events = []
    app.state.webhooks.emit = lambda uid, ev, card: events.append((ev, card["ref"]))
    track = {k: v for k, v in CARD.items() if k != "ref"}   # клиенты кладут ref в ключ лайка, не в карточку
    like = {"type": "like", "key": "ym:123", "value": {"kind": "track", "added_at": now_ms(), "track": track},
            "client_ts": 1}
    assert c.post("/api/sync/push", json={"ops": [{**like, "op_id": "o1"}]}, headers=h).status_code == 200
    # повтор того же лайка — не событие; снятие и новый лайк — событие
    c.post("/api/sync/push", json={"ops": [{**like, "op_id": "o2", "client_ts": 2}]}, headers=h)
    c.post("/api/sync/push", json={"ops": [{**like, "op_id": "o3", "value": None, "client_ts": 3}]}, headers=h)
    c.post("/api/sync/push", json={"ops": [{**like, "op_id": "o4", "client_ts": 4}]}, headers=h)
    assert events == [("track.liked", "ym:123"), ("track.liked", "ym:123")]

    events.clear()
    # как шлют ПК (now_push.rs) и iPhone (NowPush): ref — в корне, в карточке его нет
    state = {"is_playing": True, "ref": "ym:123", "position_ms": 0, "track": track}
    for body in (state, {**state, "position_ms": 30000}, {**state, "is_playing": False},
                 state, {**state, "is_playing": False, "ref": "ym:9"},
                 {**state, "ref": "ym:9"}):
        assert c.put("/api/player/state", json=body, headers=h).status_code == 204
    assert events == [("track.started", "ym:123"), ("track.started", "ym:9")]


def test_old_likes_from_first_push_are_not_events(api):
    """Новое устройство при первом синке шлёт всю историю Любимых — это не «только что лайкнул»."""
    c, h, app = api
    events = []
    app.state.webhooks.emit = lambda uid, ev, card: events.append(card["ref"])
    old = [{"type": "like", "key": f"ym:{i}", "op_id": f"o{i}", "client_ts": 1,
            "value": {"kind": "track", "added_at": 1_600_000_000_000, "track": {"title": f"T{i}"}}} for i in range(30)]
    assert c.post("/api/sync/push", json={"ops": old}, headers=h).status_code == 200
    assert events == []
    fresh = [{**o, "key": f"ym:n{i}", "op_id": f"n{i}", "value": {**o["value"], "added_at": now_ms()}}
             for i, o in enumerate(old)]
    c.post("/api/sync/push", json={"ops": fresh}, headers=h)
    assert len(events) == sync.LIKES_PER_PUSH


def test_started_tracked_per_device(con):
    """Два устройства играют разное и шлют «жив» по очереди — событие только на смену трека на устройстве."""
    uid = _user(con)
    st = lambda ref: {"is_playing": True, "ref": ref, "position_ms": 0, "track": {"title": "T"}}  # noqa: E731
    got = [sync.put_player_state(con, uid, dev, st(ref)) for dev, ref in
           [("pc", "ym:1"), ("ios", "ym:2"), ("pc", "ym:1"), ("ios", "ym:2"), ("pc", "ym:3")]]
    assert [g and g["ref"] for g in got] == ["ym:1", "ym:2", None, None, "ym:3"]


# ---- очередь, «Проверить», числовые хосты, сжатый ответ ----

def test_per_hook_queue_cap(con, monkeypatch):
    uid = _user(con)
    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()))
    hooks.create(uid, "https://hooks.example/a", ["track.liked"])
    gate = asyncio.Event()

    async def slow(url, raw, hdrs, **kw):
        await gate.wait()
        return webhooks.Result(200, None)

    monkeypatch.setattr(webhooks, "send", slow)

    async def run():
        n = [hooks.emit(uid, "track.liked", CARD) for _ in range(20)]
        gate.set()
        await asyncio.gather(*hooks.pending)
        return n

    assert sum(asyncio.run(run())) == webhooks.MAX_PENDING_PER_HOOK
    assert hooks.per_hook == {}


def test_stale_started_retries_dropped(con, monkeypatch):
    uid = _user(con)
    hooks = None
    calls = []

    async def sleep(s):
        hooks.emit(uid, "track.started", {**CARD, "ref": "ym:999"})   # пока ждали повтор — заиграл другой трек

    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()), sleep=sleep)
    hook, _ = hooks.create(uid, "https://hooks.example/a", ["track.started"])

    async def fail(url, raw, hdrs, **kw):
        calls.append(json.loads(raw)["track"]["ref"])
        return webhooks.Result(500, "Ответ 500")

    monkeypatch.setattr(webhooks, "send", fail)

    async def run():
        hooks.started_seq[hook["id"]] = 1
        await hooks.deliver(hook["id"], "track.started", webhooks.track_json(CARD), seq=1)
        for t in list(hooks.pending):
            t.cancel()

    asyncio.run(run())
    assert calls == ["ym:123"]   # старый трек не повторяли


def test_test_button_rate_limited(api, monkeypatch):
    c, h, app = api

    async def ok(url, raw, hdrs, **kw):
        return webhooks.Result(200, None)

    monkeypatch.setattr(webhooks, "send", ok)
    hook = c.post("/api/webhooks", json={"url": "https://hooks.example/a", "events": ["track.liked"]}, headers=h).json()
    assert c.post(f"/api/webhooks/{hook['id']}/test", headers=h).status_code == 200
    r = c.post(f"/api/webhooks/{hook['id']}/test", headers=h)
    assert r.status_code == 429 and r.json()["error"]["code"] == "too_many"


def test_test_button_per_user_limit(con, monkeypatch):
    uid = _user(con)
    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()))

    async def ok(url, raw, hdrs, **kw):
        return webhooks.Result(200, None)

    monkeypatch.setattr(webhooks, "send", ok)
    ids = [hooks.create(uid, f"https://hooks.example/{i}", ["track.liked"])[0]["id"] for i in range(3)]
    clock = [1000.0]
    monkeypatch.setattr(webhooks.time, "monotonic", lambda: clock[0])
    for i in range(webhooks.TEST_PER_MIN):   # три вебхука по кругу: пауза на каждый соблюдена
        asyncio.run(hooks.test(uid, ids[i % 3]))
        clock[0] += 4
    with pytest.raises(webhooks.TooSoon):
        asyncio.run(hooks.test(uid, ids[0]))
    clock[0] += 60
    assert asyncio.run(hooks.test(uid, ids[0])).ok


@pytest.mark.parametrize("url", ["https://127.1/x", "https://2130706433/x", "https://0x7f.0.0.1/x",
                                 "https://0177.0.0.1/x", "https://10.1/x"])
def test_numeric_hosts_refused(url):
    with pytest.raises(webhooks.WebhookError):
        webhooks.check_url(url)


def test_compressed_answer_not_inflated(monkeypatch):
    import gzip
    bomb = gzip.compress(b"\0" * 5_000_000)
    got = {}

    async def handler(req):
        got["ae"] = req.headers.get("Accept-Encoding")
        return web.Response(body=bomb, headers={"Content-Encoding": "gzip"})

    async def run(base, lookup):
        return await webhooks.send(base + "/hook", b"{}", webhooks.headers("test", "s", b"{}"), lookup=lookup)

    res = asyncio.run(_serve(handler, monkeypatch, run))
    assert res.ok and got["ae"] == "identity"


def test_unreadable_url_masked_and_skipped(con, caplog):
    """Сменился ключ Fernet: список и `get` не падают (заглушка, discord False), доставка — пропуск с записью в журнал."""
    uid = _user(con)
    old = webhooks.Webhooks(con, Fernet(Fernet.generate_key()))
    hook, _ = old.create(uid, DISCORD, ["track.liked"])
    hooks = webhooks.Webhooks(con, Fernet(Fernet.generate_key()))   # другой ключ
    listed = hooks.list(uid)[0]
    assert listed["url"] == webhooks.UNREADABLE_MASK and listed["discord"] is False
    assert hooks.get(uid, hook["id"])["url"] == webhooks.UNREADABLE_MASK
    sent = []

    async def never(*a, **kw):
        sent.append(a)
        return webhooks.Result(200, None)

    async def sleep(_):
        sent.append("sleep")

    hooks.sleep = sleep
    import sonar.webhooks as wh
    orig, wh.send = wh.send, never
    try:
        with caplog.at_level("WARNING", logger="sonar.webhooks"):
            res = asyncio.run(hooks.deliver(hook["id"], "track.liked", {"ref": "ym:1", "title": "t"}))
            tested = asyncio.run(hooks.test(uid, hook["id"]))
    finally:
        wh.send = orig
    assert sent == [] and not res.ok and not tested.ok   # ни отправки, ни повторов
    assert "не расшифровать" in caplog.text
    row = con.execute("SELECT fails, enabled FROM webhooks").fetchone()
    assert row["fails"] == 0 and row["enabled"] == 1   # доставка не засчитана как неудача


def test_temp_fernet_key_leaves_plain_urls(con, tmp_path):
    """Ключ не из настроек (временный): открытые адреса не шифруем, но отправка по ним работает."""
    uid = _user(con)
    con.execute("INSERT INTO webhooks (id, user_id, url, secret_enc, events, enabled, fails, created_at)"
                " VALUES ('0123456789abcdef', ?, ?, 'x', 'track.liked', 1, 0, 0)", (uid, DISCORD))
    data = tmp_path / "data"
    data.mkdir()
    app = create_app(con, Settings(data_dir=data))
    row = con.execute("SELECT url, url_enc FROM webhooks").fetchone()
    assert row["url"] == DISCORD and row["url_enc"] is None
    assert app.state.webhooks.get(uid, "0123456789abcdef")["url"] == "https://discord.com/.../mnop"
    key = Fernet.generate_key().decode()   # ключ из настроек — миграция идёт
    create_app(con, Settings(data_dir=data, fernet_key=key))
    row = con.execute("SELECT url, url_enc FROM webhooks").fetchone()
    assert row["url"] == "" and row["url_enc"]
