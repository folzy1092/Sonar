package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.app.root.ChromeLayout
import com.folzy.sonar.app.root.LocalSettingsPlayer
import com.folzy.sonar.app.root.MiniPlayer
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.player.*
import com.folzy.sonar.ui.components.LocalCoverMotion
import com.folzy.sonar.ui.theme.*

private val styles = listOf("standard" to "Обычный", "vinyl" to "Пластинка", "large" to "Большой")
private val backgrounds = listOf("none" to "Без фона", "cover_blur" to "Размытая обложка", "cover_color" to "Цвет обложки")
private val alignments = listOf("left" to "Слева", "center" to "По центру", "right" to "Справа")
private val sliders = listOf("normal" to "Обычный", "thin" to "Тонкий", "smooth" to "Плавный",
    "wavy" to "Волнистый", "wave_bars" to "Волновой")
private val buttons = listOf("circle" to "Круг", "square" to "Квадрат", "clean" to "Без фона")

@Composable
internal fun LiveMiniPreview() {
    val controls = LocalSettingsPlayer.current
    val state = controls?.mini
    if (controls == null || state == null) {
        HintCard(R.drawable.ic_play, t("Включи любой трек, и здесь появится живой мини-плеер"))
    } else {
        // Не регистрируем второй источник анимации раскрытия на том же ref.
        CompositionLocalProvider(LocalCoverMotion provides null) {
            MiniPlayer(state, compact = false, onOpen = controls.open, onToggleLike = controls.like,
                onTogglePlay = controls.play, modifier = Modifier.fillMaxWidth().height(ChromeLayout.MINI_HEIGHT.dp))
        }
    }
}

@Composable
private fun PlayerPreview() {
    val controls = LocalSettingsPlayer.current
    val song = controls?.mini
    val look = LocalMobileLook.current
    val style = look.text(MobileLook.PLAYER_STYLE)
    val background = if (style == "large") "cover_blur" else look.text(MobileLook.PLAYER_BG)
    val fill = if (background == "cover_color") playerSurfaceTint(PlayerSurfaceRole.Queue) else Theme.surface
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(fill)) {
        if (background == "cover_blur") Box(Modifier.matchParentSize()) { PlayerBlurredBackground() }
        Row(Modifier.padding(Sp.s4), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s4)) {
            val side = 92.dp
            StyledPlayerCover(song?.coverUrl, side, playerCoverRadius(side, if (style == "large") 6.dp else 14.dp),
                song?.isPlaying == true)
            Column(Modifier.weight(1f), horizontalAlignment = playerTitleAlignment(look.text(MobileLook.ALIGN))) {
                Text(song?.title ?: t("Название трека"), color = Theme.text, style = TypeScale.body.style(FontWeight.Bold),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ArtistAvatar(controls?.avatar, 16.dp)
                    Text(song?.artist ?: t("Исполнитель"), color = Theme.textSecondary, style = TypeScale.small.style(),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PreviewTimeline()
                PlayerPlayGlyph(song?.isPlaying == true, 32.dp, 16.dp)
            }
        }
    }
}

@Composable
private fun PreviewTimeline() {
    val song = LocalSettingsPlayer.current?.mini
    PlayerSliderTrack(LocalMobileLook.current.text(MobileLook.SLIDER), song?.progress?.invoke() ?: .4f,
        song?.isPlaying == true, song?.trackRef ?: "sonar")
}

internal fun LazyListScope.playerLookRows() {
    item { PlayerPreview() }
    item {
        val look = LocalMobileLook.current
        val style = look.text(MobileLook.PLAYER_STYLE)
        SettingsSection(t("Стиль плеера")) {
            ChoiceTiles(styles, style, listOf(R.drawable.ic_pic, R.drawable.ic_disc, R.drawable.ic_fullscreen)) {
                look.set(MobileLook.PLAYER_STYLE, it)
            }
            if (style == "large") InfoRow(R.drawable.ic_fullscreen, t("Фон"), t("Обложка на весь экран"))
            else ChoiceRow("Фон плеера", R.drawable.ic_palette, backgrounds, look.text(MobileLook.PLAYER_BG)) {
                look.set(MobileLook.PLAYER_BG, it)
            }
        }
    }
    item { SettingsCard { PlayerMaterialRow() } }
    item {
        val look = LocalMobileLook.current
        SettingsSection(t("Выравнивание названия")) {
            ChoiceTiles(alignments, look.text(MobileLook.ALIGN),
                listOf(R.drawable.ic_text_lines, R.drawable.ic_align_center, R.drawable.ic_align_right)) { look.set(MobileLook.ALIGN, it) }
        }
    }
    item {
        val context = LocalContext.current
        val look = LocalMobileLook.current
        val slider = look.text(MobileLook.SLIDER)
        val playing = LocalSettingsPlayer.current?.mini?.isPlaying == true
        SettingsSection(t("Ползунок")) {
            Column(Modifier.selectableGroup()) {
                for ((id, label) in sliders) {
                    val on = id == slider
                    Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { look.set(MobileLook.SLIDER, id) }
                        .heightIn(min = 56.dp).padding(horizontal = Sp.s4), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.s4)) {
                        Text(t(label), style = TypeScale.body.style(), color = if (on) Theme.text else Theme.textSecondary,
                            modifier = Modifier.weight(1f))
                        Box(Modifier.weight(1f)) { PlayerSliderTrack(id, .45f, on && playing, "sonar") }
                        if (on) Icon(painterResource(R.drawable.ic_check), null, tint = Theme.accent, modifier = Modifier.size(22.dp))
                        else Spacer(Modifier.size(22.dp))
                    }
                }
            }
            RowDivider()
            ToggleRow(R.drawable.ic_wave_line, t("Волна на полосе перемотки"),
                t("Показывать пики звука для локальных файлов. Без анализа останется обычная полоса."),
                WaveformSetting.rememberIsOn(), { WaveformSetting.set(context, it) })
        }
    }
    item {
        val look = LocalMobileLook.current
        SettingsSection(t("Кнопка «играть»")) {
            ChoiceTiles(buttons, look.text(MobileLook.PLAY), listOf(R.drawable.ic_play_circle, R.drawable.ic_square, R.drawable.ic_play)) {
                look.set(MobileLook.PLAY, it)
            }
        }
    }
    item {
        val context = LocalContext.current
        val look = LocalMobileLook.current
        SettingsCard {
            ToggleRow(R.drawable.ic_user, t("Аватарки артистов"), t("Перед именем исполнителя в плеере"),
                look.flag(MobileLook.AVATARS), { look.set(MobileLook.AVATARS, it) })
            RowDivider()
            ToggleRow(R.drawable.ic_user, t("Настоящий артист у перезаливов"),
                t("Если трек залил не автор, в плеере показан настоящий артист, залившего видно мелко"),
                look.flag(MobileLook.REUPLOAD), { look.set(MobileLook.REUPLOAD, it) })
            RowDivider()
            ToggleRow(R.drawable.ic_moon, t("Таймер сна в плеере"),
                t("В меню трека и в листе «Звук»: остановить музыку через время или в конце трека"),
                SleepButtonSetting.rememberIsOn(), { SleepButtonSetting.set(context, it) })
        }
    }
}

internal fun playerLookLabel(key: String, value: String): String {
    val options = when (key) {
        MobileLook.PLAYER_STYLE -> styles
        MobileLook.PLAYER_BG -> backgrounds
        MobileLook.ALIGN -> alignments
        MobileLook.SLIDER -> sliders
        else -> buttons
    }
    return t(options.firstOrNull { it.first == value }?.second ?: value)
}
