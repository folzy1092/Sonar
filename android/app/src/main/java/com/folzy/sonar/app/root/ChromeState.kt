package com.folzy.sonar.app.root

import androidx.annotation.DrawableRes
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import kotlin.math.max

// Правила нижней панели — порт ios/Sonar/App/ChromeState.swift и BottomChrome (RootView.swift): менять в обоих
// местах (iOS ChromeState.swift). Чистая логика без Compose: состояние неизменяемое, каждое действие возвращает
// новое (`ChromeController` в RootScreen.kt публикует только видимые поля). Без `toTopCollapsed` / `holdCollapsed`
// (IOS_COMPACT Э4 п. 3): тап по левому кругу свёрнутой панели только разворачивает её.

/** Вкладки нижней панели (SPEC §4.5): Главная · Медиатека · Поиск · Профиль. */
enum class Tab(@DrawableRes val icon: Int, @DrawableRes val iconFill: Int) {
    home(R.drawable.ic_home, R.drawable.ic_home_fill),
    library(R.drawable.ic_library, R.drawable.ic_library_fill),
    search(R.drawable.ic_search, R.drawable.ic_search_fill),

    /** Профиль — шестигранник настроек, как на iPhone. */
    profile(R.drawable.ic_settings, R.drawable.ic_settings_fill),
    ;

    /** Переведённое название; строка-ключ задана литералом в каждой ветке, чтобы её видел сборщик словарей. */
    val title: String
        get() = when (this) {
            home -> t("Главная")
            library -> t("Медиатека")
            search -> t("Поиск")
            profile -> t("Профиль")
        }
}

/**
 * Свёрнут ли таб-бар с мини-плеером. Экраны-списки сообщают смещение прокрутки (в dp); вниз больше 24 — свернуть,
 * вверх больше 24 или у верхнего края — развернуть. Гистерезис: мелкие подёргивания пальца ничего не переключают.
 */
data class ChromeState(
    val tab: Tab = Tab.home,
    /** Чего просит прокрутка; видимую форму панели даёт [ChromeLayout.isCollapsed]. */
    val collapsed: Boolean = false,
    /** Открыт вложенный экран (плейлист, альбом…): прокрутка панель не трогает. Ставит корень по глубине стека. */
    val nested: Boolean = false,
    /** Откуда считаем путь пальца с последнего переключения. */
    val anchor: Float = 0f,
    /** Развернули кнопкой посреди списка — опору ставим там, где палец двинется дальше. */
    val reanchor: Boolean = false,
) {
    fun scrolled(offset: Float): ChromeState {
        if (nested) return this
        if (reanchor) return copy(reanchor = false, anchor = offset)
        if (offset <= 0f) return copy(collapsed = false, anchor = 0f)
        val delta = offset - anchor
        return when {
            !collapsed && delta > THRESHOLD -> copy(collapsed = true, anchor = offset)
            collapsed && delta < -THRESHOLD -> copy(collapsed = false, anchor = offset)
            // продолжаем в ту же сторону — опора едет за пальцем
            (if (collapsed) offset > anchor else offset < anchor) -> copy(anchor = offset)
            else -> this
        }
    }

    /** Внутренняя опора прокрутки не является состоянием экрана. */
    internal fun presentation() = ChromePresentation(tab, collapsed, nested)

    /** Видимая форма панели при этом состоянии (см. [ChromeLayout.isCollapsed]). */
    fun isCollapsed(hasMini: Boolean): Boolean = ChromeLayout.isCollapsed(collapsed, hasMini, nested)

    /** Тап по значку вкладки: новое состояние и просьба прокрутить текущую вкладку к началу. */
    fun tapped(tab: Tab, hasMini: Boolean): TapResult = when (TabTap.of(tab, this.tab, isCollapsed(hasMini))) {
        TabTap.select -> TapResult(select(tab), toTop = false)
        TabTap.toTop -> TapResult(this, toTop = true)
        TabTap.expand -> TapResult(expand(), toTop = false)
    }

    fun expand(): ChromeState = copy(collapsed = false, reanchor = true)

    /** Новая вкладка — панель развёрнута. */
    fun select(tab: Tab): ChromeState = copy(tab = tab).expand()

    fun withNested(value: Boolean): ChromeState {
        if (value == nested) return this
        return copy(nested = value, reanchor = reanchor || !value)
    }

    companion object {
        /** Сколько dp пути пальца переключают панель. */
        const val THRESHOLD = 24f
    }
}

/** Только то, что может изменить интерфейс: смену опоры гистерезиса Compose не наблюдает. */
internal data class ChromePresentation(val tab: Tab, val collapsed: Boolean, val nested: Boolean) {
    fun isCollapsed(hasMini: Boolean): Boolean = ChromeLayout.isCollapsed(collapsed, hasMini, nested)
}

/** Итог тапа по вкладке: новое состояние панели и нужно ли вернуть список к началу. */
data class TapResult(val state: ChromeState, val toTop: Boolean)

/**
 * Что делает тап по значку вкладки. Тап по текущей вкладке — к её началу; левый круг свёрнутой панели **только
 * разворачивает** её — без перехода и прокрутки (IOS_COMPACT Э4 п. 3).
 */
enum class TabTap {
    select,
    toTop,
    expand,
    ;

    companion object {
        fun of(tab: Tab, current: Tab, collapsed: Boolean): TabTap = when {
            tab != current -> select
            collapsed -> expand
            else -> toTop
        }
    }
}

/** Размеры и правила нижней панели — `BottomChrome` iPhone, значения в dp. */
object ChromeLayout {
    const val BAR_HEIGHT = 52f
    const val CIRCLE = 52f
    const val MINI_HEIGHT = 56f
    const val GAP = 6f

    /** Поля панели от краёв экрана. */
    const val EDGE = 16f

    /** Отступ панели от нижней границы безопасной зоны. */
    const val EDGE_PADDING = 2f

    /** Высота области панели: таб-бар + зазор + мини-плеер. */
    const val TOTAL_HEIGHT = BAR_HEIGHT + GAP + MINI_HEIGHT

    /** Свёрнута ли панель: прокрутка просит, есть мини-плеер и экран — корень вкладки. */
    fun isCollapsed(requested: Boolean, hasMini: Boolean, nested: Boolean): Boolean =
        requested && hasMini && !nested

    /** Сколько панель занимает снизу (без отступа от края) — для нижнего отступа списков. */
    fun visibleHeight(hasMini: Boolean, collapsed: Boolean, nested: Boolean = false): Float = when {
        // Со звуком на вложенном экране видны и вкладки, и мини-плеер над ними.
        nested -> if (hasMini) TOTAL_HEIGHT else 0f
        !hasMini -> BAR_HEIGHT
        collapsed -> CIRCLE
        else -> BAR_HEIGHT + GAP + MINI_HEIGHT
    }
}

/** Смещение прокрутки из дельт, которые потратил список: от верха, не меньше нуля. */
object ScrollOffset {
    fun advance(offset: Float, consumedY: Float): Float = max(0f, offset - consumedY)
}
