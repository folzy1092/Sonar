"""«Что нового» беты из тела релиза CI (FIXES Э5б §3.9)."""
from sonar.builds import ci_notes, beta_lines, note_sections

BODY = """Sonar 0.4.0 (812) для iPhone. Ставится через ESign / Feather своей парой P12 + mobileprovision;
дальше Sonar обновляется сам (Профиль → Автообновление).

- fix(playback): «Вернуть» в тосте резерва
- fix: правки ревью — pull не выбрасывает строки
- docs: передача [skip ci]
- test(ios): тост резерва — новый текст
- feat(ios): ссылки Spotify в поиске
- fix(player): пропорции полного плеера
- fix(sync): курсор после докачки
- feat: новинки пачкой
- fix: ещё одна правка
- fix(playback): «Вернуть» в тосте резерва
"""


def test_beta_lines_are_human():
    lines = beta_lines(BODY)
    assert lines == [
        "«Вернуть» в тосте резерва",
        "Ссылки Spotify в поиске",
        "Пропорции полного плеера",
        "Курсор после докачки",
        "Новинки пачкой",
    ]


def test_ci_notes_drop_install_instructions():
    notes = ci_notes({"body": BODY, "name": "Sonar 0.4.0 (812) для iPhone"})
    assert "ESign" not in notes["ru"]
    assert notes["ru"].startswith("- «Вернуть» в тосте резерва")
    assert notes["ru"] == notes["en"]


def test_ci_notes_fall_back_to_release_name():
    notes = ci_notes({"body": "Sonar 1 для iPhone.\n\n- docs: только доки", "name": "Sonar 0.4.0 (812) для iPhone"})
    assert notes["ru"] == "Sonar 0.4.0 (812) для iPhone"


def test_changelog_body_stays_whole():
    # описание крупной версии ПК из changelog.json: пункты без типа коммита, их больше пяти — не режем
    body = "\n".join(f"- Пункт {i}" for i in range(7))
    assert ci_notes({"body": body})["ru"] == body


def test_word_with_colon_is_not_commit_type():
    assert beta_lines("- fix: Spotify: ссылки в поиске") == ["Spotify: ссылки в поиске"]
    assert beta_lines("- fix(ios): передача очереди на ПК") == ["Передача очереди на ПК"]
    assert beta_lines("- feat: iPhone — новый плеер") == ["iPhone — новый плеер"]


# ---- патчноут платформы из коммитов CI (`note_sections` с platform) ----
RAW = """Sonar 0.4.0 (1197) для iPhone. Ставится через ESign / Feather своей парой P12 + mobileprovision;
дальше Sonar обновляется сам (Профиль → Автообновление).

- fix(playback): «Вернуть» в тосте резерва
- docs: передача [skip ci]
- test(ios): тост резерва — новый текст
- feat(ios): ссылки Spotify в поиске
- feat(windows): трей на ПК
- fix(server): лимит страниц
- feat(site): новая главная
- fix(player): пропорции полного плеера
- refactor(ui): вынести строку трека
- ui: ровнее строка трека
- revert: старое радио
- fix: убрал мерцание обложки
- feat: убрали лишний экран
- fix(playback): «Вернуть» в тосте резерва
"""


def test_note_sections_from_commits_for_ios():
    assert note_sections(RAW, "ios") == {
        "added": ["Ссылки Spotify в поиске"],
        "changed": ["Ровнее строка трека"],
        "fixed": ["«Вернуть» в тосте резерва", "Пропорции полного плеера", "Убрал мерцание обложки"],
        "removed": ["Старое радио", "Убрали лишний экран"],
    }


def test_note_sections_scope_follows_platform():
    assert note_sections(RAW, "windows")["added"] == ["Трей на ПК"]
    assert "Ссылки Spotify в поиске" not in sum(note_sections(RAW, "windows").values(), [])
    assert note_sections("- feat(ios, android): общий экран", "android") == {"added": ["Общий экран"]}
    assert note_sections("- feat(server): только сервер\n- docs: x", "ios") == {}


def test_note_sections_without_platform_or_commits_stay_old():
    assert note_sections(RAW) == {}                                    # платформа не передана — старое поведение
    assert note_sections("- Пункт 1\n- Пункт 2", "ios") == {}          # описание из changelog.json — как есть
    assert note_sections("", "ios") == {}


def test_note_sections_limit_and_removed_header():
    body = "\n".join(f"- feat: пункт {i}" for i in range(12))
    assert note_sections(body, "ios") == {"added": [f"Пункт {i}" for i in range(8)]}
    assert note_sections("Удалено:\n- Старый экран\nИсправлено:\n- Крэш", "ios") == {"removed": ["Старый экран"], "fixed": ["Крэш"]}
    assert note_sections("Removed:\n- Old tab") == {"removed": ["Old tab"]}


def test_note_sections_refactor_and_style_are_service():
    assert note_sections("- refactor(ui): вынести\n- style: отступы", "ios") == {}


def test_ci_notes_with_commits_carry_section_titles():
    notes = ci_notes({"body": RAW, "name": "Sonar 0.4.0 (1197) для iPhone", "tag_name": "ios-build-1197"})
    assert notes["ru"] == notes["en"]
    assert notes["ru"] == (
        "Добавлено:\n- Ссылки Spotify в поиске\n\n"
        "Исправлено:\n- «Вернуть» в тосте резерва\n- Пропорции полного плеера\n- Убрал мерцание обложки\n\n"
        "Изменено:\n- Ровнее строка трека\n\n"
        "Удалено:\n- Старое радио\n- Убрали лишний экран")
    assert "ESign" not in notes["ru"]
    # заголовки разбираются без platform — ленты `<канал>.json` получают разделы
    assert note_sections(notes["ru"]) == note_sections(RAW, "ios")
    # у ПК — свои коммиты
    win = ci_notes({"body": RAW, "tag_name": "windows-v0.4.0"})["ru"]
    assert win.startswith("Добавлено:\n- Трей на ПК") and "Spotify" not in win


def test_ci_notes_without_sections_keep_old_format():
    # тег не распознан — плоский список, как раньше
    assert ci_notes({"body": BODY, "name": "x"})["ru"].startswith("- «Вернуть» в тосте резерва")
    assert ci_notes({"body": "- docs: x", "name": "Sonar 1", "tag_name": "ios-build-5"})["ru"] == "Sonar 1"


def test_ci_notes_all_commits_foreign_fall_back_to_release_name():
    # тег распознан, а коммиты целиком чужие по scope — серверные пункты в патчноут платформы не просачиваются
    notes = ci_notes({"body": "- fix(server): лимит\n- feat(site): главная", "name": "Sonar 0.4.0 (5)", "tag_name": "ios-build-5"})
    assert notes["ru"] == "Sonar 0.4.0 (5)"


def test_removal_text_is_verbs_only():
    body = ("- feat: удалось ускорить поиск\n- feat: удалённые треки помечены\n- feat: убрал лишний экран\n"
            "- feat: удалён старый таб\n- feat: убраны подсказки")
    assert note_sections(body, "ios") == {
        "added": ["Удалось ускорить поиск", "Удалённые треки помечены"],
        "removed": ["Убрал лишний экран", "Удалён старый таб", "Убраны подсказки"],
    }


def test_removed_section_names():
    for name in ("Убраны", "Удалённое", "Removals", "Убрано", "Удалены"):
        assert note_sections(f"{name}:\n- Старый экран") == {"removed": ["Старый экран"]}, name


def test_ci_notes_cut_on_line_boundary():
    body = "\n".join(f"- feat: пункт номер {i} " + "слово " * 20 for i in range(60))
    notes = ci_notes({"body": body, "tag_name": "ios-build-5"})["ru"]
    assert len(notes) <= 4000 and notes.startswith("Добавлено:")
    assert all(line == "Добавлено:" or line.endswith("слово") for line in notes.splitlines() if line)
    flat = "\n".join(f"- Пункт номер {i} " + "слово " * 20 for i in range(60))     # описание без типов — тоже по границе строки
    assert all(line.rstrip().endswith("слово") for line in ci_notes({"body": flat})["ru"].splitlines())
