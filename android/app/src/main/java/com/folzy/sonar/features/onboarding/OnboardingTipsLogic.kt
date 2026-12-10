package com.folzy.sonar.features.onboarding

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.folzy.sonar.core.onboarding.OnboardingCore
import kotlin.math.abs
import kotlin.math.min

// Логика подсказок первого запуска без Compose-вида (docs/ONBOARDING.md §2 шаг 3) — порт чистых частей
// `ios/Sonar/Features/Onboarding/OnboardingTips.swift` (`TipLayout`, `OnboardingTipText`, `TipTiming`, выбор подсказки в
// `OnboardingTipSpotlight`). Какие подсказки и в каком порядке — `OnboardingCore.nextTip` (через `OnboardingStore.pickTip`);
// здесь — что считается «на экране», где вырез, с какой стороны карточка, какая подсказка на виду. Вид — `OnboardingTips.kt`,
// рамки элементов — `OnboardingTipFrames.kt`. Все размеры здесь — в пикселях окна, кроме явно названных `*_DP`.

/** Паузы и размеры подсказок. */
object TipTiming {
    /** Нет ни одного видимого элемента дольше этого — подсказки заканчиваются (как `noAnchorGrace` на iPhone, `NONE_GRACE_MS` на ПК). */
    const val NO_ANCHOR_GRACE_MS = 1_500L

    /** Анимация появления и смены подсказки: как `easeInOut(0.22)` iPhone. */
    const val FADE_MS = 220

    /** Системный масштаб анимаций «0» («убрать анимации») — подсказки появляются и переезжают без движения. */
    fun animates(animatorDurationScale: Float): Boolean = animatorDurationScale != 0f
}

// Тексты подсказок — ключи словарей (те же, что на ПК: `windows/src/i18n/<язык>/onboarding.ts`); `t(…)` зовёт вид.
object OnboardingTipText {
    fun title(id: String): String = when (id) {
        "search" -> "Поиск"
        "mix" -> "Sonar Mix"
        "library" -> "Любимые и плейлисты"
        "player" -> "Плеер"
        "settings" -> "Настройки"
        "sync" -> "Синк и пульт"
        else -> ""
    }

    fun text(id: String): String = when (id) {
        "search" -> "Ищет сразу по всем подключённым сервисам, результаты идут одним списком."
        "mix" -> "Своя волна под настроение. Дизлайк подсказывает ей, что тебе не подходит."
        "library" -> "Свои списки из разных сервисов. Плейлисты сервисов можно перенести к себе."
        "player" -> "Тексты песен, свой звук для каждого трека и очередь."
        "settings" -> "Качество звука, переходы между треками, тема под обложку и сведение."
        "sync" -> "iPhone и ПК видят одно и то же, а телефон работает пультом для ПК."
        else -> ""
    }

    /** Все ключи словарей, которые подсказки выводят на экран (для проверки переводов). */
    val dictionaryKeys: List<String> =
        OnboardingCore.tipIds.flatMap { listOf(title(it), text(it)) } +
            listOf("Пропустить", "Дальше", "Готово", "{n} из {total}")

    /** «Показать подсказки снова» в «О приложении»: что написано под кнопкой (ключ словаря). Без входа и в офлайне кнопка выключена. */
    fun tipsAgainNote(allowed: Boolean, offline: Boolean): String = when {
        allowed -> "Коротко покажу, что где в приложении"
        offline -> "В офлайн-режиме подсказки не показываются"
        else -> "Подсказки покажутся после входа"
    }
}

/** Рамки, выбор и расположение подсказки. */
object TipLayout {
    /** Допуск при сравнении рамок и границ экрана: субпиксельные сдвиги не считаются «ушёл за край». */
    const val EDGE_TOLERANCE_PX = 1f

    /** Подсказки на элементах нижней панели (вкладки, мини-плеер): они стоят под строкой «над панелью» и в её области. */
    private val chromeTips = setOf("search", "library", "player", "settings")

    /** Рамка элемента целиком видна: без обрезки родителями (прокрутка, клип) — [clipped] совпадает с полной [full]. */
    fun isUnclipped(full: Rect, clipped: Rect): Boolean =
        abs(full.left - clipped.left) <= EDGE_TOLERANCE_PX &&
            abs(full.top - clipped.top) <= EDGE_TOLERANCE_PX &&
            abs(full.right - clipped.right) <= EDGE_TOLERANCE_PX &&
            abs(full.bottom - clipped.bottom) <= EDGE_TOLERANCE_PX

    /** Где элемент подсказки считается видимым: весь экран без строки состояния; не-панельные (Sonar Mix) — ещё и над панелью. */
    fun visibleArea(id: String, screen: Rect, topInset: Float, chromeTop: Float): Rect {
        val top = screen.top + topInset
        val bottom = if (id in chromeTips) screen.bottom else chromeTop.coerceIn(top, screen.bottom)
        return Rect(screen.left, top, screen.right, bottom)
    }

    /** Элемент на экране: рамка не пустая и целиком внутри [area] (допуск [EDGE_TOLERANCE_PX]). Частично ушедший за край — не виден. */
    fun isVisible(rect: Rect, area: Rect): Boolean {
        if (rect.width <= 0f || rect.height <= 0f) return false
        val tolerance = EDGE_TOLERANCE_PX
        return rect.left >= area.left - tolerance && rect.top >= area.top - tolerance &&
            rect.right <= area.right + tolerance && rect.bottom <= area.bottom + tolerance
    }

    /**
     * Рамки из реестра (координаты окна) → координаты слоя подсказок, только видимые. [origin] — левый верх слоя в окне,
     * [screen] — сам слой (от нуля), [chromeTop] — где начинается нижняя панель, в координатах слоя.
     */
    fun visibleFrames(
        frames: Map<String, Rect>,
        origin: Offset,
        screen: Rect,
        topInset: Float,
        chromeTop: Float,
    ): Map<String, Rect> {
        if (screen.width <= 0f || screen.height <= 0f) return emptyMap()
        val result = LinkedHashMap<String, Rect>()
        for ((id, frame) in frames) {
            val local = frame.translate(-origin)
            if (isVisible(local, visibleArea(id, screen, topInset, chromeTop))) result[id] = local
        }
        return result
    }

    /** Вырез: рамка элемента с запасом, но не за краем экрана. */
    fun hole(rect: Rect, screen: Rect, padding: Float): Rect = rect.inflate(padding).intersect(screen)

    /** Скругление выреза: у узкого элемента — капсула, у широкого — не больше [maxRadius]. */
    fun radius(hole: Rect, maxRadius: Float): Float = min(maxRadius, min(hole.width, hole.height) / 2f)

    /** Карточка над вырезом, если он в нижней половине экрана (панель, мини-плеер), иначе под ним. */
    fun cardAbove(hole: Rect, screen: Rect): Boolean = hole.center.y > screen.center.y

    /**
     * Верх карточки высотой [cardHeight]: с предпочитаемой стороны выреза ([cardAbove]) на расстоянии [gap]; не влезает —
     * с другой; не влезает нигде — прижата к краю допустимой полосы [[topLimit], [bottomLimit]] (верх важнее: текст читают сверху).
     * [bottomLimit] — верх нижней панели: карточка под вырезом не закрывает её (над вырезом на самой панели граница не нужна).
     */
    fun cardTop(hole: Rect, screen: Rect, cardHeight: Float, gap: Float, topLimit: Float, bottomLimit: Float): Float {
        val above = hole.top - gap - cardHeight
        val below = hole.bottom + gap
        val fitsAbove = above >= topLimit
        val fitsBelow = below + cardHeight <= bottomLimit
        val goAbove = when {
            cardAbove(hole, screen) -> fitsAbove || !fitsBelow
            else -> !fitsBelow && fitsAbove
        }
        // над вырезом карточка заканчивается выше него — нижнюю границу ей не нужно проверять (вырез на самой панели)
        if (goAbove) return above.coerceAtLeast(topLimit)
        return below.coerceIn(topLimit, (bottomLimit - cardHeight).coerceAtLeast(topLimit))
    }

    /** Ширина карточки: не шире [maxWidth] и не уже экрана с полями [gutter] по бокам. */
    fun cardWidth(screenWidth: Float, gutter: Float, maxWidth: Float): Float =
        min(maxWidth, (screenWidth - gutter * 2f).coerceAtLeast(0f))
}

/** Какая подсказка на виду и «N из M». */
object TipSelection {
    /**
     * Подсказка на экране. Пока её элемент на месте и она не показана, не прыгаем к другой, даже если раньше по порядку
     * появился новый ([current]); иначе — следующая по порядку ядра, чей элемент виден ([visible]).
     */
    fun choose(current: String?, seen: List<String>, visible: Set<String>): String? {
        if (current != null && current !in seen && current in visible) return current
        return OnboardingCore.nextTip(seen) { it in visible }
    }

    /** Сколько подсказок ещё осталось показать (включая текущую): видимые и не показанные. */
    fun remaining(seen: List<String>, visible: Set<String>): Int =
        OnboardingCore.tipIds.count { it in visible && it !in seen }

    /** Номер этой подсказки и всего: «N из M». */
    fun progress(seen: List<String>, visible: Set<String>): Pair<Int, Int> =
        (seen.size + 1) to (seen.size + remaining(seen, visible))

    /** Последняя ли подсказка: на кнопке «Готово» вместо «Дальше». */
    fun isLast(seen: List<String>, visible: Set<String>): Boolean = remaining(seen, visible) <= 1
}
