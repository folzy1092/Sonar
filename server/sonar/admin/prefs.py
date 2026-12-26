"""Настройки без деплоя: правятся в админке, лежат в `kv` под `setting:<ключ>`.

Приём из TG Store: один декларативный список (ключ, подпись, умолчание, тип, подсказка) — по нему
рисуется форма и проверяется ввод; нет строки в базе — действует умолчание (а не пусто). Из LenguBot —
разделы: безопасные переключатели и тексты отдельно, опасного (удаления, рассылки) здесь нет.
Ссылки и тексты сразу применяются к `Settings` работающего бота (`apply`).
"""
from __future__ import annotations

import re
import sqlite3
from dataclasses import dataclass
from datetime import UTC, datetime

from .. import payments
from ..builds import FILES
from ..config import Settings
from ..db import kv_get, kv_set, tx


DISCORD_APP_ID = "1571615944449466510"  # то же, что вшито в клиент (discord.rs APP_ID), не секрет


@dataclass(frozen=True)
class Pref:
    key: str
    label: str
    default: str
    kind: str          # toggle | text | textarea | url | contact | percent
    hint: str = ""
    attr: str | None = None   # поле Settings, которое переопределяет
    advanced: bool = False   # поле остаётся в форме, но свёрнуто по умолчанию


FEE_SECTION = "Оплата: комиссия кассы"
PAY_SWITCH = "payments_on"
PAY_METHOD_LABELS = {2: "СБП", 3: "ЕРИП", 11: "Карты РФ", 12: "Международные карты", 13: "Криптовалюта", 14: "SberPay"}
assert set(PAY_METHOD_LABELS) == set(payments.METHODS)   # новый способ в payments.METHODS — и сюда подпись


def _pay_method_key(code: int) -> str:
    return f"pay_method_{code}"


PAY_PREFS = [
    Pref(PAY_SWITCH, "Оплата включена", "1", "toggle",
         "Только выключает: оплата работает, если в .env стоит PAYMENTS_ENABLED=1 и заданы оба ключа Platega, "
         "и здесь галочка не снята. Включить оплату этим переключателем нельзя. Уже созданные заказы, колбэк и сверка "
         "работают и при выключенной оплате."),
    *[Pref(_pay_method_key(code), f"Способ: {label}", "1", "toggle",
           "Снять галочку — способ пропадёт с сайта, и заказ с ним не создастся. Показывается только то, что есть в PLATEGA_METHODS."
           if code == 2 else "")
      for code, label in PAY_METHOD_LABELS.items()],
]

# Ставки комиссии кассы, % от суммы платежа (для оценки «чистой» выручки на странице «Оплаты»; на сам платёж не влияют).
# СБП 7,5 % и крипта 4 % — по условиям кассы (2026-12-15); у остальных способов ставка не задана — 0, пока владелец её не впишет.
PAY_FEE_DEFAULTS = {2: "7.5", 13: "4"}
PAY_FEE_NONE = "pay_fee_none"   # способ не выбран при создании заказа — человек выбирал на форме кассы


def pay_fee_key(code: int | None) -> str:
    return PAY_FEE_NONE if code is None else f"pay_fee_{code}"


PAY_FEE_PREFS = [
    *[Pref(pay_fee_key(code), f"Комиссия: {label}, %", PAY_FEE_DEFAULTS.get(code, "0"), "percent",
           "" if code in PAY_FEE_DEFAULTS else "0 — ставка не задана, комиссия по этому способу в оценке не считается")
      for code, label in PAY_METHOD_LABELS.items()],
    Pref(PAY_FEE_NONE, "Комиссия: выбор на форме кассы, %", "0", "percent",
         "0 — ставка не задана. Так помечены заказы, где способ человек выбрал уже на форме кассы"),
]

SECTIONS: list[tuple[str, list[Pref]]] = [
    ("Флаги", [
        Pref("registration_open", "Регистрация открыта", "1", "toggle",
             "Выключено — бот не регистрирует новых, GET /config отдаёт registration_open: false.", "registration_open"),
        Pref("maintenance", "Режим обслуживания", "0", "toggle",
             "Клиенты показывают текст ниже вместо ошибок (GET /config).", "maintenance"),
        Pref("maintenance_text", "Текст обслуживания", "Sonar обновляется, вернёмся через несколько минут", "text",
             "До 200 символов.", "maintenance_text"),
        Pref("yandex_enabled", "Яндекс Музыка доступна", "1", "toggle",
             "Аварийный выключатель (ADMIN.md §5): выключено — клиенты пишут «Яндекс временно недоступен».", "yandex_enabled"),
    ]),
    ("Оплата", PAY_PREFS),
    (FEE_SECTION, PAY_FEE_PREFS),
    ("Тексты бота", [
        Pref("bot_notice", "Объявление в главном меню", "", "textarea",
             "Показывается цитатой под приветствием /start. Пусто — ничего. HTML Telegram не нужен — текст как есть.", "bot_notice"),
    ]),
    ("Ссылки", [
        Pref("site_url", "Сайт", "https://try-sonar.ru", "url", "Профили /@username и быстрый вход.", "site_url"),
        Pref("channel", "Канал новостей", "@SonarUpdates", "text", "Куда бот публикует посты.", "channel"),
        Pref("download_url", "Скачать для Windows", "https://try-sonar.ru/downloads/release/Sonar-setup.exe", "url",
             "Если в боте нет проверенной версии.", "download_url"),
        Pref("download_url_ios", "Скачать для iPhone",
             "https://try-sonar.ru/downloads/release/Sonar.ipa", "url", "", "download_url_ios"),
        Pref("download_url_android", "Скачать для Android", "", "url",
             "Пусто — /downloads/release/Sonar.apk на указанном сайте. Не меняет доступность и выпуск сборок.", "download_url_android"),
    ]),
    ("Юр-данные сайта", [
        Pref("legal_seller", "Продавец", "", "text",
             "Имя или название — в «Условиях подписки». Пусто — сайт пишет, что продавец появится вместе с оплатой.", advanced=True),
        Pref("legal_country", "Страна продавца", "", "text", "Например: Латвия.", advanced=True),
        Pref("legal_reg_id", "Рег. номер продавца", "", "text", "Номер регистрации или налоговый, если есть. Пусто — не показывается.", advanced=True),
        # Контакт по умолчанию — менять вместе с `DEFAULT_CONTACT` в site/src/lib/legal-live.ts.
        Pref("legal_contact", "Контакт для обращений и претензий", "@SonarMusicApp", "contact",
             "Почта, @ник в Telegram или ссылка https:// — в разделе «Связь» всех документов."),
        Pref("legal_refund_contact", "Куда писать о возврате", "", "contact",
             "Пусто — тот же контакт, что выше. Почта, @ник или https://."),
    ]),
]
ALL = {p.key: p for _, ps in SECTIONS for p in ps}
MAX_LEN = {"text": 200, "url": 300, "textarea": 1000, "contact": 200, "percent": 8}
# Контакт на сайте становится ссылкой — пускаем только то, из чего ссылка однозначна.
# Те же правила — в site/src/lib/legal-live.ts (`TG_RE`, `MAIL_RE`, `HTTPS_RE`), менять в обоих.
CONTACT_RE = re.compile(r"@[A-Za-z0-9_]{5,32}|[^@\s\ufeff<>\"']+@[^@\s\ufeff<>\"']+\.[A-Za-z]{2,}|https://[^\s\ufeff<>\"']+")
LEGAL_UPDATED_KEY = "setting:legal_updated"   # дата (ISO) последней правки юр-данных — сайт двигает «Редакция от»


class PrefError(Exception):
    def __init__(self, key: str, code: str):
        super().__init__(code)
        self.key, self.code = key, code


def get(con: sqlite3.Connection, key: str) -> str:
    v = kv_get(con, "setting:" + key)
    return ALL[key].default if v is None else v


def values(con: sqlite3.Connection) -> dict[str, str]:
    return {k: get(con, k) for k in ALL}


def parse(form: dict[str, str]) -> dict[str, str]:
    """Форма → новые значения. Галочки, которых нет в форме, — «выкл» (так браузер шлёт пустой checkbox)."""
    out = {}
    for k, p in ALL.items():
        if p.kind == "toggle":
            out[k] = "1" if form.get(k) else "0"
            continue
        v = (form.get(k) or "").strip().replace("\r\n", "\n")
        if len(v) > MAX_LEN[p.kind]:
            raise PrefError(k, "too_long")
        if p.kind == "url" and v and not v.startswith("https://"):
            raise PrefError(k, "not_https")
        if p.kind == "url" and not v:
            v = p.default
        if p.kind == "percent":
            v = normalize_percent(v, p.default, k)
        if p.kind == "contact" and not v:
            v = p.default
        if p.kind == "contact" and v and not CONTACT_RE.fullmatch(v):
            raise PrefError(k, "bad_contact")
        out[k] = v
    return out


def normalize_percent(raw: str, default: str, key: str) -> str:
    """«7,5» / «7.5» / «4» → «7.5» / «4»; пусто — умолчание; не число или вне 0…100 — ошибка."""
    text = raw.strip().replace(",", ".").rstrip("%").strip()
    if not text:
        return default
    try:
        value = float(text)
    except ValueError:
        raise PrefError(key, "bad_percent") from None
    if not 0 <= value <= 100 or value != value:
        raise PrefError(key, "bad_percent")
    return f"{value:g}"


def pay_fee_rates(con: sqlite3.Connection) -> dict[int | None, float]:
    """Ставки комиссии кассы по способам, % (ключ None — «выбор на форме кассы»)."""
    out: dict[int | None, float] = {}
    for code in (*PAY_METHOD_LABELS, None):
        try:
            out[code] = float(get(con, pay_fee_key(code)))
        except ValueError:
            out[code] = 0.0
    return out


def save(con: sqlite3.Connection, new: dict[str, str]) -> list[str]:
    """Записать изменившиеся; вернуть их ключи."""
    changed = [k for k, v in new.items() if v != get(con, k)]
    with tx(con):
        for k in changed:
            kv_set(con, "setting:" + k, new[k])
        if any(k.startswith("legal_") for k in changed):
            kv_set(con, LEGAL_UPDATED_KEY, datetime.now(UTC).date().isoformat())
    return changed


def apply(con: sqlite3.Connection, s: Settings) -> None:
    """Перенести настройки из базы в Settings процесса (бот читает их оттуда)."""
    for k, p in ALL.items():
        if p.attr and hasattr(s, p.attr):
            v = get(con, k)
            setattr(s, p.attr, v == "1" if p.kind == "toggle" else v)


def android_download_default(site_url: str) -> str:
    return f"{site_url.rstrip('/')}/downloads/release/{FILES['android']}"


def public_config(con: sqlite3.Connection) -> dict:
    """`GET /config` — что клиентам можно знать без входа."""
    v = values(con)
    channel = v["channel"].lstrip("@")
    return {"discord_app_id": DISCORD_APP_ID, "site_url": v["site_url"], "telegram_url": f"https://t.me/{channel}",
            "registration_open": v["registration_open"] == "1",
            "maintenance": {"on": v["maintenance"] == "1", "text": v["maintenance_text"]},
            "services": {"yandex": v["yandex_enabled"] == "1"},
            "links": {"site": v["site_url"], "channel": v["channel"], "windows": v["download_url"],
                      "ios": v["download_url_ios"],
                      "android": v["download_url_android"] or android_download_default(v["site_url"])},
            "legal": legal(v, kv_get(con, LEGAL_UPDATED_KEY) or "")}


def legal(v: dict[str, str], updated: str) -> dict[str, str]:
    """Продавец и контакты для юр-страниц сайта: пустое поле — сайт оставляет свой текст по умолчанию.
    `updated` — день последней правки этих полей (пусто — не правились); сайт берёт его, если он новее своей даты."""
    contact = v["legal_contact"] or ALL["legal_contact"].default   # старая база могла сохранить пустое
    return {"seller": v["legal_seller"], "country": v["legal_country"], "reg_id": v["legal_reg_id"],
            "contact": contact, "refund_contact": v["legal_refund_contact"] or contact, "updated": updated}


# ---- оплата: переключатель админки только выключает; .env (флаг и ключи) остаётся обязательным условием ----

def pay_switch_on(con: sqlite3.Connection) -> bool:
    return get(con, PAY_SWITCH) == "1"


def pay_methods(con: sqlite3.Connection, settings: Settings) -> tuple[int, ...]:
    """Способы, которые можно выбрать при создании заказа: есть в `PLATEGA_METHODS` и не отключены в админке."""
    return tuple(m for m in settings.platega_methods if _pay_method_key(m) not in ALL or get(con, _pay_method_key(m)) == "1")


def pay_available(st) -> bool:
    """Оплата доступна: `app.state.platega` есть только при `PAYMENTS_ENABLED=1` и обоих ключах, переключатель не снят
    и включён хотя бы один способ. То же условие у `GET /config` (`payments.enabled`)."""
    return (getattr(st, "platega", None) is not None and pay_switch_on(st.con)
            and bool(pay_methods(st.con, st.settings)))


def public_payments(con: sqlite3.Connection, settings: Settings) -> dict:
    """`GET /config` → `payments`: включена ли оплата и какие способы показать на `/pay`, с учётом переключателя и
    отключённых способов. `any` — всегда `False`: «выбрать на форме кассы» убрано (оплата только СБП и крипта), ключ
    оставлен для старых клиентов."""
    off = {"enabled": False, "methods": [], "any": False}
    if not settings.payments_enabled or not pay_switch_on(con):
        return off
    methods = pay_methods(con, settings)
    if not methods:
        return off
    return {"enabled": True, "methods": [{"id": m, "key": payments.METHODS.get(m, "other")} for m in methods],
            "any": False}
