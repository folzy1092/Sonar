package com.folzy.sonar.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.remember
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Classic без обложки остается прежним. Настраиваемые поверхности рассчитывает MobileSurfacePalette.

/** Токены темы — `ThemeTokens` из Palette.swift (RGB 0–255 там, `Color` здесь). */
data class ThemeTokens(
    val bg: Color,
    /** Поверхность 0 — между фоном и первой поверхностью. */
    val s0: Color,
    val s1: Color,
    val s2: Color,
    val s3: Color,
    val border: Color,
    val text: Color,
    val t2: Color,
    val t3: Color,
    val accent: Color,
    /** Текст и значки на акценте. */
    val ink: Color,
    /** Подкраска верха страницы. */
    val tint: Color,
    /** Свечение за обложкой. */
    val glow: Color,
    /** Дорожка прогресса. */
    val track: Color,
    /** Прозрачность мягкого акцента (`--accent-soft`). */
    val softAlpha: Float,
    /** Обложка почти серая — тема монохромная (акцент белый). */
    val mono: Boolean,
    /** Светлая тема. */
    val light: Boolean,
    /** Цвет наведения, нажатия и подложки (белый в тёмной, чёрный в светлой). */
    val wash: Color,
    /** Значок заглушки обложки. */
    val phInk: Color,
) {
    companion object {
        /** Тёмная, «Классика», монохром — `LookInputs()` по умолчанию без обложки. */
        val dark = ThemeTokens(
            bg = Color(0xFF0E0E0E),
            s0 = Color(0xFF131313),
            s1 = Color(0xFF171717),
            s2 = Color(0xFF222222),
            s3 = Color(0xFF2B2B2B),
            border = Color(0xFF262626),
            text = Color(0xFFF5F5F5),
            t2 = Color(0xFFB1B1B1),
            t3 = Color(0xFF929292),
            accent = Color(0xFFEEEEEE),
            ink = Color(0xFF0D0D0D),
            tint = Color(0xFF161616),
            glow = Color(0xFF9E9E9E),
            track = Color(0xFF2B2B2B),
            softAlpha = 0.12f,
            mono = true,
            light = false,
            wash = Color(0xFFFFFFFF),
            phInk = Color(0xFF929292),
        )
    }
}

/** Прозрачность наведения, нажатия и подложки (`Palette.washAlpha`, тёмная тема). */
data class WashAlpha(val hover: Float, val press: Float, val plate: Float) {
    companion object {
        fun of(light: Boolean) = if (light) WashAlpha(0.055f, 0.1f, 0.035f) else WashAlpha(0.07f, 0.14f, 0.04f)
    }
}

val LocalThemeTokens = staticCompositionLocalOf { ThemeTokens.dark }

/** Как `Theme` на iPhone: `Theme.background`, `Theme.raised`, `Theme.text` … читают токены текущей темы. */
object Theme {
    val tokens: ThemeTokens
        @Composable @ReadOnlyComposable get() = LocalThemeTokens.current

    val background: Color @Composable @ReadOnlyComposable get() = tokens.bg
    val surface0: Color @Composable @ReadOnlyComposable get() = tokens.s0
    val surface: Color @Composable @ReadOnlyComposable get() = tokens.s1

    /** Круглые кнопки, капсулы, плашки — поверхность 2. */
    val raised: Color @Composable @ReadOnlyComposable get() = tokens.s2
    val raisedHigh: Color @Composable @ReadOnlyComposable get() = tokens.s3
    val text: Color @Composable @ReadOnlyComposable get() = tokens.text
    val textSecondary: Color @Composable @ReadOnlyComposable get() = tokens.t2.copy(alpha = 0.85f)
    val textTertiary: Color @Composable @ReadOnlyComposable get() = tokens.t3.copy(alpha = 0.75f)
    val line: Color @Composable @ReadOnlyComposable get() = tokens.text.copy(alpha = 0.08f)
    val border: Color @Composable @ReadOnlyComposable get() = tokens.border
    val accent: Color @Composable @ReadOnlyComposable get() = tokens.accent

    /** Текст и значки на акценте. */
    val accentInk: Color @Composable @ReadOnlyComposable get() = tokens.ink

    /** Мягкий акцент: мини-плеер, выбранное. */
    val accentSoft: Color @Composable @ReadOnlyComposable get() = tokens.accent.copy(alpha = tokens.softAlpha)
    val tint: Color @Composable @ReadOnlyComposable get() = tokens.tint
    val glow: Color @Composable @ReadOnlyComposable get() = tokens.glow
    val track: Color @Composable @ReadOnlyComposable get() = tokens.track

    /** Наведение / нажатие / подложка. */
    val card: Color @Composable @ReadOnlyComposable
        get() = tokens.wash.copy(alpha = WashAlpha.of(tokens.light).hover)
    val cardPressed: Color @Composable @ReadOnlyComposable
        get() = tokens.wash.copy(alpha = WashAlpha.of(tokens.light).press)
    val plate: Color @Composable @ReadOnlyComposable
        get() = tokens.wash.copy(alpha = WashAlpha.of(tokens.light).plate)
    val placeholderInk: Color @Composable @ReadOnlyComposable get() = tokens.phInk

    /** Затемнение под текст на картинках: в светлой теме — светлое. */
    val scrim: Color @Composable @ReadOnlyComposable get() = if (tokens.light) Color.White else Color.Black

    // Theme.danger / Theme.success на iPhone — те же числа (red 1.0 .55 .6, green .42 .86 .56)
    val danger = Color(red = 1.0f, green = 0.55f, blue = 0.6f)
    val success = Color(red = 0.42f, green = 0.86f, blue = 0.56f)

    val cardRadius: Dp = 18.dp
    /** Theme.gutter iPhone (16) — отступ карточек; поле экрана компактного вида — `Sp.gutter`. */
    val gutter: Dp = 16.dp
}

/** Тема на токенах; Material 3 — только база (состояния, ripple, текстовые поля), вид свой. */
@Composable
fun SonarTheme(tokens: ThemeTokens? = null, content: @Composable () -> Unit) {
    val look = rememberMobileLook()
    val light = when (look.text(MobileLook.MODE)) { "system" -> !isSystemInDarkTheme(); "light" -> true; else -> false }
    val preset = if (look.flag(MobileLook.TRACK_COLOR)) "neutral" else look.text(MobileLook.PRESET)
    val style = look.text(MobileLook.STYLE)
    val tint = look.text(MobileLook.TINT)
    val strength = look.text(MobileLook.STRENGTH)
    val selected = tokens ?: remember(light, preset, style, tint, strength) { mobileTokens(light, preset, style, tint, strength) }
    CompositionLocalProvider(LocalMobileLook provides look, LocalTypeGrid provides rememberTypeGrid(),
        LocalLibraryDensity provides rememberLibraryDensity()) { SonarPalette(selected, content) }
}

@Composable
internal fun SonarPalette(tokens: ThemeTokens, content: @Composable () -> Unit) {
    val scheme = if (tokens.light) lightColorScheme(
        primary = tokens.accent, onPrimary = tokens.ink, background = tokens.bg, onBackground = tokens.text,
        surface = tokens.s1, onSurface = tokens.text, surfaceVariant = tokens.s2, onSurfaceVariant = tokens.t2,
        outline = tokens.border, error = Color(0xFFAD293D),
    ) else darkColorScheme(
        primary = tokens.accent,
        onPrimary = tokens.ink,
        background = tokens.bg,
        onBackground = tokens.text,
        surface = tokens.s1,
        onSurface = tokens.text,
        surfaceVariant = tokens.s2,
        onSurfaceVariant = tokens.t2,
        outline = tokens.border,
        error = Theme.danger,
    )
    CompositionLocalProvider(
        LocalThemeTokens provides tokens,
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
