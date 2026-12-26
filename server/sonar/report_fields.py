"""Формат ошибок и поля диагностических журналов. На входе только текст, без доступа к файлам."""
from __future__ import annotations

import re

# Нельзя безопасно отделить текст сообщения от окружающего его str(exception).
# В журнал ошибок попадает категория и, если есть, номер системной ошибки.
_KINDS = (TimeoutError, ConnectionError, FileNotFoundError, PermissionError, OSError,
          ValueError, TypeError, RuntimeError, LookupError, ArithmeticError, AssertionError)


def error_kind(error: BaseException | str) -> str:
    for category in _KINDS:
        if isinstance(error, category):
            code = error.errno if isinstance(error, OSError) else None
            if type(code) is int and 0 <= code <= 65535:
                return f"{category.__name__} errno={code}"
            return category.__name__
    return "Exception" if isinstance(error, BaseException) else "Error"


# Журналы старых версий бывают смешанными (события проигрывателя, URL, дампы HTTP).
# Убираем запись целиком, в том числе если после поля идёт вложенный объект.
_PRIVATE = re.compile(
    r"""(?ix)
    \b(?:bearer|basic)(?:\s+|$)|\b(?:https?|file|content)://
    |[a-z]:[\\/]|\\\\[^\s]|(?:^|[\s"'=:(])(?:~/|/(?:users|home|private|var|tmp|storage|data|sdcard|volumes|mnt|root|opt|etc|srv|media|app)/)
    |\b(?:[\w-]{0,80}(?:token|password|passwd|secret|cookie|authorization|api[_-]?key)|
          (?:dm[_-]?|private[_-]?|last[_-]?|direct[_-]?)?(?:messages?|text|body|content)|
          dm|caption|payload|(?:user|file|local|media)?[_-]?path|filename|uri|url)
        ["']?\s*[:=]
    |\b(?:dm|direct[_-]?message)[.\s:/_-]+(?:send|receive|draft|edit|reply|text)\b
    """,
    re.MULTILINE,
)


_DIRECT = re.compile(r"\b(?:dm|direct[_-]?message)(?:\b|text|message)", re.IGNORECASE)
_EVENT = re.compile(r"^(?:\[\d|\d{2,4}[-:./]|\b(?:blend|playback|transport|player|audio|queue)\s)", re.IGNORECASE)


def private_field(text: str) -> bool:
    return bool(_PRIVATE.search(text) or ('\\"' in text and _PRIVATE.search(text.replace('\\', ''))))


def report_text(text: str) -> str:
    """Сохраняем окончания строк и не увеличиваем размер старых журналов."""
    if not private_field(text):
        return text
    # Многострочный JSON и поля с переносом значения нельзя разобрать построчно.
    stripped = text.lstrip()
    if stripped.startswith("{") or (stripped.startswith("[") and stripped[1:].lstrip().startswith(('"', '{'))):
        return "-"
    out = []
    continuation = False
    direct = False
    for line in text.splitlines(keepends=True):
        if direct and not _EVENT.match(line):
            continue
        direct = False
        if continuation and line[:1].isspace():
            continue
        continuation = False
        if private_field(line):
            if line.rstrip().endswith((":", "=", "{", "[")) or line.rstrip().lower().endswith(("bearer", "basic")):
                return "-"
            direct = bool(_DIRECT.search(line))
            continuation = True
            out.append("-" + line[len(line.rstrip("\r\n")):])
        else:
            out.append(line)
    return "".join(out)
