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
    ) = """{"enabled":$enabled,"build":$build,"version":"0.1.5","minimum_build":$minimum,"title":"Sonar 0.1.5",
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
        assertNull(UpdateRules.release(manifest(build = 20), installedBuild = 21))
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
        assertEquals(listOf("один", "два", "три"), noteLines("- один\n\n• два\n3. три\n  "))
    }
}
