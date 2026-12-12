"""Текст для страницы трека сайта (PACK_3 §4): свой текст «для всех» → Genius (порт ПК lyrics/genius.rs), кэш,
пауза при Cloudflare, API без входа. Сеть — подменённый `fetch`."""
import asyncio
import json

import pytest
from fastapi.testclient import TestClient

from sonar import lyrics, public_lyrics as pl
from sonar.api import public as api_public
from sonar.config import Settings
from sonar.db import connect
from sonar.web import create_app

SONG = "https://genius.com/Kizaru-dezhavyu-lyrics"
PAGE = ('<html><div data-lyrics-container="true"><div data-exclude-from-selection="true">12 Contributors'
        '<div>x</div></div>[Припев]<br/>Раз &amp; два<br><a href="#">Три</a></div><script>a<b</script></html>')


def hit(title, artist, url, names=None):
    return {"type": "song", "result": {"title": title, "url": url, "artist_names": names or artist,
                                       "primary_artist": {"name": artist}}}


def search(*hits):
    return json.dumps({"response": {"sections": [{"type": "song", "hits": list(hits)}]}})


class FakeNet:
    def __init__(self, hits=(), page=PAGE, cf=False):
        self.hits, self.page, self.cf = list(hits), page, cf
        self.calls: list[str] = []

    async def __call__(self, url, query):
        self.calls.append(url)
        if self.cf:
            return 403, "<script src=/cdn-cgi/challenge-platform/x>", True
        if url == pl.SEARCH_URL:
            return 200, search(*self.hits), False
        return 200, self.page, False


class Clock:
    def __init__(self):
        self.t = 1_000_000.0

    def __call__(self):
        return self.t


# ---- правила, как на ПК ----

def test_lyrics_from_html_skips_excluded_and_keeps_breaks():
    assert pl.lyrics_from_html(PAGE) == "\n[Припев]\nРаз & два\nТри"
    assert pl.strip_sections(pl.lyrics_from_html(PAGE)) == "\n\nРаз & два\nТри"
    assert pl.plain_of(pl.lyrics_from_html(PAGE)) == "Раз & два\nТри"


def test_keyword_title_strips_soundcloud_noise():
    assert pl.keyword_title("+ elox1m PAGER =( #2016") == ("elox1m PAGER", "PAGER", ["elox1m"])


def test_genius_queries_unique_in_order():
    assert pl.genius_queries("A", "Song", "Song", "Song") == ["A Song", "Song", "A"]


def test_similarity_and_norm():
    assert pl.similarity("gates", "gatesaltered") < pl.MIN_TITLE
    assert pl.norm("Дежавю!") == pl.norm("дежавю")
    assert pl.first_artist("Кизару feat. Big Baby Tape") == "Кизару"


def test_pick_needs_our_artist():
    hits = [hit("Дежавю", "Другой", "https://genius.com/u1"),
            hit("Дежавю (Remix)", "Кизару", "https://genius.com/u2", names="Кизару & X")]
    assert pl.pick(hits, ["Дежавю"], {pl.norm("Кизару")}) == "https://genius.com/u2"
    assert pl.pick(hits[:1], ["Дежавю"], {pl.norm("Кизару")}) is None


def test_pick_ignores_foreign_urls():
    hits = [hit("Дежавю", "Кизару", "http://169.254.169.254/latest"), hit("Дежавю", "Кизару", "https://evil.com/x")]
    assert pl.pick(hits, ["Дежавю"], {pl.norm("Кизару")}) is None


# ---- поиск, кэш, пауза ----

def find(finder, con, ref=None, a="Кизару", t="Дежавю"):
    return asyncio.run(finder.find(con, ref, a, t))


def test_own_text_for_all_wins_and_drops_timecodes(con):
    lyrics.set_override(con, "sc:1", "all", "[00:01.00]Раз\n[00:02.50]Два", "admin", "folzy")
    net = FakeNet()
    assert find(pl.PublicLyrics(net), con, ref="sc:1") == {"source": "sonar", "plain": "Раз\nДва"}
    assert net.calls == []


def test_public_text_has_no_word_timecodes(con):
    lyrics.set_override(con, "sc:2", "all", "[00:24.329]BU[00:24.329]SHI,[00:24.631] [00:00.000]а,[00:25.241] "
                        "[00:00.000]слу[00:25.943]шай,", "admin", "folzy")
    assert find(pl.PublicLyrics(FakeNet()), con, ref="sc:2") == {"source": "sonar", "plain": "BUSHI, а, слушай,"}


def test_personal_override_is_not_public(con):
    lyrics.set_override(con, "sc:1", "42", "Только моё", "admin", "folzy")
    net = FakeNet(hits=[hit("Дежавю", "Кизару", SONG)])
    assert find(pl.PublicLyrics(net), con, ref="sc:1")["source"] == "genius"


def test_genius_found_then_cached(con):
    net = FakeNet(hits=[hit("Дежавю", "Кизару", SONG)])
    finder = pl.PublicLyrics(net)
    assert find(finder, con) == {"source": "genius", "plain": "Раз & два\nТри"}
    assert net.calls == [pl.SEARCH_URL, SONG]
    assert find(pl.PublicLyrics(FakeNet()), con) == {"source": "genius", "plain": "Раз & два\nТри"}


def test_wrong_artist_is_a_miss_cached_for_a_day(con):
    clock = Clock()
    net = FakeNet(hits=[hit("Дежавю", "Другой", SONG)])
    finder = pl.PublicLyrics(net, clock=clock)
    assert find(finder, con) is None
    calls = len(net.calls)
    assert calls > 0 and SONG not in net.calls
    assert find(finder, con) is None and len(net.calls) == calls       # промах — из кэша
    clock.t += pl.MISS_TTL_MS / 1000 + 1
    assert find(finder, con) is None and len(net.calls) > calls        # сутки прошли — спрашиваем снова


def test_cloudflare_pauses_without_caching(con):
    clock = Clock()
    net = FakeNet(hits=[hit("Дежавю", "Кизару", SONG)], cf=True)
    finder = pl.PublicLyrics(net, clock=clock)
    assert find(finder, con) is None
    assert finder.paused_until == clock.t + pl.CF_PAUSE_S
    assert con.execute("SELECT COUNT(*) FROM public_lyrics_cache").fetchone()[0] == 0
    net.cf = False
    calls = len(net.calls)
    assert find(finder, con) is None and len(net.calls) == calls        # пауза — в Genius не ходим
    clock.t += pl.CF_PAUSE_S
    assert find(finder, con)["source"] == "genius"


def test_network_error_is_not_cached(con):
    async def broken(url, query):
        raise pl.GeniusError("нет сети")
    assert find(pl.PublicLyrics(broken), con) is None
    assert con.execute("SELECT COUNT(*) FROM public_lyrics_cache").fetchone()[0] == 0


def test_lock_timeout_gives_none(con, monkeypatch):
    monkeypatch.setattr(pl, "LOCK_WAIT_S", 0.01)
    finder = pl.PublicLyrics(FakeNet(hits=[hit("Дежавю", "Кизару", SONG)]))

    async def run():
        await finder.lock.acquire()
        return await finder.find(con, None, "Кизару", "Дежавю")
    assert asyncio.run(run()) is None


def test_search_budget_gives_none_without_caching(con, monkeypatch):
    monkeypatch.setattr(pl, "SEARCH_BUDGET_S", 0.01)

    async def slow(url, query):
        await asyncio.sleep(1)
        return 200, search(), False
    finder = pl.PublicLyrics(slow)
    assert find(finder, con) is None
    assert con.execute("SELECT COUNT(*) FROM public_lyrics_cache").fetchone()[0] == 0
    assert not finder.lock.locked()


def test_may_search_is_asked_only_on_cache_miss(con):
    net = FakeNet(hits=[hit("Дежавю", "Кизару", SONG)])
    finder = pl.PublicLyrics(net)
    asked = []

    def deny():
        asked.append(1)
        return False
    assert asyncio.run(finder.find(con, None, "Кизару", "Дежавю", may_search=deny)) is None
    assert net.calls == [] and asked == [1]
    assert find(finder, con)["source"] == "genius"
    assert asyncio.run(finder.find(con, None, "Кизару", "Дежавю", may_search=deny))["source"] == "genius"
    assert asked == [1]                                                   # из кэша — лимит не тратится


def test_cache_is_capped(con, monkeypatch):
    monkeypatch.setattr(pl, "CACHE_MAX_ROWS", 2)
    clock = Clock()
    finder = pl.PublicLyrics(FakeNet(), clock=clock)
    for i in range(3):
        clock.t += pl.PRUNE_EVERY_S
        finder._remember(con, f"a|t{i}", None)
    keys = [r[0] for r in con.execute("SELECT key FROM public_lyrics_cache ORDER BY at")]
    assert keys == ["a|t1", "a|t2"]


# ---- API ----

@pytest.fixture
def client(tmp_path, monkeypatch):
    app = create_app(connect(":memory:"), Settings(data_dir=tmp_path))
    net = FakeNet(hits=[hit("Дежавю", "Кизару", SONG)])
    app.state.public_lyrics = pl.PublicLyrics(net)
    monkeypatch.setattr(api_public, "_lyrics_limit", api_public.Limiter(limit=5, window_s=60))
    monkeypatch.setattr(api_public, "_genius_limit", api_public.Limiter(limit=2, window_s=60))
    return TestClient(app, base_url="http://testserver"), net


def test_api_found_missing_bad_and_limited(client):
    c, net = client
    r = c.get("/api/public/lyrics", params={"a": "Кизару", "t": "Дежавю", "ref": "sc:1"})
    assert r.status_code == 200
    assert r.json() == {"source": "genius", "plain": "Раз & два\nТри"}
    assert "max-age=3600" in r.headers["cache-control"]
    assert c.get("/api/public/lyrics", params={"a": "Кизару"}).status_code == 400
    assert c.get("/api/public/lyrics", params={"a": "x" * 201, "t": "y"}).status_code == 400
    net.hits = [hit("Дежавю", "Другой", SONG)]
    r = c.get("/api/public/lyrics", params={"a": "Другой артист", "t": "Песня"})
    assert r.status_code == 404 and r.json()["error"]["code"] == "not_found"
    assert c.get("/api/public/lyrics", params={"a": "Кизару", "t": "Дежавю"}).status_code == 200   # из кэша
    r = c.get("/api/public/lyrics", params={"a": "Кизару", "t": "Дежавю"})
    assert r.status_code == 429 and r.headers["retry-after"] == "60"


def test_api_limits_genius_trips_not_cache_hits(client):
    c, net = client
    for title in ("Дежавю", "Песня 1"):
        c.get("/api/public/lyrics", params={"a": "Кизару", "t": title})
    calls = len(net.calls)
    r = c.get("/api/public/lyrics", params={"a": "Кизару", "t": "Песня 2"})
    assert r.status_code == 404 and len(net.calls) == calls              # третий промах — в Genius не идём
    assert c.get("/api/public/lyrics", params={"a": "Кизару", "t": "Дежавю"}).status_code == 200   # кэш — можно
