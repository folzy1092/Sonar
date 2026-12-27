"""Public product version; independent of platform-specific monotonic CI build numbers."""
import json
import re
import tomllib
from pathlib import Path

from sonar import release_notes


ROOT = Path(__file__).resolve().parents[2]


def test_desktop_and_mobile_package_versions_match():
    def read(path):
        return (ROOT / path).read_text(encoding="utf-8")

    desktop = json.loads(read("windows/package.json"))["version"]
    assert re.fullmatch(r"\d+\.\d+\.\d+", desktop)
    lock = json.loads(read("windows/package-lock.json"))
    cargo = tomllib.loads(read("windows/src-tauri/Cargo.toml"))["package"]
    crates = tomllib.loads(read("windows/src-tauri/Cargo.lock"))["package"]
    for version in (
        lock["version"], lock["packages"][""]["version"],
        json.loads(read("windows/src-tauri/tauri.conf.json"))["version"],
        cargo["version"], next(c["version"] for c in crates if c["name"] == cargo["name"] and "source" not in c),
        re.search(r'^\s*MARKETING_VERSION:\s*"([^"]+)"', read("ios/project.yml"), re.M)[1],
        re.search(r'^\s*versionName\s*=\s*"([^"]+)"', read("android/app/build.gradle.kts"), re.M)[1],
    ):
        assert desktop == version


def test_v120_notes_can_be_read_for_all_release_targets():
    tags = {"android": "android-build-1501", "ios": "ios-build-1501", "windows": "windows-v1.2.0+425"}
    markers = {
        "ru": {"windows": "«Быстрый выбор»", "ios": "по профилю подписи", "android": "только скачанные треки"},
        "en": {"windows": "Quick Pick by artwork", "ios": "your signing profile",
               "android": "show only downloaded tracks"},
    }
    for platform, tag in tags.items():
        notes = release_notes.curated_notes(platform, "1.2.0", tag)
        assert notes and notes["ru"] and notes["en"]
        assert release_notes.github_body(platform, "1.2.0", tag) == notes["ru"]
        for lang, scopes in markers.items():
            body = notes[lang]
            for scope, marker in scopes.items():
                assert (marker in body) == (scope == platform)
            assert all(body.count(f"{label}:") <= 1 for label in release_notes._KIND_TITLES[lang].values())
            assert "YouTube" not in body  # Воспроизведение в установленном WebView2 не подтверждено.
        assert "Сохрани очередь" in notes["ru"] and "Save a queue" in notes["en"]
        assert "В темпе трека" not in notes["ru"] and "Своё видео" not in notes["ru"]
