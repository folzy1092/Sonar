"""One policy for the CI Bearer secret and startup diagnostics (no raw logging)."""
from __future__ import annotations

CI_TOKEN_MIN = 32


def issue(raw: str) -> str | None:
    token = raw.strip()
    if not token:
        return "не задано"
    if len(token) < CI_TOKEN_MIN:
        return f"длина после удаления краевых пробелов: {len(token)}, нужно не менее {CI_TOKEN_MIN} символов"
    if not all(33 <= ord(ch) <= 126 for ch in token):
        return "нужны печатные ASCII-символы без внутренних пробелов"
    return None


def effective(raw: str) -> str:
    """Trim the same edge whitespace as the HTTP Bearer parser; fail closed otherwise."""
    return raw.strip() if issue(raw) is None else ""
