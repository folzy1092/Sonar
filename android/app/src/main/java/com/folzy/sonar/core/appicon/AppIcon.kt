package com.folzy.sonar.core.appicon

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

// «Значок приложения» (Вид → «Значок приложения»): порт `Core/Settings/AppIcon.swift` iPhone — те же двенадцать id и порядок,
// что на ПК (`windows/src/lib/app-icons.ts`). На iOS значок меняет `setAlternateIconName`, на Android — `activity-alias` в
// манифесте: у каждого значка свой алиас на `SonarActivity`, включён ровно один. Основной («Стекло») назван `.MainActivity` —
// так звалась сама активити до выбора значка, и ярлыки рабочего стола, поставленные старой версией, продолжают работать
// (Samsung и MIUI удаляют ярлык, чьего компонента больше нет); остальные — `com.folzy.sonar.icon.<Имя>`.
// Что выбрано, помнит сам Android (состояние компонента), своей настройки нет — как на iPhone, где выбор помнит система.

enum class AppIcon(val id: String, val aliasSuffix: String, val titleKey: String) {
    Glass("glass", "Glass", "значок::Стекло"),
    Flat("flat", "Flat", "значок::Плоский"),
    Bevel("bevel", "Bevel", "значок::Фаска"),
    Puff("puff", "Puff", "значок::Подушка"),
    Block("block", "Block", "значок::Блок"),
    Echo("echo", "Echo", "значок::Эхо"),
    Well("well", "Well", "значок::Колодец"),
    Chrome("chrome", "Chrome", "значок::Хром"),
    Carved("carved", "Carved", "значок::Вдавленный"),
    Light("light", "Light", "значок::Светлый"),
    Black("black", "Black", "значок::Чёрный"),
    White("white", "White", "значок::Белый"),
    ;

    /** Имя класса алиаса в манифесте (`.MainActivity` у основного, `.icon.Flat` у остальных). */
    val aliasClass: String get() = if (isPrimary) PRIMARY_ALIAS else "$ALIAS_PACKAGE.$aliasSuffix"

    /** Включён в манифесте с самого начала: основной значок, пока ничего не выбирали. */
    val isPrimary: Boolean get() = this == primary

    companion object {
        /** Основной: «Стекло» — тот, что в `launcher_foreground.xml`. */
        val primary: AppIcon = Glass

        private const val ALIAS_PACKAGE = "com.folzy.sonar.icon"
        private const val PRIMARY_ALIAS = "com.folzy.sonar.MainActivity"

        fun byId(id: String?): AppIcon? = entries.firstOrNull { it.id == id }
    }
}

/** Логика выбора значка без Android-контекста: что сейчас включено и что и в каком порядке переключить. */
object AppIconLogic {
    /**
     * Текущий значок по состояниям алиасов (`PackageManager.getComponentEnabledSetting`). Явно включённый побеждает;
     * иначе — тот, что включён манифестом по умолчанию (основной); состояние неизвестно — основной, а не сбой.
     */
    fun current(stateOf: (AppIcon) -> Int): AppIcon {
        AppIcon.entries.firstOrNull { stateOf(it) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED }?.let { return it }
        return AppIcon.primary
    }

    /**
     * Шаги переключения на [target]: сначала включить новый, потом выключить остальные — лаунчер ни на миг не остаётся
     * без значка. Уже выключенные не трогаем лишний раз (каждый вызов может перезапустить лаунчер).
     */
    fun steps(target: AppIcon, stateOf: (AppIcon) -> Int): List<Pair<AppIcon, Int>> {
        val enable = AppIcon.entries.filter { it == target && stateOf(it) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED }
            .map { it to PackageManager.COMPONENT_ENABLED_STATE_ENABLED }
        val disable = AppIcon.entries.filter { it != target && isOn(stateOf(it), it) }
            .map { it to PackageManager.COMPONENT_ENABLED_STATE_DISABLED }
        return enable + disable
    }

    /** Алиас включён: явно, либо по умолчанию из манифеста (там включён только основной). */
    private fun isOn(state: Int, icon: AppIcon): Boolean = when (state) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> icon.isPrimary
        else -> false
    }
}

/** Переключатель значка через `PackageManager`. Лаунчер может перезапуститься — приложение при этом не закрываем. */
class AppIconSwitcher(private val context: Context) {
    private val packageManager: PackageManager get() = context.packageManager

    private fun component(icon: AppIcon) = ComponentName(context.packageName, icon.aliasClass)

    private fun stateOf(icon: AppIcon): Int = packageManager.getComponentEnabledSetting(component(icon))

    /** Какой значок сейчас у приложения. */
    fun current(): AppIcon = AppIconLogic.current(::stateOf)

    /** Включить [icon]; возвращает false, если система отказала (алиас не найден — сборка без этого значка). */
    fun apply(icon: AppIcon): Boolean = runCatching {
        for ((target, state) in AppIconLogic.steps(icon, ::stateOf)) {
            packageManager.setComponentEnabledSetting(component(target), state, PackageManager.DONT_KILL_APP)
        }
    }.isSuccess
}
