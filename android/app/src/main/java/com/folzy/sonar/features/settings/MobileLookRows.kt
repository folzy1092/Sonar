package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.*

private val modes = listOf("dark" to "Тёмная", "light" to "Светлая", "system" to "Как в системе")
private val tabs = listOf("standard" to "Стандартный", "rounded" to "Закруглённый", "floating" to "Плавающий", "compact" to "Компактный")
private val miniArt = listOf("cover_color" to "Цвет обложки", "cover" to "Сама обложка", "theme" to "Цвет темы")
private val covers = listOf("circle" to "Круг", "rounded" to "Закруглённая", "hidden" to "Скрыть")
private val corners = listOf("none" to "Нет", "soft" to "Мягкое", "rounded" to "Среднее", "pill" to "Круглое")
private val progress = listOf("line" to "Линия внизу", "fill" to "Заливка фона", "ring" to "Кольцо на обложке")
private val presets = listOf("minimal" to "Тихий", "capsule" to "Капсула", "deck" to "Лента", "standard" to "Обложка")
private val swatches = listOf("track" to "Под трек", "neutral" to "Neutral", "amoled" to "AMOLED") +
    mobileSwatches.keys.map { it to it.replaceFirstChar(Char::uppercaseChar) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChoiceRow(title: String, icon: Int, options: List<Pair<String, String>>, selected: String,
                      fallback: String = "Свой", onPick: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    LinkRow(icon, t(title), t(options.find { it.first == selected }?.second ?: fallback), { open = true })
    if (open) ModalBottomSheet(onDismissRequest = { open = false }, containerColor = Theme.background) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup().padding(bottom = Sp.s4)) {
            Text(t(title), style = TypeScale.sub.style(), color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2).semantics { heading() })
            for ((id, label) in options) {
                val on = selected == id
                Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { onPick(id); open = false }
                    .heightIn(min = 48.dp).padding(horizontal = Sp.gutter), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = on, onClick = null)
                    Spacer(Modifier.width(Sp.s3))
                    Text(t(label), style = TypeScale.body.style(), color = Theme.text)
                }
            }
        }
    }
}

/** Equal-width native tiles; a narrow or enlarged layout wraps labels instead of truncating the choice. */
@Composable
internal fun ChoiceTiles(
    options: List<Pair<String, String>>, selected: String,
    icons: List<Int> = emptyList(), subtitles: List<String> = emptyList(),
    disabled: Set<String> = emptySet(), onPick: (String) -> Unit,
) {
    val columns = if (options.size == 3 && LocalDensity.current.fontScale <= 1.2f) 3 else 2
    Column(Modifier.fillMaxWidth().padding(Sp.s2).selectableGroup(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        for (pair in options.chunked(columns)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for ((id, label) in pair) {
                val on = id == selected
                val index = options.indexOfFirst { it.first == id }
                val enabled = id !in disabled
                val ink = if (!enabled) Theme.textTertiary else if (on) Theme.text else Theme.textSecondary
                Column(Modifier.weight(1f).background(if (on) Theme.raisedHigh else Theme.raised, RoundedCornerShape(22.dp))
                    .selectable(on, enabled = enabled, role = Role.RadioButton) { onPick(id) }.heightIn(min = 80.dp).padding(Sp.s2),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
                    icons.getOrNull(index)?.let { Icon(painterResource(it), null, tint = ink, modifier = Modifier.size(28.dp)) }
                    Text(t(label), style = TypeScale.small.style(), color = ink, textAlign = TextAlign.Center)
                    subtitles.getOrNull(index)?.let {
                        Text(t(it), style = TypeScale.meta.style(), color = Theme.textSecondary, textAlign = TextAlign.Center)
                    }
                }
            }
            if (pair.size < columns) Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
internal fun LookThemeRows() {
    val look = LocalMobileLook.current
    SettingsSection(t("Тема")) {
        ChoiceTiles(modes, look.text(MobileLook.MODE), listOf(R.drawable.ic_moon, R.drawable.ic_sun, R.drawable.ic_contrast)) { look.set(MobileLook.MODE, it) }
    }
}

@Composable
internal fun LookColorRows() {
    val look = LocalMobileLook.current
    SettingsSection(t("Цвет")) {
        ColorTiles(look)
        if (look.flag(MobileLook.TRACK_COLOR)) ChoiceRow("Сила темы под обложку", R.drawable.ic_contrast,
            listOf("weak" to "Слабо","medium" to "Средне","strong" to "Сильно"),look.text(MobileLook.STRENGTH)) {
            look.set(MobileLook.STRENGTH,it)
        }
        val cover = look.flag(MobileLook.TRACK_COLOR)
        val tints = listOf("calm" to "Спокойно","full" to "Весь интерфейс") + if (cover) listOf("duo" to "Два цвета") else emptyList()
        val tint = look.text(MobileLook.TINT).let { if (!cover && it == "duo") "full" else it }
        ChoiceRow("Подкраска",R.drawable.ic_palette,tints,tint) { look.set(MobileLook.TINT,it) }
    }
}

@Composable
internal fun LookBackgroundRows() {
    val look = LocalMobileLook.current
    SettingsCard {
        val background = look.text(MobileLook.BACKDROP)
        val choosePhoto = rememberBackdropPicker()
        ChoiceRow("Фон", R.drawable.ic_image_plus, listOf("standard" to "Стандартный") + miniArt.filter { it.first != "theme" } +
            listOf("custom" to "Свой"), background) {
            if (it == "custom") choosePhoto.select() else look.set(MobileLook.BACKDROP, it)
        }
        if (background == "custom") ActionRow(t("Другая картинка"), choosePhoto.replace,
            enabled = !choosePhoto.busy, busy = choosePhoto.busy)
        if (background == "custom" || background == "cover") {
            BackdropSlider("Затемнение",MobileLook.DIM)
            if (android.os.Build.VERSION.SDK_INT >= 31) BackdropSlider("Размытие",MobileLook.BLUR)
        }
    }
}

@Composable
internal fun LookCornerRow() {
    val look = LocalMobileLook.current
    ChoiceRow("Скругление", R.drawable.ic_square, corners, look.mini.corners) { look.set(MobileLook.CORNERS, it) }
}

@Composable
internal fun MotionRow() {
    val look = LocalMobileLook.current
    ToggleRow(R.drawable.ic_wave, t("Анимации"),
        if (look.flag(MobileLook.MOTION)) t("Переходы, листы, списки") else t("Только короткие переходы"), look.flag(MobileLook.MOTION), onChange = { look.set(MobileLook.MOTION, it) })
}

@Composable
internal fun TabLookRows() {
    val look = LocalMobileLook.current
    SettingsSection(t("Стиль вкладок")) {
        ChoiceTiles(tabs, look.text(MobileLook.TAB),
            listOf(R.drawable.ic_tab_standard, R.drawable.ic_tab_rounded, R.drawable.ic_capsule, R.drawable.ic_dash),
            listOf("Во всю ширину у края", "Во всю ширину, углы сверху", "Парящая капсула", "Узкая капсула, только значки")) { look.set(MobileLook.TAB, it) }
        RowDivider()
        com.folzy.sonar.app.root.TabStylePreview()
        ToggleRow(R.drawable.ic_palette, t("Подстраивать вкладки"),
            if (look.flag(MobileLook.ADAPT)) t("Панель в цвет темы") else t("Панель цвета поверхности"), look.flag(MobileLook.ADAPT), onChange = { look.set(MobileLook.ADAPT, it) })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MiniLookRows() {
    val look = LocalMobileLook.current
    val mini = look.mini
    var showProgress by rememberSaveable { mutableStateOf(false) }
    val bits = MobileLook.flags(mini.progress)
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        LiveMiniPreview()
        SettingsCard {
            val preset = MobileLook.presets.entries.firstOrNull { it.value == mini }?.key.orEmpty()
            ChoiceTiles(presets, preset, listOf(R.drawable.ic_square, R.drawable.ic_capsule, R.drawable.ic_layers, R.drawable.ic_pic)) {
                look.apply(MobileLook.presets.getValue(it).fields())
            }
        }
        SettingsCard {
            ChoiceRow("Фон", R.drawable.ic_palette, miniArt, mini.art) { look.set(MobileLook.ART, it) }
            val title = if (bits.isEmpty()) t("Нет") else progress.filter { it.first in bits }.map { t(it.second) }.joinToString(", ")
            LinkRow(R.drawable.ic_wave, t("Индикаторы прогресса"), title, { showProgress = true })
            ChoiceRow("Форма обложки", R.drawable.ic_square, covers, mini.shape) { look.set(MobileLook.SHAPE, it) }
            ChoiceRow("Скругление границ", R.drawable.ic_square, corners, mini.corners) { look.set(MobileLook.CORNERS, it) }
        }
    }
    if (showProgress) ModalBottomSheet(onDismissRequest = { showProgress = false }, containerColor = Theme.background) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = Sp.s4)) {
            Text(t("Индикаторы прогресса"), style = TypeScale.sub.style(), color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2).semantics { heading() })
            ActionRow(t("Нет"), { look.set(MobileLook.PROGRESS, "none"); showProgress = false })
            for ((flag, label) in progress) {
                ToggleRow(R.drawable.ic_wave, t(label), null, flag in bits, onChange = {
                    look.set(MobileLook.PROGRESS, MobileLook.toggle(mini.progress, flag))
                })
            }
        }
    }
}

@Composable
private fun BackdropSlider(title: String, key: String) {
    val look = LocalMobileLook.current
    val current = look.number(key)
    val limit = MobileLook.ranges.getValue(key)
    var draft by remember(current) { mutableFloatStateOf(current.toFloat()) }
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s4)) {
        Text(t(title) + ": " + draft.toInt() + (if(key == MobileLook.DIM) "%" else ""), style = TypeScale.body.style(), color = Theme.text)
        Slider(value = draft, onValueChange = { draft = it }, valueRange = limit.first.toFloat()..limit.last.toFloat(),
            steps = limit.last / (if (key == MobileLook.DIM) 5 else 1) - 1,
            onValueChangeFinished = { look.set(key, draft.toInt()) })
    }
}

@Composable
private fun ColorTiles(look: MobileLookState) {
    val selected = if (look.flag(MobileLook.TRACK_COLOR)) "track" else look.text(MobileLook.PRESET)
    val light = Theme.tokens.light
    val style = look.text(MobileLook.STYLE)
    val track = com.folzy.sonar.features.player.playerSurfaceTint(com.folzy.sonar.features.player.PlayerSurfaceRole.Context)
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(Sp.s2)) {
        val columns = (maxWidth.value / (70f * scale)).toInt().coerceIn(2, 4)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for (row in swatches.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                    for ((id, label) in row) {
                        val on = selected == id
                        val palette = remember(light, style, id) { mobileTokens(light, id, style, "full", "medium") }
                        val shape = RoundedCornerShape(16.dp)
                        Column(Modifier.weight(1f).clip(shape)
                            .background(if (on) Theme.raisedHigh else Theme.raised.copy(alpha = .6f))
                            .border(1.5.dp, if (on) Theme.accent.copy(alpha = .7f) else Color.Transparent, shape)
                            .selectable(on, role = Role.RadioButton) {
                                if (id == "track") look.set(MobileLook.TRACK_COLOR, true)
                                else look.apply(mapOf(MobileLook.TRACK_COLOR to false, MobileLook.PRESET to id))
                            }.heightIn(min = 70.dp).padding(vertical = Sp.s2),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterVertically)) {
                            Row(horizontalArrangement = Arrangement.spacedBy((-7).dp)) {
                                Box(Modifier.size(22.dp).background(if (id == "track") track else palette.accent, CircleShape))
                                Box(Modifier.size(22.dp).background(if (id == "track") Theme.background else palette.bg, CircleShape)
                                    .border(1.dp, Theme.line, CircleShape))
                            }
                            Text(t(label), color = if (on) Theme.text else Theme.textSecondary,
                                style = TypeScale.meta.style(), textAlign = TextAlign.Center)
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

internal fun lookLabel(key: String, value: String): String {
    val options = when (key) {
        MobileLook.MODE -> modes
        MobileLook.PRESET -> swatches
        MobileLook.STRENGTH -> listOf("weak" to "Слабо", "medium" to "Средне", "strong" to "Сильно")
        MobileLook.TINT -> listOf("calm" to "Спокойно", "full" to "Весь интерфейс", "duo" to "Два цвета")
        MobileLook.STYLE -> listOf("classic" to "Классика", "echo" to "Эхо", "signal" to "Сигнал", "edge" to "Грань",
            "tactile" to "Тактиль", "monolith" to "Монолит")
        MobileLook.BACKDROP -> miniArt + listOf("standard" to "Стандартный", "custom" to "Свой")
        MobileLook.CORNERS -> corners
        MobileLook.TAB -> tabs
        MobileLook.ART -> miniArt
        MobileLook.SHAPE -> covers
        "appearance.glass_type" -> com.folzy.sonar.features.player.GlassFinish.entries.map { it.raw to it.title }
        MobileLook.PROGRESS -> return if (value == "none") t("Нет") else progress
            .filter { it.first in MobileLook.flags(value) }.joinToString(", ") { t(it.second) }
        else -> emptyList()
    }
    return t(options.firstOrNull { it.first == value }?.second ?: value)
}
