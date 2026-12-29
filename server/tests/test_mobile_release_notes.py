from dataclasses import replace

from sonar import builds, release_notes
from sonar.bot import people, s_releases
from sonar.config import Settings
from test_builds import android_release, client, gh, ios_release, pub, win_release  # noqa: F401


def legacy(platform, version, build):
    if platform == "ios":
        title = f"Sonar {version} ({build}) для iPhone. Ставится через ESign / Feather своей парой P12 + mobileprovision;"
        footer = "дальше Sonar обновляется сам (Профиль → Автообновление)."
    else:
        title = f"Sonar {version} ({build}) для Android. Скачай APK и поставь (разреши установку из этого источника);"
        footer = "дальше Sonar обновляется сам."
    raw = f"{title}\n{footer}\n\n- release: технический тестовый заголовок\n- iOS: служебная строка"
    return {"ru": raw, "en": raw}


def test_registry_exact_binding_languages_and_empty_sections(monkeypatch, tmp_path):
    notes = release_notes.curated_notes("ios", "1.1.0", "ios-build-1484")
    assert set(notes) == {"ru", "en"}
    assert "Удалённые треки не возвращаются при перемешивании" in notes["ru"]
    assert notes["en"].startswith("Fixed:\n")
    assert "1484" not in notes["ru"] and "Добавлено:" not in notes["ru"] and "Удалено:" not in notes["ru"]
    assert release_notes.curated_notes("ios", "1.1.0", "ios-build-1485") is None
    assert release_notes.curated_notes("ios", "1.0.1", "ios-build-1484") is None
    assert release_notes.curated_notes("android", "1.1.0", "ios-build-1484") is None
    assert release_notes.curated_notes("android", "1.1.0", "android-build-1484") == {}

    bad = tmp_path / "release-notes.json"
    monkeypatch.setattr(release_notes, "REGISTRY", bad)
    try:
        for content in (None, "invalid", "[]", '{"schema_version":2}', '{"schema_version":true}'):
            if content is not None:
                bad.write_text(content, encoding="utf-8")
            release_notes._load.cache_clear()
            assert release_notes.curated_notes("ios", "1.1.0", "ios-build-1484") is None
            assert release_notes.github_body("ios", "1.1.0", "ios-build-1484").startswith("К этому выпуску")
    finally:
        release_notes._load.cache_clear()


def test_public_feed_history_and_site_use_same_curated_notes(client, con, tmp_path, gh, monkeypatch):
    ios_tag, apk_tag = "ios-build-1484", "android-build-1484"
    gh.by_tag[ios_tag] = ios_release(ios_tag, "1.1.0")
    gh.by_tag[apk_tag] = android_release(apk_tag, "1.1.0")
    gh.by_tag["ios-build-1476"] = ios_release("ios-build-1476", "1.0.1")
    gh.by_tag["ios-build-1442"] = ios_release("ios-build-1442", "1.0.0")

    raw = legacy("ios", "1.1.0", 1484)
    old = pub(con, tmp_path, gh, "ios-build-1442", notes={"ru": "Исправлено:\n- Ручная заметка", "en": "Fixed:\n- Curated note"})
    pub(con, tmp_path, gh, "ios-build-1476", notes=legacy("ios", "1.0.1", 1476))
    b = pub(con, tmp_path, gh, ios_tag, notes=raw)
    apk = pub(con, tmp_path, gh, apk_tag, notes=legacy("android", "1.1.0", 1484))

    ios_feed = "/api/updates/ios/release.json?lang=ru"
    android_feed = "/api/updates/android/release.json?lang=ru"
    with monkeypatch.context() as m:
        m.setattr(builds.Build, "display_notes", lambda self: self.notes)
        baseline = [client.get(path).json() for path in (ios_feed, android_feed)]
    new_ios, new_apk = [client.get(path).json() for path in (ios_feed, android_feed)]
    for before, after in zip(baseline, (new_ios, new_apk)):
        assert {k: v for k, v in before.items() if k not in ("notes", "sections")} == {
            k: v for k, v in after.items() if k not in ("notes", "sections")
        }
    assert len(new_ios["sections"]["fixed"]) == 2 and len(new_ios["sections"]["changed"]) == 1
    assert "release:" not in new_ios["notes"]
    assert new_apk["notes"] == "" and "sections" not in new_apk
    assert builds.get(con, b.id).notes == raw
    assert builds.get(con, apk.id).notes == apk.notes
    assert replace(b, channel="dev").notes_for("ru") == raw["ru"]

    hist = client.get("/api/updates/ios/history?lang=ru").json()["items"]
    by_build = {row["build"]: row for row in hist}
    assert by_build[1484]["sections"] == new_ios["sections"]
    assert by_build[1476]["notes"] == "" and "sections" not in by_build[1476]
    assert by_build[1442]["notes"] == old.notes["ru"]
    site = client.get("/api/builds/site").json()
    assert site["ios"][0]["notes"]["ru"] == new_ios["notes"]
    assert site["ios"][0]["sections"]["ru"] == new_ios["sections"]


def test_manual_notes_with_old_install_heading_are_not_hidden():
    raw = legacy("ios", "1.0.1", 1476)["ru"]
    manual = raw.partition("\n\n")[0] + "\n\nИсправлено:\n- Текст автора"
    assert release_notes.legacy_git_notes(raw, "ios", "1.0.1", 1476)
    assert not release_notes.legacy_git_notes(manual, "ios", "1.0.1", 1476)
    assert not release_notes.legacy_git_notes(raw, "android", "1.0.1", 1476)


def test_scoped_120_uses_same_platform_on_app_history_site_and_bot(client, con, tmp_path, gh):
    version = "1.2.0"
    tags = {"windows": "windows-v1.2.0+425", "ios": "ios-build-1501", "android": "android-build-1501"}
    gh.by_tag.update({
        tags["windows"]: win_release(tags["windows"]),
        tags["ios"]: ios_release(tags["ios"], version),
        tags["android"]: android_release(tags["android"], version),
    })
    mixed = {"ru": "Изменено:\n- Старый общий непроверенный текст", "en": "Changed:\n- Old mixed notes"}
    builds_by_platform = {p: pub(con, tmp_path, gh, tag, notes=mixed) for p, tag in tags.items()}
    mobile_only = ("по профилю подписи", "только скачанные треки")
    for lang in ("ru", "en"):
        for platform, tag in tags.items():
            notes = release_notes.curated_notes(platform, version, tag)
            feed = client.get(f"/api/updates/{platform}/release.json?lang={lang}").json()
            history = client.get(f"/api/updates/{platform}/history?lang={lang}").json()["items"][0]
            site = client.get("/api/builds/site").json()[platform][0]
            assert feed["notes"] == history["notes"] == notes[lang] == site["notes"][lang]
            assert feed["sections"] == history["sections"] == site["sections"][lang]
            section_keys = {"added", "changed", "fixed", "removed"} if platform in {"windows", "ios"} else {"added", "changed", "removed"}
            assert set(feed["sections"]) == section_keys
    for platform, b in builds_by_platform.items():
        assert builds.get(con, b.id).notes == mixed
        for channel in ("dev", "beta"):
            # There is no reliable way to classify unmarked custom text. Never
            # replace independent notes with the version-wide card just because a v2 exists.
            assert replace(b, channel=channel).display_notes() == mixed
        preview = people.build_html(b)
        assert ("«Быстрый выбор»" in preview) == (platform == "windows")
        for marker, target in zip(mobile_only, ("ios", "android")):
            assert (marker in preview) == (platform == target)
    bot = s_releases.versions(Settings(data_dir=tmp_path), builds_by_platform).html
    assert all(f"Что нового · {platform}:" in bot for platform in ("Windows", "iOS", "Android"))
    assert all(marker in bot for marker in ("«Быстрый выбор»", *mobile_only))


def test_windows_stored_legacy_and_unknown_build_notes_are_preserved(client, con, tmp_path, gh):
    tag = "windows-v1.1.1+424"
    gh.by_tag[tag] = win_release(tag)
    history_notes = {"ru": "Исправлено:\n- Историческая заметка Windows", "en": "Fixed:\n- Historical desktop note"}
    b = pub(con, tmp_path, gh, tag, notes=history_notes)
    assert release_notes.github_body("windows", "1.1.1", tag) != history_notes["ru"]
    assert client.get("/api/updates/windows/release.json?lang=ru").json()["notes"] == history_notes["ru"]
    assert replace(b, version="1.2.0+425").display_notes() == history_notes  # тег не должен подбирать чужую версию


def test_private_feeds_apply_platform_notes_without_changing_channels_or_metadata(client, con, tmp_path, gh):
    from test_build_channels import login

    tester = login(con, "ios_tester", "test1", beta=1)
    ordinary = login(con, "ios_free", "test2")
    tag = "ios-build-2030"
    gh.by_tag[tag] = ios_release(tag, "1.2.0")
    mixed = {
        "ru": ("Добавлено:\n- На ПК в полноэкранном плеере появилась панель «Вид и текст»."
               "\n\nИзменено:\n- Главная приветствует тебя по местному времени устройства. На ПК в «Недавнем» помещается до 30 треков."
               "\n- Перед автообновлением Sonar определяет идентификатор приложения по профилю подписи."
               "\n- Исправлена синхронизация iPhone и Windows"),
        "en": "Added:\n- On Windows, the fullscreen player now has a single panel for appearance and lyrics.",
    }
    b = pub(con, tmp_path, gh, tag, "beta", notes=mixed)
    path = "/api/updates/ios/beta.json?lang=ru"
    response = client.get(path, headers=tester)
    assert response.status_code == 200
    assert response.json()["build"] == 2030
    assert "по профилю подписи" in response.json()["notes"]
    assert "На ПК" not in response.json()["notes"] and "«Вид и текст»" not in response.json()["notes"]
    assert "Главная приветствует тебя по местному времени устройства." in response.json()["notes"]
    assert "Исправлена синхронизация iPhone и Windows" in response.json()["notes"]
    assert set(response.json()["sections"]) == {"changed"}
    english = client.get("/api/updates/ios/beta.json?lang=en", headers=tester).json()["notes"]
    assert "signing profile" in english and "appearance and lyrics" not in english
    assert client.get(path, headers=ordinary).status_code == 404
    assert builds.get(con, b.id).notes == mixed


def test_private_without_scoped_version_preserves_manual_note(client, con, tmp_path, gh):
    tag = "ios-build-2031"
    gh.by_tag[tag] = ios_release(tag, "1.1.1")
    manual = {"ru": "Исправлено:\n- Ручная заметка для этой сборки", "en": "Fixed:\n- A note just for this build"}
    b = pub(con, tmp_path, gh, tag, "dev", notes=manual)
    assert b.display_notes() == manual


def test_private_notes_only_remove_foreign_registry_items():
    path = release_notes.VERSION_NOTES / "1.2.0.json"
    import json
    catalog = json.loads(path.read_text(encoding="utf-8"))["notes"]
    manual = "- Ручная заметка именно ветки dev"
    mobile = catalog["ios"]["ru"]["changed"][0]
    desktop = catalog["windows"]["ru"]["added"][0]
    notes = {"ru": f"Добавлено:\n- {desktop}\n{manual}\n\nИзменено:\n- {mobile}"}
    assert release_notes.private_notes("ios", "1.2.0", "ios-build-2030", notes) == {
        "ru": f"Добавлено:\n{manual}\n\nИзменено:\n- {mobile}"
    }
    assert release_notes.private_notes("windows", "1.2.0", "windows-v1.2.0+445", notes) == {
        "ru": f"Добавлено:\n- {desktop}\n{manual}"
    }


def test_mix_note_from_legacy_120_uses_common_wording_on_windows():
    notes = {
        "ru": ("Добавлено:\n- В Sonar Mix на телефоне можно выбрать, сколько нового слушать, "
               "а также язык и жанр треков.\n- Уникальная заметка этой сборки"),
        "en": ("Added:\n- On your phone, Sonar Mix now lets you choose how much new music to hear, "
               "plus the language and genre of tracks."),
    }
    out = release_notes.private_notes("windows", "1.2.0", "windows-v1.2.0+445", notes)
    assert "на телефоне" not in out["ru"] and "можно настроить" in out["ru"]
    assert out["ru"].endswith("- Уникальная заметка этой сборки")
    assert out["en"].startswith("Added:\n- In Sonar Mix, you can choose")
    assert release_notes.private_notes("ios", "1.2.0", "ios-build-2030", notes) == notes


def test_120_candidate_notes_follow_the_exact_build_and_platform(client, con, tmp_path, gh):
    tags = {"windows": ("windows-v1.2.0+569", win_release, "значка приложения", "icon picker"),
            "ios": ("ios-build-2572", ios_release, "Собрать сет", "Build a set"),
            "android": ("android-build-2572", android_release, "неверную раскладку", "keyboard layout")}
    for platform, (tag, make, ru, en) in tags.items():
        gh.by_tag[tag] = make(tag) if platform == "windows" else make(tag, "1.2.0")
        pub(con, tmp_path, gh, tag)
        previous = tag[:-1] + str(int(tag[-1]) - 1)
        older = release_notes.curated_notes(platform, "1.2.0", previous)
        exact = release_notes.curated_notes(platform, "1.2.0", tag)
        for lang, phrase in (("ru", ru), ("en", en)):
            body = client.get(f"/api/updates/{platform}/release.json?lang={lang}").json()
            # У соседней сборки могут совпасть отдельные пункты карточки версии.
            assert body["notes"] == exact[lang] != older[lang]
            assert phrase in body["notes"]
            assert ("removed" in body["sections"]) == (platform == "windows")
            for other, (_, _, other_ru, other_en) in tags.items():
                if other != platform:
                    assert (other_ru if lang == "ru" else other_en) not in body["notes"]
