package com.folzy.sonar.core.update

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class UpdateFeedTest {
    private fun manifestJson(
        build: Int = 20,
        minimum: Int = 0,
        extra: String = "",
        enabled: Boolean = true,
        apk: String = "https://try-sonar.ru/dl/Sonar.apk?sig=1",
    ) = """{"published_at":200,"installed_at":100,"enabled":$enabled,"build":$build,"version":"0.1.5","minimum_build":$minimum,"title":"Sonar 0.1.5",
        |"notes":"- Первое\n- Второе","apk_url":"$apk","url":"https://try-sonar.ru/#download"$extra}""".trimMargin()

    private fun manifest(build: Int = 20, minimum: Int = 0, extra: String = "") =
        requireNotNull(UpdateManifest.parse(manifestJson(build, minimum, extra)))

    // --- манифест

    @Test
    fun `full manifest is read field by field`() {
        val m = manifest(extra = ""","size":12345678,"sections":{"added":["Новое"],"fixed":[{"text":"Починено"}]}""")

        assertEquals(20, m.build)
        assertEquals("0.1.5", m.version)
        assertEquals("https://try-sonar.ru/dl/Sonar.apk?sig=1", m.apkUrl)
        assertEquals(12_345_678L, m.size)
        assertEquals(listOf("Новое"), m.sections?.added)
        assertEquals(listOf("Починено"), m.sections?.fixed)
        assertTrue(m.sections?.changed?.isEmpty() == true)
    }

    @Test
    fun `manifest without size and sections still parses`() {
        val m = manifest()

        assertNull(m.size)
        assertNull(m.sections)
    }

    @Test
    fun `broken json and non object give null`() {
        assertNull(UpdateManifest.parse("не json"))
        assertNull(UpdateManifest.parse("[1,2]"))
        assertNull(UpdateManifest.parse(""))
    }

    @Test
    fun `enabled manifest without a build or with a non https apk is not a feed`() {
        assertNull(UpdateManifest.parse("""{"enabled":true,"apk_url":"https://x.ru/a.apk"}"""))
        assertNull(UpdateManifest.parse(manifestJson(apk = "http://x.ru/a.apk")))
        assertNull(UpdateManifest.parse(manifestJson(apk = "")))
    }

    @Test
    fun `disabled manifest parses as nothing announced`() {
        val m = assertNotNull(UpdateManifest.parse("""{"enabled":false}"""))

        assertFalse(m.enabled)
        assertNull(m.apkUrl)
        assertNull(UpdateRules.release(m, installedBuild = 1))
    }

    // --- новее / обязательное

    @Test
    fun `newer build is an update and the same or older is not`() {
        assertNotNull(UpdateRules.release(manifest(build = 20), installedBuild = 19))
        assertNull(UpdateRules.release(manifest(build = 20), installedBuild = 20))
        assertNotNull(UpdateRules.release(manifest(build = 20), installedBuild = 21))
        val old = manifest(build = 20).copy(publishedAt = 50)
        assertNull(UpdateRules.release(old, 19))
        assertNotNull(UpdateRules.release(old.copy(pinned = true), 21))
        assertNull(UpdateRules.release(old.copy(pinned = true), 20))
    }

    @Test
    fun `update is required only when installed build is below the minimum`() {
        val m = manifest(build = 20, minimum = 15)

        assertTrue(UpdateRules.release(m, installedBuild = 14)?.isRequired == true)
        assertFalse(UpdateRules.release(m, installedBuild = 15)?.isRequired == true)
        assertFalse(UpdateRules.release(manifest(build = 20, minimum = 0), installedBuild = 1)?.isRequired == true)
    }

    @Test
    fun `release label uses version and build`() {
        assertEquals("0.1.5 (20)", UpdateRules.release(manifest(), 1)?.label)
    }

    // --- каналы

    @Test
    fun `allowed channels keep the order and fall back to release`() {
        assertEquals(listOf("dev", "beta", "release"), UpdateChannels.allowed(listOf("release", "dev", "beta", "junk")))
        assertEquals(listOf("release"), UpdateChannels.allowed(null))
        assertEquals(listOf("release"), UpdateChannels.allowed(listOf("junk")))
        assertEquals(listOf("release"), UpdateChannels.allowed(emptyList()))
    }

    @Test
    fun `chosen channel is lowered to what the account may use`() {
        val all = listOf("dev", "beta", "release")

        assertEquals("dev", UpdateChannels.channel("dev", all))
        assertEquals("beta", UpdateChannels.channel("beta", all))
        assertEquals("release", UpdateChannels.channel("stable", all))
        assertEquals("beta", UpdateChannels.channel("dev", listOf("beta", "release")))
        assertEquals("release", UpdateChannels.channel("dev", listOf("release")))
        assertEquals("release", UpdateChannels.channel("beta", null))
        assertEquals("release", UpdateChannels.channel("мусор", all))
    }

    @Test
    fun `picker shows only when there is a choice and setting maps back`() {
        assertFalse(UpdateChannels.showsPicker(null))
        assertFalse(UpdateChannels.showsPicker(listOf("release")))
        assertTrue(UpdateChannels.showsPicker(listOf("beta", "release")))
        assertEquals("stable", UpdateChannels.setting("release"))
        assertEquals("beta", UpdateChannels.setting("beta"))
    }

    // --- история

    private fun historyJson(vararg items: String) = """{"items":[${items.joinToString(",")}]}"""

    @Test
    fun `history reads sections and falls back to notes`() {
        val entries = assertNotNull(
            UpdateHistoryEntry.parseHistory(
                historyJson(
                    """{"version":"0.1.3","build":18,"published_at":1796515200000,"notes":"- Раз\n- Два"}""",
                    """{"version":"0.1.4","build":19,"published_at":1796600000000,"notes":"x",
                        |"sections":{"added":["А"],"changed":["Б"],"fixed":["В"]}}""".trimMargin(),
                    """{"version":"0.1.2","build":17,"notes":""}""",
                    """{"version":"без сборки","notes":"- пункт"}""",
                ),
            ),
        )

        assertEquals(listOf(19, 18), entries.map { it.build })
        assertEquals(listOf("А"), entries[0].added)
        assertEquals(listOf("Раз", "Два"), entries[1].changed)
        assertEquals(1796515200000L, entries[1].publishedAt)
    }

    @Test
    fun `history with another shape gives null`() {
        assertNull(UpdateHistoryEntry.parseHistory("""{"error":"x"}"""))
        assertNull(UpdateHistoryEntry.parseHistory("мусор"))
    }

    @Test
    fun `between keeps builds newer than installed and not newer than announced`() {
        val entries = (15..22).map { UpdateHistoryEntry(it, null, null, emptyList(), listOf("п$it"), emptyList()) }

        val picked = UpdateHistoryEntry.between(installedBuild = 17, announcedBuild = 20, entries = entries)

        assertEquals(listOf(20, 19, 18), picked.map { it.build })
    }

    // --- сводка и «Что нового»

    private fun entry(build: Int, added: List<String> = emptyList(), changed: List<String> = emptyList(), fixed: List<String> = emptyList()) =
        UpdateHistoryEntry(build, "0.1.$build", null, added, changed, fixed)

    @Test
    fun `counts mirror the iphone summary`() {
        val release = UpdateRules.release(manifest(build = 20), 15)!!.withChanges(
            listOf(
                entry(20, added = listOf("а", "б"), fixed = listOf("в")),
                entry(19, changed = listOf("г", "д", "е")),
                entry(18, fixed = listOf("ж")),
            ),
        )

        val counts = UpdateCounts.of(release)

        assertEquals(UpdateCounts(added = 2, fixed = 2, other = 3, releases = 3), counts)
        assertEquals("2 новые функции · 2 исправления · 3 изменения · 3 выпуска", counts.text())
    }

    @Test
    fun `counts of a release without history say one release`() {
        val release = UpdateRules.release(manifest(), 1)!!

        assertEquals("1 выпуск", UpdateCounts.of(release).text())
    }

    @Test
    fun `counts put removed items into changes`() {
        val release = UpdateRules.release(manifest(build = 20), 15)!!.withChanges(
            listOf(
                entry(20, added = listOf("а"), fixed = listOf("в")).copy(removed = listOf("у1", "у2")),
                entry(19).copy(removed = listOf("у3")),
            ),
        )

        assertEquals(UpdateCounts(added = 1, fixed = 1, other = 3, releases = 2), UpdateCounts.of(release))
    }

    @Test
    fun `whats new merges releases newest first without repeats`() {
        val release = UpdateRules.release(manifest(build = 20), 15)!!.withChanges(
            listOf(
                entry(20, added = listOf("Тёмная тема"), fixed = listOf("Вылет  при старте")),
                entry(19, added = listOf("тёмная тема", "Эквалайзер"), changed = listOf("Шапка")),
                entry(18, fixed = listOf("вылет при старте")),
            ),
        )

        val merged = release.whatsNew

        assertEquals(listOf(ChangeKind.Added, ChangeKind.Changed, ChangeKind.Fixed), merged.map { it.kind })
        assertEquals(listOf("Тёмная тема", "Эквалайзер"), merged[0].items)
        assertEquals(listOf("Вылет  при старте"), merged[2].items)
    }

    @Test
    fun `whats new takes the feed notes when history has no entry for the announced build`() {
        val release = UpdateRules.release(manifest(build = 20), 15)!!.withChanges(listOf(entry(19, added = listOf("Раньше"))))

        val merged = release.whatsNew

        assertEquals(listOf("Раньше"), merged.first { it.kind == ChangeKind.Added }.items)
        assertEquals(listOf("Первое", "Второе"), merged.first { it.kind == ChangeKind.Changed }.items)
    }

    @Test
    fun `whats new takes feed sections over notes and is empty when nothing is known`() {
        val withSections = UpdateRules.release(manifest(extra = ""","sections":{"fixed":["Починили"]}"""), 1)!!
        val bare = UpdateRules.release(UpdateManifest.parse(manifestJson().replace("\"notes\":\"- Первое\\n- Второе\"", "\"notes\":\"\""))!!, 1)!!

        assertEquals(listOf(MergedChanges(ChangeKind.Fixed, listOf("Починили"))), withSections.whatsNew)
        assertTrue(bare.whatsNew.isEmpty())
    }

    @Test
    fun `note lines drop bullets and blanks`() {
        assertEquals(listOf("один", "два", "три"), noteLines("- один\n\n• два\n3. три\n  ").changed)
    }

    @Test
    fun `note lines keep only list items and sort them by commit type`() {
        val parsed = noteLines(
            "Sonar 0.6.0 (50) для Android. Ставится через APK.\n\n- fix(android): a\n- feat: b\n- docs: c\n- perf!: быстрее\n" +
                "- fix: iPhone и AirPods\n- chore(ci): d [skip ci]\n- Merge branch main\n- без типа",
        )

        assertEquals(listOf("A", "iPhone и AirPods"), parsed.fixed)
        assertEquals(listOf("B"), parsed.added)
        assertEquals(listOf("Быстрее", "без типа"), parsed.changed)
        assertTrue(parsed.removed.isEmpty())
    }

    @Test
    fun `note lines without a list drop the install instruction`() {
        val parsed = noteLines("Ставится через APK\nдальше Sonar обновляется сам\nПоставь через ESign\nfix: сведение")

        assertEquals(UpdateSections(emptyList(), emptyList(), listOf("Сведение")), parsed)
        assertTrue(noteLines("docs: только доки\n- ci: сборка").isEmpty)
    }

    @Test
    fun `history sections read removed and notes fall back by commit type`() {
        val entries = assertNotNull(
            UpdateHistoryEntry.parseHistory(
                historyJson(
                    """{"version":"0.6.0","build":50,"sections":{"removed":["Старое"]}}""",
                    """{"version":"0.5.9","build":49,"notes":"Sonar 0.5.9 (49) для Android. Ставится…\n\n- fix(android): a\n- feat: b\n- docs: c"}""",
                ),
            ),
        )

        assertEquals(listOf("Старое"), entries[0].removed)
        assertEquals(listOf("A"), entries[1].fixed)
        assertEquals(listOf("B"), entries[1].added)
        assertTrue(entries[1].changed.isEmpty())
    }

    @Test
    fun `manifest sections read removed`() {
        val m = manifest(extra = ""","sections":{"removed":["Убрали"]}""")

        assertEquals(listOf("Убрали"), m.sections?.removed)
        assertEquals(listOf(MergedChanges(ChangeKind.Removed, listOf("Убрали"))), UpdateRules.release(m, 1)!!.whatsNew)
    }

    @Test
    fun `groups show added fixed changed removed and hide empty ones`() {
        val e = entry(5, added = listOf("а"), changed = listOf("и"), fixed = listOf("ф")).copy(removed = listOf("у"))

        assertEquals(
            listOf(ChangeKind.Added, ChangeKind.Fixed, ChangeKind.Changed, ChangeKind.Removed),
            e.groups.map { it.kind },
        )
        assertEquals(listOf(ChangeKind.Fixed), entry(6, fixed = listOf("ф")).groups.map { it.kind })
        assertEquals(
            listOf(ChangeKind.Added, ChangeKind.Fixed, ChangeKind.Changed, ChangeKind.Removed),
            UpdateWhatsNew.displayGroups(UpdateWhatsNew.merge(listOf(e))).map { it.kind },
        )
        // порядок слияния прежний: Добавлено, Изменено, Исправлено, Удалено
        assertEquals(
            listOf(ChangeKind.Added, ChangeKind.Changed, ChangeKind.Fixed, ChangeKind.Removed),
            UpdateWhatsNew.merge(listOf(e)).map { it.kind },
        )
    }

    @Test
    fun `section names map to four kinds`() {
        assertEquals(ChangeKind.Removed, UpdateWhatsNew.kind("Удалено"))
        assertEquals(ChangeKind.Removed, UpdateWhatsNew.kind("Убраны:"))
        assertEquals(ChangeKind.Removed, UpdateWhatsNew.kind("Removals"))
        assertEquals(ChangeKind.Removed, UpdateWhatsNew.kind(" deleted. "))
        assertEquals(ChangeKind.Added, UpdateWhatsNew.kind("Новое"))
        assertEquals(ChangeKind.Fixed, UpdateWhatsNew.kind("Fixes"))
        assertEquals(ChangeKind.Changed, UpdateWhatsNew.kind("что-то"))
    }

    // --- заголовки разделов в notes

    @Test
    fun `note lines read section headings from the server`() {
        val parsed = noteLines(
            "Sonar 0.6.0 (50) для Android. Ставится…\n\nДобавлено:\n- X\n\nИсправлено:\n- Y\n\nИзменено:\n- Z\n\nУдалено:\n- W",
        )

        assertEquals(UpdateSections(listOf("X"), listOf("Z"), listOf("Y"), listOf("W")), parsed)
    }

    @Test
    fun `note lines take headings with or without colon and in other spellings`() {
        val parsed = noteLines("Убраны:\n- a\nИзменения.\n- b\nFixes\n- c\nadded:\n- d\nChange\n- e")

        assertEquals(listOf("a"), parsed.removed)
        assertEquals(listOf("b", "e"), parsed.changed)
        assertEquals(listOf("c"), parsed.fixed)
        assertEquals(listOf("d"), parsed.added)
    }

    @Test
    fun `note lines heading beats commit type and unknown line is not a heading`() {
        val parsed = noteLines("Удалено:\n- fix: старое\n- feat: ещё\n\nДобавлено:\n- chore: служебное\n- Что-то: новое")

        assertEquals(listOf("Старое", "Ещё"), parsed.removed)
        assertEquals(listOf("Что-то: новое"), parsed.added)
        assertTrue(parsed.fixed.isEmpty() && parsed.changed.isEmpty())
    }

    @Test
    fun `note lines headings work without bullets too`() {
        val parsed = noteLines("Ставится через APK\nУдалено\nстарый экран\nДобавлено\nновый экран")

        assertEquals(listOf("старый экран"), parsed.removed)
        assertEquals(listOf("новый экран"), parsed.added)
    }

    @Test
    fun `note lines without headings still go by commit type`() {
        val parsed = noteLines("- feat: b\n- fix: a\n- c")

        assertEquals(UpdateSections(listOf("B"), listOf("c"), listOf("A")), parsed)
    }

    @Test
    fun `history notes with headings fill removed`() {
        val entries = assertNotNull(
            UpdateHistoryEntry.parseHistory(
                historyJson("""{"version":"0.6.0","build":50,"notes":"Добавлено:\n- X\n\nУбрали:\n- Y"}"""),
            ),
        )

        assertEquals(listOf("X"), entries[0].added)
        assertEquals(listOf("Y"), entries[0].removed)
    }
}
