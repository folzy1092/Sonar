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


def test_workflows_cannot_fall_back_to_git_history():
    for platform in ("windows", "ios", "android"):
        workflow = (ROOT / ".github" / "workflows" / f"{platform}.yml").read_text(encoding="utf-8")
        assert f"release_notes.py {platform}" in workflow
        assert not re.search(r"(?m)^[^#\n]*\bgit log\b", workflow)
    workflow = (ROOT / ".github" / "workflows" / "windows.yml").read_text(encoding="utf-8")
    assert 'latest-json.mjs "$TAG" notes.md' in workflow
