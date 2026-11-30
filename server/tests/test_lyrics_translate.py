"""Перевод текстов (PACK_2 §3): план строк, разбор ответа модели, кэш по тексту, лимит в сутки, цепочка моделей, API."""
import asyncio
import json

import pytest
from fastapi.testclient import TestClient

from sonar import llm, lyrics_translate as lt
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
SONG = ["[Chorus]", "Hello darkness, my old friend", "", "東京の夜", "Привет, как дела", "사랑해"]


def fake_chat(calls):
    async def chat(messages):
        calls.append(messages)
        nums = [line.split(". ", 1) for line in messages[1]["content"].splitlines()]
        return "вот: " + json.dumps({"lines": [{"n": int(n), "tr": f"перевод {t}", "translit": "tokyo no yoru" if "東京" in t else None}
                                               for n, t in nums]}, ensure_ascii=False)
    return chat


def test_scripts_and_plan():
    assert lt.script("東京の夜") == "cjk" and lt.script("사랑해") == "hangul" and lt.script("مرحبا") == "arabic"
    assert lt.script("Привет") == "cyrillic" and lt.script("Hi!") == "latin" and lt.script("123 …") == ""
    assert lt.is_russian("Привет") and not lt.is_russian("Привіт, як справи")
    assert lt.plan(SONG, "ru") == [1, 3, 5], "заголовок, пустая и русская строка не уходят"
    assert lt.plan(SONG, "en") == [1, 3, 4, 5]
    assert lt.wants_translit("Привет", "en") and not lt.wants_translit("Привет", "uk") and not lt.wants_translit("Hi", "ru")


def test_parse_reply_tolerates_junk():
    got = lt.parse_reply('```json\n{"lines":[{"n":2,"tr":" b ","translit":""},{"n":9,"tr":"x"},{"n":"1","tr":"a"}]}\n```', 2)
    assert got == [{"tr": "a", "translit": None}, {"tr": "b", "translit": None}]
    assert lt.parse_reply('{"1": {"tr": "a"}, "2": "b"}', 2) == [{"tr": "a", "translit": None}, {"tr": "b", "translit": None}]
    assert lt.parse_reply("не JSON", 1) == [{"tr": "", "translit": None}]


def test_hash_ignores_case_and_spaces():
    assert lt.text_hash(["Hello  World "]) == lt.text_hash(["hello world"])
    assert lt.text_hash(["a"]) != lt.text_hash(["b"])


def test_translate_cache_limit_and_same(con):
    calls = []
    run = lambda lines, lang="ru", t=1_000_000.0: asyncio.run(lt.translate(con, "u1", lines, lang, chat=fake_chat(calls), now=lambda: t))
    r = run(SONG)
    assert [x["tr"] for x in r["lines"]] == ["", "перевод Hello darkness, my old friend", "", "перевод 東京の夜", "", "перевод 사랑해"]
    assert r["lines"][3]["translit"] == "tokyo no yoru" and r["lines"][1]["translit"] is None
    assert not r["same"] and not r["cached"] and len(calls) == 1
    again = run([x.upper() for x in SONG])
    assert again["cached"] and len(calls) == 1, "тот же текст (ремикс) — из кэша, без запроса"
    ru = run(["Привет", "Как дела"])
    assert ru["same"] and len(calls) == 1, "русский на русский — без запроса и без лимита"
    for i in range(lt.DAILY_NEW - 1):
        run([f"line {i}"])
    with pytest.raises(lt.TranslateLimit):
        run(["one more"])
    assert run(["one more"], t=1_000_000.0 + 86_400)["lines"][0]["tr"] == "перевод one more", "завтра — снова можно"
    with pytest.raises(lt.TranslateError):
        run(["x"], lang="fr")
    with pytest.raises(lt.TranslateError):
        run(["x" * 400])


def test_limit_holds_under_parallel_requests_and_refunds_failures(con, monkeypatch):
    monkeypatch.setattr(lt, "DAILY_NEW", 2)

    async def broken(messages):
        raise llm.LlmError("Groq лёг")
    with pytest.raises(llm.LlmError):
        asyncio.run(lt.translate(con, "u2", ["boom"], "ru", chat=broken, now=lambda: 1_000_000.0))
    assert lt.used_today(con, "u2", 1_000_000.0) == 0, "сбой Groq не съедает лимит"

    async def slow(messages):
        await asyncio.sleep(0)
        return await fake_chat([])(messages)

    async def burst():
        return await asyncio.gather(*(lt.translate(con, "u2", [f"line {i}"], "ru", chat=slow, now=lambda: 1_000_000.0)
                                      for i in range(5)), return_exceptions=True)
    results = asyncio.run(burst())
    assert sum(isinstance(r, dict) for r in results) == 2, "одновременные запросы не обходят лимит"
    assert sum(isinstance(r, lt.TranslateLimit) for r in results) == 3


def test_model_chain_skips_removed_models():
    seen = []

    async def post(url, headers, body):
        seen.append(body["model"])
        if body["model"] == llm.MODELS[0]:
            return 404, '{"error":{"code":"model_not_found"}}'
        return 200, json.dumps({"choices": [{"message": {"content": "{}"}}]})
    assert asyncio.run(llm.chat([{"role": "user", "content": "hi"}], post=post, api_key="k")) == "{}"
    assert seen == list(llm.MODELS[:2])
    with pytest.raises(llm.LlmOff):
        asyncio.run(llm.chat([], post=post, api_key=""))

    async def down(url, headers, body):
        return 500, ""
    with pytest.raises(llm.LlmError):
        asyncio.run(llm.chat([], post=down, api_key="k"))


@pytest.fixture
def api(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    app = create_app(con, Settings(data_dir=tmp_path))
    calls = []
    app.state.translate_chat = fake_chat(calls)
    c = TestClient(app, base_url="http://testserver")
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    return c, {"Authorization": f"Bearer {token}"}, calls


def test_api_translate(api, monkeypatch):
    c, h, calls = api
    body = {"ref": "sc:1", "lang": "en", "lines": ["Привет", "", "Как дела"]}
    monkeypatch.delenv("SONAR_GROQ_KEY", raising=False)
    off = c.post("/api/lyrics/translate", headers=h, json=body)
    assert off.status_code == 503 and off.json()["error"]["code"] == "translate_off"
    monkeypatch.setenv("SONAR_GROQ_KEY", "k")
    assert c.post("/api/lyrics/translate", json=body).status_code == 401
    r = c.post("/api/lyrics/translate", headers=h, json=body).json()
    assert [x["tr"] for x in r["lines"]] == ["перевод Привет", "", "перевод Как дела"]
    assert c.post("/api/lyrics/translate", headers=h, json={**body, "lang": "xx"}).status_code == 400
    assert c.post("/api/lyrics/translate", headers=h, json={"lang": "en", "lines": "текст"}).status_code == 400
