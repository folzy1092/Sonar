from __future__ import annotations

import json
import re
from pathlib import Path

from sonar import release_notes


ROOT = Path(__file__).resolve().parents[2]


def test_lyrics_patch_has_one_curated_sentence_for_all_platforms():
    expected = {
        "ru": "Исправлено:\n- «Найти текст заново» сохраняет текущий текст песни, если не нашлось варианта лучше.",
        "en": "Fixed:\n- Searching for lyrics again now keeps the current lyrics when no better result is found.",
    }
    for platform, tag in (
        ("ios", "ios-build-1500"), ("android", "android-build-1500"), ("windows", "windows-v1.1.1+1530"),
    ):
        assert release_notes.curated_notes(platform, "1.1.1", tag) == expected
        assert release_notes.github_body(platform, "1.1.1", tag) == expected["ru"]
    card = json.loads((release_notes.VERSION_NOTES / "1.1.1.json").read_text(encoding="utf-8"))
    for groups in card["notes"].values():
        assert set(groups) == {"added", "changed", "fixed", "removed"}
        assert len(groups["fixed"]) == 1
        assert not any(groups[key] for key in ("added", "changed", "removed"))


def test_older_exact_build_binding_and_no_notes_fallback():
    assert "Удалённые треки" in release_notes.github_body("ios", "1.1.0", "ios-build-1484")
    assert release_notes.curated_notes("ios", "1.1.0", "ios-build-1485") is None
    assert release_notes.curated_notes("android", "1.1.0", "android-build-1484") == {}
    for platform, version, tag in (
        ("ios", "1.1.1", "android-build-1500"),
        ("ios", "999.999.999", "ios-build-1500"),
        ("android", "../1.1.1", "android-build-1500"),
        ("windows", "1.1.1", "windows-v1.1.0+1530"),
        ("windows", "1.1.1", "windows-v1.1.1+bad"),
        ("windows", "1.0.418", "windows-v1.0.418"),
    ):
        assert release_notes.curated_notes(platform, version, tag) is None
        assert release_notes.github_body(platform, version, tag) == "К этому выпуску нет отдельного списка изменений."


def test_scoped_version_preserves_sections_locales_and_exact_tag_priority(monkeypatch, tmp_path):
    data = {
        "schema_version": 2, "version": "2.0.0", "platforms": ["ios", "windows"],
        "notes": {
            "common": {"ru": {"added": ["Общее"], "fixed": ["Общее исправление", "лишняя\nстрока"]},
                       "en": {"added": ["Shared"]}},
            "ios": {"ru": {"added": ["iPhone"], "removed": ["Старое"]}},
            "windows": {"en": {"fixed": ["Desktop fix"]}},
            "android": {"en": {"changed": ["Outside supported platforms"]}},
        },
    }
    (tmp_path / "2.0.0.json").write_text(json.dumps(data), encoding="utf-8")
    monkeypatch.setattr(release_notes, "VERSION_NOTES", tmp_path)
    assert release_notes.curated_notes("ios", "2.0.0", "ios-build-22") == {
        "ru": "Добавлено:\n- Общее\n- iPhone\n\nИсправлено:\n- Общее исправление\n\nУдалено:\n- Старое",
        "en": "Added:\n- Shared",
    }
    assert release_notes.curated_notes("windows", "2.0.0", "windows-v2.0.0+12", allow_legacy_shared=False) == {
        "ru": "Добавлено:\n- Общее\n\nИсправлено:\n- Общее исправление",
        "en": "Added:\n- Shared\n\nFixed:\n- Desktop fix",
    }
    assert release_notes.curated_notes("android", "2.0.0", "android-build-22") is None
    monkeypatch.setattr(release_notes, "_load", lambda: {
        "schema_version": 1,
        "versions": {"2.0.0": {
            "ios": {"tag": "ios-build-22", "notes": {}},
            "windows": {"tag": "windows-v2.0.0+12", "notes": {"en": {"fixed": ["Exact build fix"]}}},
        }},
    })
    assert release_notes.curated_notes("ios", "2.0.0", "ios-build-22") == {}
    assert release_notes.github_body("ios", "2.0.0", "ios-build-22") == "К этому выпуску нет отдельного списка изменений."
    assert release_notes.curated_notes("windows", "2.0.0", "windows-v2.0.0+12", allow_legacy_shared=False) == {
        "en": "Fixed:\n- Exact build fix",
    }
    assert "Desktop fix" in release_notes.curated_notes("windows", "2.0.0", "windows-v2.0.0+13")["en"]


def test_workflows_cannot_fall_back_to_git_history():
    for platform in ("windows", "ios", "android"):
        workflow = (ROOT / ".github" / "workflows" / f"{platform}.yml").read_text(encoding="utf-8")
        assert f"release_notes.py {platform}" in workflow
        assert not re.search(r"(?m)^[^#\n]*\bgit log\b", workflow)
    workflow = (ROOT / ".github" / "workflows" / "windows.yml").read_text(encoding="utf-8")
    assert 'latest-json.mjs "$TAG" notes.md' in workflow
