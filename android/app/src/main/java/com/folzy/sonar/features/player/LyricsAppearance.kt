package com.folzy.sonar.features.player

import kotlin.math.abs
import kotlin.math.max

/** Имена, порядок и значения из LyricsModels.swift. Показываем только параметры текста текущего плеера. */
internal enum class LyricsOption(
    val key: String, val label: String, val fallback: String, val choices: List<Pair<String, String>>,
) {
    Mode("lyrics.mode", "Режим", "words", listOf("words" to "По словам", "lines" to "По строкам")),
    Size("lyrics.size", "Размер текста", "L", listOf("S", "M", "L", "XL").map { it to it }),
    Style("lyrics.style", "Стиль текста", "blur", listOf(
        "normal" to "Без эффектов", "scale" to "Текущая крупнее", "blur" to "Размытие вокруг",
        "cinema" to "Разреженные буквы", "shift" to "Текущая со сдвигом",
    )),
    Animation("lyrics.animation", "Анимация", "normal", listOf(
        "normal" to "Простая", "fade" to "Затухание", "blur" to "Размытие", "flip3d" to "Поворот в 3D",
        "bounce" to "С отскоком", "wave" to "Волна", "float" to "Всплытие", "drift" to "Наклон",
        "zoom" to "Приближение", "ladder" to "Лесенка",
    ));

    fun read(value: Any?) = choices.firstOrNull { it.first == value }?.first ?: fallback
    fun title(value: String) = choices.firstOrNull { it.first == value }?.second ?: choices.first { it.first == fallback }.second

    // В Android V2 первое допустимое значение задаёт умолчание. В меню размеры всегда идут от S к XL.
    fun profileValues() = (listOf(fallback) + choices.map { it.first }).distinct().joinToString(" ")
}

internal data class LyricsAppearance(
    val mode: String = "words",
    val size: String = "L",
    val style: String = "blur",
    val animation: String = "normal",
) {
    fun font(width: Float): Float = LyricsPaneLogic.fontSize(width) * when (size) {
        "S" -> .625f
        "M" -> .8f
        "XL" -> 1.25f
        else -> 1f
    }

    val spacing: Float get() = if (style == "cinema") .02f else 0f
    val byWord: Boolean get() = mode == "words"

    /** Модель LyricsMotion.lineLook. При ручной прокрутке и выделении строк все эффекты отключены. */
    fun line(delta: Int, synced: Boolean, motion: Boolean): LyricTransform {
        val alpha = LyricsPaneLogic.lineAlpha(delta, synced)
        if (!motion || !synced) return LyricTransform(alpha, duration = 0)
        val active = delta == 0
        val distance = abs(delta)
        val basic = LyricsPaneLogic.lineLook(delta, true)
        val base = when (style) {
            "scale" -> if (active) 1.08f else max(.74f, 1f - .07f * distance)
            "blur" -> basic.scale
            "cinema" -> if (active) 1.04f else .95f
            "shift" -> if (active) 1.04f else .96f
            else -> 1f
        }
        var dx = if (active && style == "shift") 14f else 0f
        val blur = when {
            style == "blur" -> basic.blur
            active -> 0f
            animation == "blur" -> if (distance == 1) 2.6f else 5.5f
            animation == "float" -> 1.5f
            animation == "zoom" && distance >= 2 -> 2.2f
            else -> 0f
        }
        fun side(next: Float, past: Float) = if (active) 0f else if (delta > 0) next else past
        var dy = side(3f, -3f)
        var rx = 0f
        var rz = 0f
        val scale = when (animation) {
            "flip3d" -> {
                rx = if (distance == 1) side(10f, -8f) else side(16f, -14f)
                if (active) 1.03f else .98f
            }
            "bounce" -> if (active) 1.036f else if (distance == 1) .985f else .965f
            "wave" -> {
                if (distance == 1) rz = side(.5f, -.5f) else dy = side(6f, -5f)
                if (active) 1.028f else .985f
            }
            "float" -> {
                dy = if (active) -1f else if (distance == 1) side(4f, -4f) else side(7f, -6f)
                if (active) 1.032f else .985f
            }
            "drift" -> {
                if (distance == 1) { dx += side(3f, -2f); rz = side(-2f, 1.5f) }
                if (active) 1.028f else .985f
            }
            "zoom" -> if (active) 1.042f else if (distance == 1) .97f else max(.92f, 1f - .02f * distance)
            "blur" -> if (active) 1.032f else .98f
            else -> { dy = 0f; 1f }
        }
        val duration = when (animation) {
            "normal", "ladder" -> if (style == "normal") 868 else 700
            "fade" -> 924
            "float" -> 952
            "bounce" -> 868
            else -> 1092
        }
        // При профиле «Размытие вокруг» у Zoom остаётся собственное изменение масштаба.
        val useBase = (style == "scale" || style == "blur") && animation != "zoom"
        return LyricTransform(alpha, if (useBase) base else base * scale, blur,
            dx, dy, rx, rz, duration, animation == "bounce", animation == "ladder")
    }
}

internal data class LyricTransform(
    val alpha: Float, val scale: Float = 1f, val blur: Float = 0f,
    val dx: Float = 0f, val dy: Float = 0f, val rx: Float = 0f, val rz: Float = 0f,
    val duration: Int, val bounce: Boolean = false, val ladder: Boolean = false,
) {
    /** Задержка соседних строк только на шаг вперёд, без пролёта после поиска или перемотки. */
    fun ladderStep(before: Int, after: Int): Int =
        if (ladder && before == after + 1) after.coerceIn(0, 4) else 0
}
