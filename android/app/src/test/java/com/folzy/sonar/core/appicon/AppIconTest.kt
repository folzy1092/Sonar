package com.folzy.sonar.core.appicon

import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT as DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED as DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED as ENABLED
import com.folzy.sonar.core.i18n.Lang
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test

class AppIconTest {
    private val main = File(requireNotNull(System.getProperty("sonar.assets"))).parentFile
    private val manifest = File(main, "AndroidManifest.xml").readText()

    /** Имя алиаса в манифесте: у основного `.MainActivity`, у остальных `.icon.<Имя>`. */
    private fun manifestName(icon: AppIcon) = if (icon.isPrimary) ".MainActivity" else ".icon.${icon.aliasSuffix}"

    /** Состояния как в свежей установке: основной - по умолчанию, остальные - выключены манифестом (DEFAULT у них тоже). */
    private fun fresh(): (AppIcon) -> Int = { DEFAULT }

    /** Список значков ПК (`windows/src/lib/app-icons.ts`) — общий источник: id и порядок, как у iPhone. */
    private fun pcIconIds(): List<String> {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val file = File(dir, "windows/src/lib/app-icons.ts")
            if (file.exists()) return Regex("""\{ id: '([a-z]+)', title: 'значок::""").findAll(file.readText()).map { it.groupValues[1] }.toList()
            dir = dir.parentFile
        }
        error("app-icons.ts не найден выше ${File("").absolutePath}")
    }

    @Test
    fun `значки и их порядок такие же, как на ПК`() {
        assertEquals(12, pcIconIds().size)
        assertEquals(pcIconIds(), AppIcon.entries.map { it.id })
        assertEquals(AppIcon.Glass, AppIcon.primary)
        assertEquals(AppIcon.Echo, AppIcon.byId("echo"))
        assertEquals(null, AppIcon.byId("nope"))
    }

    @Test
    fun `свежая установка - основной значок, ничего переключать не нужно`() {
        assertEquals(AppIcon.Glass, AppIconLogic.current(fresh()))
        assertTrue(AppIconLogic.steps(AppIcon.Glass, fresh()).let { it.size == 1 && it[0] == (AppIcon.Glass to ENABLED) })
    }

    @Test
    fun `переключение - сначала включить новый, потом выключить старый`() {
        val steps = AppIconLogic.steps(AppIcon.Flat, fresh())
        assertEquals(listOf(AppIcon.Flat to ENABLED, AppIcon.Glass to DISABLED), steps)
    }

    @Test
    fun `выбранный явно побеждает, повторный выбор ничего не делает`() {
        val state = { icon: AppIcon -> if (icon == AppIcon.Flat) ENABLED else if (icon == AppIcon.Glass) DISABLED else DEFAULT }
        assertEquals(AppIcon.Flat, AppIconLogic.current(state))
        assertEquals(emptyList(), AppIconLogic.steps(AppIcon.Flat, state))
    }

    @Test
    fun `возврат на основной после другого - включает основной и выключает чужой`() {
        val state = { icon: AppIcon -> if (icon == AppIcon.Flat) ENABLED else if (icon == AppIcon.Glass) DISABLED else DEFAULT }
        assertEquals(listOf(AppIcon.Glass to ENABLED, AppIcon.Flat to DISABLED), AppIconLogic.steps(AppIcon.Glass, state))
    }

    @Test
    fun `у основного значка имя компонента - MainActivity, как у старой установки, у остальных - icon Имя`() {
        assertEquals("com.folzy.sonar.MainActivity", AppIcon.Glass.aliasClass)
        for (icon in AppIcon.entries.filter { !it.isPrimary }) assertEquals("com.folzy.sonar.icon.${icon.aliasSuffix}", icon.aliasClass)
        assertEquals(AppIcon.entries.size, AppIcon.entries.map { it.aliasClass }.toSet().size)
    }

    @Test
    fun `манифест - алиас на каждый значок, включён только основной, у каждого LAUNCHER`() {
        val aliases = Regex("<activity-alias(.*?)</activity-alias>", RegexOption.DOT_MATCHES_ALL).findAll(manifest).map { it.groupValues[1] }.toList()
        assertEquals(AppIcon.entries.size, aliases.size)
        for (icon in AppIcon.entries) {
            val block = aliases.singleOrNull { "android:name=\"${manifestName(icon)}\"" in it }
            assertNotNull(block, "нет алиаса ${icon.aliasSuffix}")
            assertTrue("android.intent.category.LAUNCHER" in block, "${icon.aliasSuffix}: нет LAUNCHER")
            assertTrue("android:targetActivity=\".SonarActivity\"" in block)
            assertEquals(icon.isPrimary, "android:enabled=\"true\"" in block, "${icon.aliasSuffix}: enabled")
        }
    }

    @Test
    fun `манифест - у самой SonarActivity LAUNCHER нет, ссылки auth, playlist и https остались, фильтра play нет`() {
        val activity = Regex("<activity\\s(.*?)</activity>", RegexOption.DOT_MATCHES_ALL).find(manifest)!!.groupValues[1]
        assertFalse("android.intent.category.LAUNCHER" in activity)
        for (host in listOf("auth", "playlist")) assertTrue("android:scheme=\"sonar\" android:host=\"$host\"" in activity, host)
        // ярлыки и виджет шлют явный intent (`setClass`), внешнему фильтру `sonar://play` взяться не за чем
        assertFalse("android:host=\"play\"" in activity)
        assertTrue("android:name=\".SonarActivity\"" in activity)
        assertTrue("android:pathPattern=\"/p/.*\"" in activity)
    }

    @Test
    fun `манифест - виджет объявлен приёмником с описанием`() {
        assertTrue("android:name=\".features.widget.SonarWidgetReceiver\"" in manifest)
        assertTrue("android.appwidget.action.APPWIDGET_UPDATE" in manifest)
        assertTrue(File(main, "res/xml/sonar_widget_info.xml").exists())
    }

    @Test
    fun `ресурсы - у каждого значка образец и адаптивный значок лаунчера`() {
        for (icon in AppIcon.entries) {
            assertTrue(File(main, "res/drawable-nodpi/icon_preview_${icon.id}.png").exists(), "образец ${icon.id}")
            if (!icon.isPrimary) assertTrue(File(main, "res/mipmap-anydpi/ic_launcher_${icon.id}.xml").exists(), "значок ${icon.id}")
        }
    }

    @Test
    fun `названия значков и строки раздела переведены на все языки`() {
        val keys = AppIcon.entries.map { it.titleKey } + listOf(
            "Значок приложения",
            "Меняет значок на домашнем экране. Лаунчер может на пару секунд перезапуститься. Это нормально",
            "Не получилось сменить значок",
        )
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        for (lang in Lang.entries.filter { it != Lang.Ru }) {
            val text = File(dir, "${lang.code}.json").readText()
            for (key in keys) assertTrue("\"$key\"" in text, "${lang.code}: нет перевода «$key»")
        }
    }
}
