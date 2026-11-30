"""Коррекция наушников AutoEq (PACK_2 §2): указатель из results/README.md, разбор ParametricEQ.txt на настоящих файлах,
поиск, кэш на диске и API без входа. Сеть — подменённый `fetch`."""
import asyncio
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from sonar import autoeq
from sonar.api import eq as api_eq
from sonar.config import Settings
from sonar.web import create_app

FIX = Path(__file__).resolve().parent / "fixtures" / "autoeq"
INDEX = (FIX / "README.md").read_text("utf-8")
HD650 = (FIX / "oratory1990 Sennheiser HD 650 ParametricEQ.txt").read_text("utf-8")
SA02 = (FIX / "crinacle 1Custom SA02 ParametricEQ.txt").read_text("utf-8")
PISTON = (FIX / "Rtings 1MORE Piston Classic ParametricEQ.txt").read_text("utf-8")


def test_index_from_recommended_list():
    index = autoeq.parse_index(INDEX)
    by_name = {h["name"]: h for h in index}
    hd = by_name["Sennheiser HD 650"]
    assert hd == {"id": autoeq.headphone_id("oratory1990/over-ear/Sennheiser HD 650"), "name": "Sennheiser HD 650",
                  "source": "oratory1990", "form": "over-ear", "path": "oratory1990/over-ear/Sennheiser HD 650"}
    assert by_name["1Custom SA02"]["form"] == "in-ear" and by_name["1Custom SA02"]["source"] == "crinacle"
    assert by_name["AfterShokz Aeropex"]["form"] == "earbud"
    # скобки и «+» в имени не ломают разбор ссылки
    pro = by_name["Apple AirPods Pro 2 (51dB + ANC)"]
    assert pro["path"] == "crinacle/711 in-ear/Apple AirPods Pro 2 (51dB + ANC)"
    assert all(len(h["id"]) == 12 for h in index)
    assert len({h["id"] for h in index}) == len(index)
    assert len(index) == sum(1 for line in INDEX.splitlines() if line.startswith("- ["))


def test_index_skips_junk():
    md = "# Title\n- [Bad](https://example.com)\n- [Deep](./a/b/c/d)\n- [Up](./../x/y)\n- [Ok](./src/over-ear/Ok)\n"
    assert [h["name"] for h in autoeq.parse_index(md)] == ["Ok"]


def test_parse_real_files():
    hd = autoeq.parse_parametric(HD650)
    assert hd["preamp_db"] == -6.1
    assert hd["filters"][0] == {"type": "LSC", "fc": 105.0, "q": 0.7, "gain_db": 6.4}
    assert hd["filters"][5] == {"type": "HSC", "fc": 10000.0, "q": 0.7, "gain_db": -2.1}
    assert len(hd["filters"]) == 10 and {f["type"] for f in hd["filters"]} == {"PK", "LSC", "HSC"}
    assert autoeq.parse_parametric(SA02)["filters"][2] == {"type": "PK", "fc": 9140.0, "q": 3.46, "gain_db": 5.6}
    piston = autoeq.parse_parametric(PISTON)
    assert piston["preamp_db"] == -6.5 and piston["filters"][1]["gain_db"] == -12.5


def test_parse_skips_off_and_rejects_junk():
    text = "Preamp: -3 dB\nFilter 1: OFF PK Fc 100 Hz Gain 3 dB Q 1\nFilter 2: ON PK Fc 1000 Hz Gain 0.0 dB Q 1\n" \
           "Filter 3: ON PK Fc 2000 Hz Gain -2 dB Q 1.5\nFilter 4: ON XX Fc 100 Hz Gain 3 dB Q 1\n"
    assert autoeq.parse_parametric(text) == {"preamp_db": -3.0, "filters": [{"type": "PK", "fc": 2000.0, "q": 1.5, "gain_db": -2.0}]}
    with pytest.raises(autoeq.EqError):
        autoeq.parse_parametric("<html>404</html>")
    with pytest.raises(autoeq.EqError):
        autoeq.parse_parametric("Filter 1: ON PK Fc 5 Hz Gain 3 dB Q 1")
    with pytest.raises(autoeq.EqError):
        autoeq.parse_parametric("Preamp: -90 dB\nFilter 1: ON PK Fc 100 Hz Gain 3 dB Q 1")


def test_search_words_case_and_order():
    index = autoeq.parse_index(INDEX)
    names = [h["name"] for h in autoeq.search(index, "sennheiser hd 6")]
    assert names == ["Sennheiser HD 600", "Sennheiser HD 650"]
    assert [h["name"] for h in autoeq.search(index, "650 SENN")] == ["Sennheiser HD 650"]
    assert set(autoeq.search(index, "sony")[0]) == {"id", "name", "source", "form"}, "путь в репо наружу не отдаём"
    assert autoeq.search(index, "   ") == []
    assert len(autoeq.search(index * 40, "1more", limit=30)) == 30


def test_file_url_quotes_path():
    url = autoeq.file_url("crinacle/711 in-ear/Apple AirPods Pro 2 (51dB + ANC)")
    assert url == (autoeq.RAW + "crinacle/711%20in-ear/Apple%20AirPods%20Pro%202%20%2851dB%20%2B%20ANC%29/"
                   "Apple%20AirPods%20Pro%202%20%2851dB%20%2B%20ANC%29%20ParametricEQ.txt")


class FakeNet:
    def __init__(self):
        self.calls: list[str] = []
        self.fail = False

    async def __call__(self, url: str) -> str:
        self.calls.append(url)
        if self.fail:
            raise autoeq.EqError("GitHub не ответил")
        if url == autoeq.INDEX_URL:
            return INDEX
        if url == autoeq.file_url("oratory1990/over-ear/Sennheiser HD 650"):
            return HD650
        raise autoeq.EqError("В AutoEq нет такого файла")


def test_profile_cached_on_disk_and_index_daily(tmp_path):
    net = FakeNet()
    now = [1_000_000.0]
    eq = autoeq.AutoEq(tmp_path, fetch=net, clock=lambda: now[0])
    hid = autoeq.headphone_id("oratory1990/over-ear/Sennheiser HD 650")

    async def run():
        got = await eq.profile(hid)
        assert got["name"] == "Sennheiser HD 650" and got["source"] == "oratory1990" and got["preamp_db"] == -6.1
        again = await eq.profile(hid)
        assert again == got
        assert await eq.profile("0" * 12) is None
        assert await eq.profile("../etc") is None
    asyncio.run(run())
    assert net.calls.count(autoeq.INDEX_URL) == 1
    assert sum(1 for c in net.calls if c.endswith("ParametricEQ.txt")) == 1, "второй раз — из кэша"
    assert json.loads((tmp_path / "autoeq" / "index.json").read_text())["at"] == now[0]

    # новый процесс: указатель с диска, сеть не нужна, пока не прошли сутки
    net2 = FakeNet()
    eq2 = autoeq.AutoEq(tmp_path, fetch=net2, clock=lambda: now[0] + 3600)
    assert asyncio.run(eq2.search("hd 650"))[0]["id"] == hid
    assert net2.calls == []

    async def stale():
        eq3 = autoeq.AutoEq(tmp_path, fetch=net2, clock=lambda: now[0] + autoeq.REFRESH_S + 1)
        first = await eq3.search("hd 650")
        await eq3._refreshing
        return first
    assert asyncio.run(stale())[0]["id"] == hid, "устаревший указатель отвечает сразу, обновляется фоном"
    assert net2.calls == [autoeq.INDEX_URL]


def test_cache_stays_under_limit(tmp_path, monkeypatch):
    monkeypatch.setattr(autoeq, "CACHE_MAX", 900)
    eq = autoeq.AutoEq(tmp_path, fetch=FakeNet())
    eq.cache.mkdir(parents=True)
    for i in range(5):
        (eq.cache / f"{i:012x}.json").write_text("x" * 300)
    eq._prune()
    assert sum(f.stat().st_size for f in eq.cache.glob("*.json")) <= 900


def test_upstream_down_without_index(tmp_path):
    net = FakeNet()
    net.fail = True
    eq = autoeq.AutoEq(tmp_path, fetch=net)
    with pytest.raises(autoeq.EqError):
        asyncio.run(eq.search("hd"))


def test_upstream_down_pauses_retries(tmp_path):
    net = FakeNet()
    net.fail = True
    now = [1_000_000.0]
    eq = autoeq.AutoEq(tmp_path, fetch=net, clock=lambda: now[0])
    for _ in range(3):
        with pytest.raises(autoeq.EqError):
            asyncio.run(eq.search("hd"))
    assert net.calls.count(autoeq.INDEX_URL) == 1, "после сбоя GitHub не дёргаем на каждом запросе"
    now[0] += autoeq.RETRY_S + 1
    net.fail = False
    assert asyncio.run(eq.search("hd 650"))


def test_parallel_first_requests_fetch_index_once(tmp_path):
    net = FakeNet()
    eq = autoeq.AutoEq(tmp_path, fetch=net)

    async def run():
        await asyncio.gather(*(eq.search("hd 650") for _ in range(5)))
    asyncio.run(run())
    assert net.calls.count(autoeq.INDEX_URL) == 1


def test_read_limited_reads_whole_body_in_chunks():
    class Stream:
        def __init__(self, parts):
            self.parts = parts

        async def iter_chunked(self, _n):
            for part in self.parts:
                yield part
    parts = [b"x" * 70_000, b"y" * 70_000, b"z" * 10]
    assert len(asyncio.run(autoeq.read_limited(Stream(parts), 200_000))) == 140_010, "не только первый буфер"
    with pytest.raises(autoeq.EqError):
        asyncio.run(autoeq.read_limited(Stream(parts), 100_000))


@pytest.fixture
def client(tmp_path, monkeypatch):
    app = create_app(__import__("sonar.db", fromlist=["connect"]).connect(":memory:"), Settings(data_dir=tmp_path))
    net = FakeNet()
    app.state.autoeq = autoeq.AutoEq(tmp_path, fetch=net)
    monkeypatch.setattr(api_eq, "_profile_limit", api_eq.Limiter(limit=3, window_s=60))
    return TestClient(app, base_url="http://testserver"), net


def test_api_search_and_profile_without_login(client):
    c, net = client
    r = c.get("/api/eq/headphones", params={"q": "hd 650"})
    assert r.status_code == 200
    items = r.json()["items"]
    assert items[0]["name"] == "Sennheiser HD 650" and "path" not in items[0]
    p = c.get(f"/api/eq/headphones/{items[0]['id']}")
    assert p.status_code == 200
    body = p.json()
    assert body["preamp_db"] == -6.1 and body["filters"][0]["type"] == "LSC"
    assert "max-age=86400" in p.headers["cache-control"]
    assert c.get("/api/eq/headphones/" + "0" * 12).status_code == 404
    assert c.get("/api/eq/headphones", params={"q": "x" * 200}).status_code == 400
    assert c.get("/api/eq/headphones/" + "f" * 12).status_code == 404
    assert c.get("/api/eq/headphones/" + "f" * 12).status_code == 429, "строже на коррекции: 3 в минуту в тесте"


def test_api_upstream_errors(client):
    c, net = client
    net.fail = True
    r = c.get("/api/eq/headphones", params={"q": "hd"})
    assert r.status_code == 503 and r.json()["error"]["code"] == "eq_unavailable"
    net.fail = False
    c.app.state.autoeq._failed_at = 0.0  # пауза после сбоя (RETRY_S) — проверена отдельно
    sony = c.get("/api/eq/headphones", params={"q": "sony"}).json()["items"][0]
    r = c.get(f"/api/eq/headphones/{sony['id']}")
    assert r.status_code == 502 and r.json()["error"]["code"] == "eq_upstream"
