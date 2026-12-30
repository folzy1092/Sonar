"""Owner-facing gift-campaign form and Moscow time formatting."""
from datetime import datetime, timedelta, timezone

from .. import gift_campaigns
from ..db import now_ms

MSK = timezone(timedelta(hours=3), "MSK")
AUDIENCES = {
    "all": "Все аккаунты и новые регистрации",
    "existing": "Только существующие аккаунты на старте",
    "new": "Только новые регистрации",
}
STATUSES = {
    "draft": "Черновик",
    "scheduled": "Запланирована",
    "active": "Идет выдача",
    "stopped": "Остановлена",
    "expired": "Завершена по сроку",
}
NOTIFICATION_STATES = {
    "pending": "Ожидает отправки",
    "claimed": "В работе",
    "unknown": "Не подтверждено",
    "sent": "Отправлено",
    "skipped": "Не требуется",
    "failed": "Ошибка отправки",
}
ERRORS = {
    "invalid_fields": "Проверь условия акции: срок от 1 до 3660 дней, допустимый период и аудитория.",
    "campaign_exists": "Акция с таким названием или кодом уже существует. Проверь список акций.",
    "campaign_missing": "Акция не найдена.",
    "campaign_not_draft": "Запуск невозможен: акция уже обработана или срок истек.",
    "campaign_not_active": "Остановка невозможна: акция не действует.",
}
PAGE = 50


class FormError(ValueError):
    """Known owner-facing text, never raw internal exceptions."""
FIELDS = ("title", "days", "starts_at", "ends_at", "audience")


def date_field(value):
    if value is None:
        return ""
    return datetime.fromtimestamp(value / 1000, MSK).strftime("%Y-%m-%dT%H:%M")


def error_message(exc):
    if isinstance(exc, FormError):
        return str(exc)
    return ERRORS.get(str(exc), "Действие не выполнено. Проверь условия акции.")


def display_date(value):
    return date_field(value).replace("T", " ") or "—"


def parse_date(raw):
    try:
        # Fixed format, always Moscow time irrespective of server timezone.
        if len(raw) != 16:
            raise ValueError
        value = datetime.strptime(raw, "%Y-%m-%dT%H:%M").replace(tzinfo=MSK)
        if value.strftime("%Y-%m-%dT%H:%M") != raw:
            raise ValueError
        return int(value.timestamp() * 1000)
    except (ValueError, OverflowError):
        raise FormError("Укажи корректную дату и время по Москве.") from None


def form_of(raw=None, *, preset=False):
    if raw is not None:
        return {key: str(raw.get(key, ""))[:200] for key in FIELDS + ("preset",)}
    if preset:
        return {
            "title": "Sonar New Year 2027",
            "preset": "new-year-2027",
            "days": "30",
            "starts_at": date_field(now_ms()),
            "ends_at": "2027-01-11T00:00",
            "audience": "all",
        }
    return dict(title="", days="30", starts_at=date_field(now_ms()), ends_at="", audience="all")


def create(con, form, actor):
    raw_days = form.get("days", "")
    if not raw_days.isascii() or not raw_days.isdecimal() or len(raw_days) > 5:
        raise FormError("Укажи срок подписки в целых днях.")
    title = form.get("title", "").strip()
    if not title or len(title) > 120:
        raise FormError("Название должно содержать от 1 до 120 символов.")
    audience = form.get("audience", "")
    if audience not in AUDIENCES:
        raise FormError("Выбери аудиторию акции.")
    start, end = parse_date(form.get("starts_at", "")), parse_date(form.get("ends_at", ""))
    if start >= end:
        raise FormError("Окончание должно быть позже начала.")
    if end <= now_ms():
        raise FormError("Окончание акции должно быть в будущем.")
    fields = dict(title=title, days=int(raw_days), starts_at=start, ends_at=end, audience=audience)
    if form.get("preset") == "new-year-2027" or " ".join(title.casefold().split()) == "sonar new year 2027":
        fields["code"] = "NEWYEAR2027"
    return gift_campaigns.create_campaign(con, fields, actor)
