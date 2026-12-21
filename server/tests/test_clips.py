"""Поиск клипов (SONAR_1_2_0 §3, API.md «Клипы»): YouTube только через подставной `get`, без сети."""
import asyncio
import json

import pytest
from fastapi.testclient import TestClient

from sonar import clips, feature_flags
from sonar.api import auth as api_auth
from sonar.api import clips as api_clips
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
BODY = {"title": "NAME (feat. OBLADAET)", "artists": ["ICEGERGERT", "OBLADAET"], "duration_ms": 164000}


def video(vid, title="OBLADAET, ICEGERGERT — NAME", *, embeddable=True, privacy="public", duration="PT2M50S",
          live="none", category="10"):
    return {"id": vid, "snippet": {"title": title, "channelTitle": "ICEGERGERT", "categoryId": category,
                                   "liveBroadcastContent": live},
            "status": {"embeddable": embeddable, "privacyStatus": privacy, "uploadStatus": "processed"},
            "contentDetails": {"duration": duration}}


class FakeYouTube:
    def __init__(self, videos, *, search_status=200, search_body=None):
        self.videos, self.calls = videos, []
        self.search_status, self.search_body = search_status, search_body

    async def __call__(self, url, params):
        self.calls.append((url, dict(params)))
        if url == clips.SEARCH_URL:
            if self.search_status != 200:
                return self.search_status, json.dumps(self.search_body or {})
            return 200, json.dumps({"items": [{"id": {"kind": "youtube#video", "videoId": v["id"]}} for v in self.videos]})
        ids = params["id"].split(",")
        return 200, json.dumps({"items": [v for v in self.videos if v["id"] in ids]})


@pytest.fixture
def api(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    monkeypatch.setenv("SONAR_YOUTUBE_API_KEY", "test-key")
    app = create_app(con, Settings(data_dir=tmp_path))
    c = TestClient(app, base_url="http://testserver")
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    return c, app, {"Authorization": f"Bearer {token}"}


def test_no_key_is_honest_unconfigured(api, monkeypatch):
    c, app, h = api
    yt = app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    monkeypatch.delenv("SONAR_YOUTUBE_API_KEY")
    r = c.post("/api/clips/search", headers=h, json=BODY)
    assert r.status_code == 503 and r.json()["error"]["code"] == "clip_search_unconfigured"
    assert yt.calls == []


def test_auth_required(api):
    c, app, _ = api
    yt = app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    assert c.post("/api/clips/search", json=BODY).status_code == 401
    assert yt.calls == []



def test_clips_flag_blocks_only_windows_before_search_or_cache(api, con, monkeypatch):
    c, app, windows = api
    yt = app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    clock = 1_800_000_000_000
    monkeypatch.setattr(api_clips, "now_ms", lambda: clock)
    feature_flags.set_flag(con, "clips", ["windows"], clock + 1_000, by="owner", reason="видео", now=clock)

    blocked = c.post("/api/clips/search", headers=windows, json=BODY)
    assert blocked.status_code == 403 and blocked.json()["error"]["code"] == "clip_search_disabled"
    assert yt.calls == [] and getattr(app.state, "clip_searcher", None) is None

    for platform in ("ios", "android"):
        login = c.post("/api/auth/register", json={"login": f"mobile_{platform}", "password": "secret-pass",
                      "device": {"id": f"tel-{platform}", "name": "Телефон", "platform": platform}})
        assert login.is_success, login.text
        mobile = {"Authorization": f"Bearer {login.json()['session']}"}
        reply = c.post("/api/clips/search", headers=mobile, json=BODY)
        assert reply.status_code == 200 and reply.json()["items"][0]["id"] == "abcdefghijk"
    assert len(yt.calls) == 2

    # Даже готовый кэш не выдаётся Windows до окончания срока. При until == now поиск возвращается.
    assert c.post("/api/clips/search", headers=windows, json=BODY).status_code == 403
    clock += 1_000
    restored = c.post("/api/clips/search", headers=windows, json=BODY)
    assert restored.status_code == 200 and restored.json()["cached"] is True
    assert len(yt.calls) == 2

def test_search_then_one_batch_and_cache(api):
    c, app, h = api
    yt = app.state.clip_get = FakeYouTube([video("abcdefghijk"), video("bbbbbbbbbbb", "NAME (lyric video)", duration="PT2M44S")])
    r = c.post("/api/clips/search", headers=h, json=BODY)
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["cached"] is False
    assert [i["id"] for i in data["items"]] == ["abcdefghijk", "bbbbbbbbbbb"]
    assert data["items"][0] == {"id": "abcdefghijk", "title": "OBLADAET, ICEGERGERT — NAME", "channel": "ICEGERGERT",
                                "duration_s": 170, "category": "10", "embeddable": True, "syndicated": True}
    (s_url, s), (v_url, v) = yt.calls
    assert s_url == clips.SEARCH_URL and v_url == clips.VIDEOS_URL
    assert s["type"] == "video" and s["videoEmbeddable"] == "true" and s["videoSyndicated"] == "true"
    assert s["q"] == "ICEGERGERT OBLADAET NAME (feat. OBLADAET)" and int(s["maxResults"]) <= 10
    assert v["id"] == "abcdefghijk,bbbbbbbbbbb" and set(v["part"].split(",")) == {"contentDetails", "status", "snippet"}
    # тот же запрос с другим регистром и пробелами — из кэша, YouTube не трогаем
    again = c.post("/api/clips/search", headers=h, json={**BODY, "title": "  name (FEAT. obladaet) ", "artists": ["icegergert", "obladaet"]})
    assert again.json() == {**data, "cached": True}
    assert len(yt.calls) == 2


def test_not_embeddable_private_live_filtered(api):
    c, app, h = api
    app.state.clip_get = FakeYouTube([video("aaaaaaaaaaa", embeddable=False), video("bbbbbbbbbbb", privacy="unlisted"),
                                      video("ccccccccccc", live="live", duration="P0D"), video("ddddddddddd")])
    r = c.post("/api/clips/search", headers=h, json=BODY)
    assert [i["id"] for i in r.json()["items"]] == ["ddddddddddd"]


def test_empty_search_skips_videos_call(api):
    c, app, h = api
    yt = app.state.clip_get = FakeYouTube([])
    assert c.post("/api/clips/search", headers=h, json=BODY).json()["items"] == []
    assert len(yt.calls) == 1


@pytest.mark.parametrize("reason", ["quotaExceeded", "dailyLimitExceeded"])
def test_quota(api, reason):
    c, app, h = api
    app.state.clip_get = FakeYouTube([], search_status=403, search_body={"error": {"code": 403, "errors": [{"reason": reason}]}})
    r = c.post("/api/clips/search", headers=h, json=BODY)
    assert r.status_code == 503 and r.json()["error"]["code"] == "clip_search_quota"


def test_bad_key_and_outage(api):
    c, app, h = api
    app.state.clip_get = FakeYouTube([], search_status=400, search_body={"error": {"errors": [{"reason": "keyInvalid"}]}})
    assert c.post("/api/clips/search", headers=h, json=BODY).json()["error"]["code"] == "clip_search_unconfigured"
    app.state.clip_get = FakeYouTube([], search_status=503)
    r = c.post("/api/clips/search", headers=h, json={**BODY, "title": "Other"})
    assert r.status_code == 502 and r.json()["error"]["code"] == "clip_search_unavailable"

    async def down(url, params):
        raise clips.ClipSearchUnavailable("нет сети")
    app.state.clip_get = down
    assert c.post("/api/clips/search", headers=h, json={**BODY, "title": "Third"}).json()["error"]["code"] == "clip_search_unavailable"
    # ошибки не кэшируются: YouTube ожил — ищем снова
    app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    assert c.post("/api/clips/search", headers=h, json={**BODY, "title": "Third"}).json()["items"][0]["id"] == "abcdefghijk"


@pytest.mark.parametrize("body", [
    {}, {"title": ""}, {"title": "   "}, {"title": "x" * 201}, {"title": "a", "artists": ["b"] * 9},
    {"title": "a", "artists": ["b" * 101]}, {"title": "a", "duration_ms": -1}, {"title": "a", "artists": "b"},
    {"title": "a", "path": "C:/Music/a.mp3"}, {"title": "a", "lyrics": "la la"}, {"title": "a", "token": "x"},
    {"title": "a", "history": ["sc:1"]},
])
def test_validation(api, body):
    c, app, h = api
    yt = app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    r = c.post("/api/clips/search", headers=h, json=body)
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_request"
    assert yt.calls == []


def test_per_user_limit_counts_only_youtube_calls(api, monkeypatch):
    c, app, h = api
    monkeypatch.setattr(api_clips, "PER_MINUTE", 2)
    app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    for title in ("one", "two"):
        assert c.post("/api/clips/search", headers=h, json={**BODY, "title": title}).status_code == 200
    assert c.post("/api/clips/search", headers=h, json={**BODY, "title": "one"}).json()["cached"] is True
    r = c.post("/api/clips/search", headers=h, json={**BODY, "title": "three"})
    assert r.status_code == 429 and r.json()["error"]["code"] == "clip_search_limit"


def test_duration_and_query_helpers():
    assert clips.parse_duration("PT3M44S") == 224 and clips.parse_duration("PT1H2S") == 3602
    assert clips.parse_duration("P0D") is None and clips.parse_duration("garbage") is None and clips.parse_duration(None) is None
    assert clips.query_text("NAME", ["A", "a", " ", "B", "C", "D"]) == "A B C NAME"
    assert clips.cache_key("«Name» — X") == clips.cache_key("name - x")


def test_same_query_in_flight_shares_one_call():
    yt = FakeYouTube([video("abcdefghijk")])

    async def slow(url, params):
        await asyncio.sleep(0.01)
        return await yt(url, params)

    async def run():
        s = clips.Searcher()
        return await asyncio.gather(s.search("a b", api_key="k", get=slow), s.search("A  B", api_key="k", get=slow))
    a, b = asyncio.run(run())
    assert a == b and len(yt.calls) == 2


def test_cache_expires():
    now = [0.0]
    s = clips.Searcher(ttl=10, clock=lambda: now[0])
    yt = FakeYouTube([video("abcdefghijk")])
    asyncio.run(s.search("q", api_key="k", get=yt))
    now[0] = 5
    assert s.cached("Q") is not None
    now[0] = 11
    assert s.cached("q") is None


@pytest.mark.parametrize("search, videos", [
    ({"items": [{"id": "abcdefghijk"}]}, None),
    ({"items": "abc"}, None),
    ({"items": [5, None, {"id": {"videoId": "abcdefghijk"}}]}, {"items": [{"id": "abcdefghijk", "snippet": "x",
                                                                           "status": [], "contentDetails": 1}]}),
    ({"items": [{"id": {"videoId": "abcdefghijk"}}]}, {"items": {"id": "abcdefghijk"}}),
])
def test_malformed_youtube_answer_is_not_a_crash(search, videos):
    async def get(url, params):
        return 200, json.dumps(search if url == clips.SEARCH_URL else videos)
    assert asyncio.run(clips.fetch("q", api_key="k", get=get)) == []


def test_result_is_cached_even_if_every_waiter_left():
    yt = FakeYouTube([video("abcdefghijk")])

    async def run():
        s = clips.Searcher()
        started = asyncio.Event()
        resume = asyncio.Event()

        async def slow(url, params):
            started.set()
            await resume.wait()
            return await yt(url, params)

        waiter = asyncio.create_task(s.search("q", api_key="k", get=slow))
        await asyncio.wait_for(started.wait(), timeout=2)
        task = s.running[clips.cache_key("q")]
        stored = asyncio.Event()
        task.add_done_callback(lambda _: stored.set())
        waiter.cancel()
        with pytest.raises(asyncio.CancelledError):
            await waiter
        resume.set()
        await asyncio.wait_for(stored.wait(), timeout=2)
        return s.cached("q")
    assert asyncio.run(run())[0]["id"] == "abcdefghijk" and len(yt.calls) == 2


def test_joining_a_running_search_is_not_charged(api, monkeypatch):
    c, app, h = api
    api_clips._state(SimpleRequest(app))
    searcher = app.state.clip_searcher
    monkeypatch.setattr(searcher, "running_for", lambda text: True)
    monkeypatch.setattr(searcher, "search", _fixed_items)
    minute, day, everyone = app.state.clip_limits
    assert c.post("/api/clips/search", headers=h, json=BODY).status_code == 200
    assert not minute.hits and not day.hits and not everyone.hits


def test_server_wide_budget_and_quota_pause(api, monkeypatch):
    c, app, h = api
    monkeypatch.setattr(api_clips, "ALL_PER_DAY", 1)
    yt = app.state.clip_get = FakeYouTube([video("abcdefghijk")])
    assert c.post("/api/clips/search", headers=h, json={**BODY, "title": "one"}).status_code == 200
    r = c.post("/api/clips/search", headers=h, json={**BODY, "title": "two"})
    assert r.status_code == 503 and r.json()["error"]["code"] == "clip_search_quota" and len(yt.calls) == 2

    c2, app2, h2 = _fresh(c, app, h)
    quota = {"error": {"code": 403, "errors": [{"reason": "quotaExceeded"}]}}
    yt2 = app2.state.clip_get = FakeYouTube([], search_status=403, search_body=quota)
    assert c2.post("/api/clips/search", headers=h2, json={**BODY, "title": "a"}).json()["error"]["code"] == "clip_search_quota"
    assert c2.post("/api/clips/search", headers=h2, json={**BODY, "title": "b"}).json()["error"]["code"] == "clip_search_quota"
    assert len(yt2.calls) == 1   # после «квота кончилась» в YouTube до сброса не ходим


class SimpleRequest:
    def __init__(self, app):
        self.app = app


async def _fixed_items(text, *, api_key, get):
    return [{"id": "abcdefghijk"}]


def _fresh(c, app, h):
    del app.state.clip_searcher       # новое состояние лимитов на том же приложении
    return c, app, h
