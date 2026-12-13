"""Пост об обновлении → разделы «Добавлено» / «Изменено» / «Исправлено» (`builds.split_notes`) и их выдача клиентам."""
from asyncio import run

from test_builds import client, gh, pub  # noqa: F401  (фикстуры и выпуск сборки)

from sonar import builds
from sonar.builds import note_sections, split_notes

POST = """Sonar 0.5.0

Друзья и сообщения
Видно, кто что слушает, и можно написать прямо из приложения.

Единый вид
Экраны ПК и iPhone теперь собраны одинаково.

Добавлено:
• Блокировки друзей
- Чат в профиле
— Ответ на сообщение

Исправлено:
• Крэш при выходе
• Обложки в очереди
"""


def test_post_with_blocks_added_and_fixed():
    assert split_notes(POST) == {
        "added": ["Блокировки друзей", "Чат в профиле", "Ответ на сообщение"],
        "changed": [
            "Друзья и сообщения: Видно, кто что слушает, и можно написать прямо из приложения.",
            "Единый вид: Экраны ПК и iPhone теперь собраны одинаково.",
        ],
        "fixed": ["Крэш при выходе", "Обложки в очереди"],
    }


def test_all_three_sections_english_case_and_colon_do_not_matter():
    text = "ADDED\n- Mix\n\nimproved:\n* Faster search\n\nFixes:\n1. Crash\n2) Covers\nNew: Radio"
    assert split_notes(text) == {"added": ["Mix", "Radio"], "changed": ["Faster search"], "fixed": ["Crash", "Covers"]}


def test_changed_section_goes_after_theme_blocks_and_empty_sections_vanish():
    text = "Тема\nОписание темы\n\nИзменено:\n• Новый плеер\n\nДобавлено:\n\nИсправлено:"
    assert split_notes(text) == {"changed": ["Тема: Описание темы", "Новый плеер"]}


def test_telegram_html_and_emoji_markup_are_stripped():
    text = ('<tg-emoji emoji-id="5368324170671202286">✨</tg-emoji> <b>Добавлено:</b>\n'
            '<tg-emoji emoji-id="1">🔥</tg-emoji> Радио &amp; миксы<br>— <i>Профиль</i> друга\n'
            '<b>Исправлено</b>\n• <a href="https://try-sonar.ru">Вход</a> по коду')
    assert split_notes(text) == {"added": ["Радио & миксы", "Профиль друга"], "fixed": ["Вход по коду"]}


def test_block_rules():
    # длинная первая строка — весь блок одной строкой; список до разделов — по пункту на строку; одна строка — как есть
    text = ("Теперь можно слушать вместе с друзьями, не выходя из приложения.\nОдин сеанс на всех.\n\n"
            "- Первое\n- Второе\n\nОдинокая строка")
    assert split_notes(text) == {"changed": [
        "Теперь можно слушать вместе с друзьями, не выходя из приложения. Один сеанс на всех.",
        "Первое", "Второе", "Одинокая строка"]}


def test_note_sections_only_when_post_has_section_titles():
    assert note_sections("- feat: ссылки Spotify\n- fix: курсор") == {}
    assert note_sections("Новое") == {}
    assert note_sections("Фиксы:\n- Курсор") == {"fixed": ["Курсор"]}
    assert split_notes("") == {} and split_notes("   \n\n") == {}


def test_feeds_and_site_carry_sections(client, con, tmp_path, gh):  # noqa: F811
    notes = {"ru": "Добавлено:\n• Друзья\nИсправлено:\n• Крэш", "en": "Added:\n- Friends", "de": "Nur Text"}
    pub(con, tmp_path, gh, "windows-v0.1.10", notes=notes)
    pub(con, tmp_path, gh, "ios-build-751", notes=notes)
    win = client.get("/api/updates/windows/release.json?lang=ru").json()
    assert win["notes"] == notes["ru"]  # старое поле не тронуто
    assert win["sections"] == {"added": ["Друзья"], "fixed": ["Крэш"]}
    assert client.get("/api/updates/ios/release.json?lang=en").json()["sections"] == {"added": ["Friends"]}
    assert "sections" not in client.get("/api/updates/windows/release.json?lang=de").json()
    site = client.get("/api/builds/site").json()["windows"][0]
    assert site["notes"] == notes
    assert site["sections"] == {"ru": {"added": ["Друзья"], "fixed": ["Крэш"]}, "en": {"added": ["Friends"]}}


def test_publish_keeps_text_notes_whole(con, tmp_path, gh):  # noqa: F811
    b = pub(con, tmp_path, gh, "windows-v0.1.10", notes={"ru": POST, "en": POST})
    assert b.notes["ru"] == POST.strip()
    assert b.sections_for("ru") == split_notes(POST)
    assert b.sections_for("fr") == split_notes(POST)  # нет языка — английское описание
    assert run(builds.publish(con, tmp_path, gh, "windows-v0.1.11", "release", {"ru": "x", "en": "y"}, "f")).sections_for("ru") == {}


def test_history_and_site_derive_sections_from_raw_commits(client, con, tmp_path, gh):  # noqa: F811
    raw = ("Sonar 0.4.0 (751) для iPhone. Ставится через ESign.\n\n- feat(ios): Друзья\n- feat(windows): Трей\n"
           "- fix(server): лимит\n- fix: крэш\n- docs: доки [skip ci]")
    pub(con, tmp_path, gh, "ios-build-751", notes={"ru": raw, "en": raw})
    item = client.get("/api/updates/ios/history?lang=ru").json()["items"][0]
    assert item["notes"] == raw                                       # хранимый текст не тронут
    assert item["sections"] == {"added": ["Друзья"], "fixed": ["Крэш"]}
    # лента обновлений — старое поведение: без заголовков раздела нет
    assert "sections" not in client.get("/api/updates/ios/release.json?lang=ru").json()
    assert client.get("/api/builds/site").json()["ios"][0]["sections"]["ru"] == {"added": ["Друзья"], "fixed": ["Крэш"]}


def test_version_title_without_blank_line_is_not_an_item():
    from sonar.builds import split_notes
    got = split_notes("Sonar 2.4.0\nНовый плеер\nТеперь сворачивается\n\nДобавлено:\n- Мини-плеер")
    assert got == {"added": ["Мини-плеер"], "changed": ["Новый плеер: Теперь сворачивается"]}
