"""«Что нового» беты из тела релиза CI (FIXES Э5б §3.9)."""
from sonar.builds import ci_notes, beta_lines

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
