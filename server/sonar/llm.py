"""Groq (OpenAI-совместимый чат) для сервера: перевод текстов (PACK_2 §3). Модели — цепочкой, как `chat_digest.MODELS`
селфбота: Groq снимает модели без предупреждения, на 404 / 400 (`model_not_found`, «decommissioned») берём следующую.
Список моделей — только здесь. Ключ — `SONAR_GROQ_KEY` в `.env` сервера; нет ключа — `LlmOff`."""
from __future__ import annotations

import json
import os
from typing import Awaitable, Callable

URL = "https://api.groq.com/openai/v1/chat/completions"
# та же цепочка, что живая у селфбота (`chat_digest.MODELS`, 2026-11-30): llama-3.x Groq уже снимал (404)
MODELS = ("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b")
TIMEOUT_S = 40

# (url, headers, body) → (HTTP-код, тело)
Post = Callable[[str, dict, dict], Awaitable[tuple[int, str]]]


class LlmOff(Exception):
    """Ключа нет — функция выключена."""


class LlmError(Exception):
    """Groq не ответил или ответил не то."""


def key() -> str:
    return os.getenv("SONAR_GROQ_KEY", "").strip()


async def http_post(url: str, headers: dict, body: dict) -> tuple[int, str]:
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S)) as s:
            async with s.post(url, headers=headers, json=body) as r:
                return r.status, await r.text()
    except (aiohttp.ClientError, TimeoutError):
        raise LlmError("Groq не ответил") from None


async def chat(messages: list[dict], *, temperature: float = 0.2, json_mode: bool = True,
               post: Post = http_post, api_key: str | None = None) -> str:
    """Текст ответа первой живой модели цепочки."""
    k = api_key if api_key is not None else key()
    if not k:
        raise LlmOff("SONAR_GROQ_KEY не задан")
    headers = {"Authorization": f"Bearer {k}", "Content-Type": "application/json"}
    last = "нет моделей"
    for model in MODELS:
        body = {"model": model, "messages": messages, "temperature": temperature}
        if json_mode:
            body["response_format"] = {"type": "json_object"}
        status, text = await post(URL, headers, body)
        if status in (400, 404):
            last = f"{model}: {status}"
            continue
        if status != 200:
            raise LlmError(f"Groq ответил {status}")
        try:
            return json.loads(text)["choices"][0]["message"]["content"] or ""
        except (ValueError, KeyError, IndexError, TypeError):
            raise LlmError("Groq прислал непонятное") from None
    raise LlmError(f"ни одна модель не ответила ({last})")
