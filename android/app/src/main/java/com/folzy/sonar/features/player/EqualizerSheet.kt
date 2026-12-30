package com.folzy.sonar.features.player

import com.folzy.sonar.playback.fx.EqCurve

import com.folzy.sonar.playback.EqChoice
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.community.CommunityEqSnapshot
import com.folzy.sonar.features.settings.CommunityEqScreen
import com.folzy.sonar.features.settings.communityEqCopies
import com.folzy.sonar.features.settings.rememberCommunityEqOwner
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.SharedPrefsSoundStore
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.playback.PlaybackService
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.util.Locale
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.NameDialog
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Лист «Эквалайзер» — порт `EqualizerSheet` iPhone (`ios/Sonar/Features/Settings/Player/AudioSettingsView.swift`): 12 полос
// ±12 дБ — каждая строкой с горизонтальным ползунком (слева частота, справа дБ; середина — 0), сверху кривая АЧХ, пресеты
// чипами («Из сообщества» и «Мои», `audio.eq_presets`; «+» открывает каталог, отдельное сохранение — для личной кривой),
// переключатель вкл / выкл и «Сбросить». Кривая — в `SoundPrefs.setEqGains`: плеер слышит сразу. Логика —
// `EqualizerLogic`. **Менять в обоих местах: iOS, Android.**

private val BandRowHeight = 36.dp
private val FrequencyWidth = 40.dp
private val GainWidth = 44.dp
private val BandsRadius = 26.dp
private val TrackHeight = 4.dp
private val ZeroTickHeight = 14.dp
private val ThumbRadius = 9.dp
private val ActiveThumbRadius = 12.dp
private val PlusSide = 40.dp
private const val DISABLED_ALPHA = 0.4f
private const val BANDS_ALPHA = 0.6f
private const val CHIP_ALPHA = 0.8f
private const val TRACK_ALPHA = 0.08f
private const val FILL_ALPHA = 0.7f

@Composable
fun EqualizerSheet(onDismiss: () -> Unit) {
    PlayerAudioSheet(onDismiss) {
        EqualizerContent()
    }
}

@Composable
internal fun EqualizerContent() {
    val context = LocalContext.current
    val prefs = remember { SoundPrefs.of(context) }
    val presetStore = remember { SharedPrefsSoundStore(context.getSharedPreferences(SoundPrefs.PREFS_NAME, Context.MODE_PRIVATE)) }
    val sound by prefs.state.collectAsState()
    val shown by prefs.profiles.state.collectAsState()
    val mix = shown.compare
    fun usePreset(name: String, values: List<Double>) {
        if (mix != null) prefs.profiles.preview(mix.token) { it.choose(EqChoice(name, EqMath.normalize(values))) }
        else if (prefs.profiles.state.value == shown) prefs.setEqGains(values)
    }
    val local by LocalSettings.values.collectAsState()
    val localPresets = local[EqualizerUserPresets.KEY] as? String
    var mine by remember(localPresets) {
        mutableStateOf(if (localPresets == null) EqualizerUserPresets.load(presetStore) else EqualizerUserPresets.parse(localPresets))
    }
    var naming by remember { mutableStateOf(false) }
    var showCommunity by remember { mutableStateOf(false) }
    val owner = rememberCommunityEqOwner()
    val fromCommunity = communityEqCopies(owner)
    var selectedCommunity by remember(owner) { mutableStateOf<CommunityEqSnapshot?>(null) }
    var active by remember { mutableStateOf<Int?>(null) }
    val gains = sound.eqGains
    val enabled = sound.eqEnabled
    val current = EqualizerLogic.matching(gains, mine)
    val rate by remember { PlaybackService.state.map { it.audioSignal?.sampleRate }.distinctUntilChanged() }
        .collectAsState(initial = PlaybackService.state.value.audioSignal?.sampleRate)
    val curve = remember(gains, enabled, rate) { EqualizerLogic.response(if (enabled) gains else EqMath.flat, rate) }

    fun saveMine(list: List<EqMath.Preset>) {
        mine = list
        EqualizerUserPresets.save(presetStore, list)
        LocalSettings.drop(EqualizerUserPresets.KEY)
    }

    // In the shorter player sheet even the presets/curve scroll away to make all 12 bands reachable.
    Column(
        Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Column(Modifier.padding(horizontal = Sp.s4).background(Theme.raised.copy(alpha = BANDS_ALPHA), RoundedCornerShape(BandsRadius)).padding(vertical = Sp.s2),
            verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Header(
                enabled = enabled,
                canReset = enabled && mix == null && !EqMath.isFlat(gains),
                onToggle = {
                    mix?.let { preview -> prefs.profiles.finish(preview.token, false) }
                    prefs.setEqEnabled(it)
                },
                onReset = {
                    selectedCommunity = null
                    prefs.setEqGains(EqMath.flat)
                },
                modifier = Modifier.padding(horizontal = Sp.gutter),
            )
            Column(Modifier.padding(horizontal = Sp.gutter)) {
                EqualizerCurve(curve, active, enabled, Modifier.fillMaxWidth())
                val hz = if (curve.estimate) t("Расчёт для {rate} Гц", mapOf("rate" to curve.rate.toString()))
                    else t("{f} Гц", mapOf("f" to curve.rate.toString()))
                val gain = t("{gain} дБ", mapOf("gain" to String.format(Locale.getDefault(), "%.1f", curve.headroom)))
                Text(t("Нужный запас") + " " + gain + " · " + hz, style = TypeScale.small.style(), color = Theme.textSecondary)
                if (curve.unavailable.isNotEmpty()) {
                    val muted = curve.unavailable.joinToString(", ") { EqMath.label(EqMath.frequencies[it]) }
                    Text(t("Недоступные полосы") + " · " + muted, style = TypeScale.small.style(), color = Theme.textSecondary)
                }
            }
            val selected = selectedCommunity?.takeIf { it.gains == gains }
            val label = selected?.name ?: current?.let { if (it.builtin) t(it.name) else it.name } ?: t("Свой")
            EqProfileActions(prefs.profiles, shown, label, enabled)
            EqualizerAudition(prefs, sound, shown)
            CommunityPresets(
                presets = fromCommunity,
                selectedId = selected?.id,
                enabled = enabled,
                onOpen = { showCommunity = true },
                onApply = { preset ->
                    if (owner != null) {
                        SonarApp.account.withCurrentOwner(owner.generation) {
                            if (SonarApp.account.user?.id == owner.accountId) {
                                usePreset(preset.name, preset.gains)
                                selectedCommunity = preset
                            }
                        }
                    }
                },
            )
            Presets(
                mine = mine,
                current = current.takeIf { selected == null },
                enabled = enabled,
                onApply = {
                    selectedCommunity = null
                    usePreset(if (it in EqMath.presets) t(it.name) else it.name, it.gains)
                },
                onSave = { naming = true },
                onDelete = { saveMine(EqualizerUserPresets.removing(it.name, mine)) },
            )
        }
        Column(
            Modifier
                .padding(horizontal = Sp.gutter)
                .padding(bottom = Sp.s5)
                .alpha(if (enabled) 1f else DISABLED_ALPHA),
        ) {
            Bands(
                gains = gains,
                response = curve,
                active = active,
                enabled = enabled && mix == null,
                onActive = { active = it },
                onGain = { band, db ->
                    val now = prefs.state.value.eqGains
                    if (db != now[band]) {
                        selectedCommunity = null
                        prefs.setEqGains(EqualizerLogic.withGain(now, band, db))
                    }
                },
            )
        }
        HeadphoneControls(prefs, sound)
        if (!showCommunity && !naming) StereoCheckRow()
    }
    if (showCommunity) CommunityEqScreen(onDismiss = { showCommunity = false })
    if (naming) {
        NameDialog(
            title = t("Сохранить текущий"),
            initial = "",
            confirmLabel = t("Сохранить"),
            message = t("Подвигай полосы и сохрани кривую, и она появится здесь"),
            onConfirm = {
                saveMine(EqualizerUserPresets.adding(it, gains, mine))
                naming = false
            },
            onDismiss = { naming = false },
        )
    }
}

@Composable
private fun Header(enabled: Boolean, canReset: Boolean, onToggle: (Boolean) -> Unit, onReset: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(t("Эквалайзер"), style = TypeScale.sub.style(FontWeight.Bold), color = Theme.text, modifier = Modifier.weight(1f))
        if (canReset) {
            Text(
                text = t("Сбросить"),
                style = TypeScale.body.style(FontWeight.SemiBold),
                color = Theme.accent,
                modifier = Modifier.pressable(scale = 0.94f, onClick = onReset).padding(horizontal = Sp.s2, vertical = Sp.s2),
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Theme.accentInk,
                checkedTrackColor = Theme.accent,
                checkedBorderColor = Theme.accent,
                uncheckedThumbColor = Theme.textSecondary,
                uncheckedTrackColor = Theme.raisedHigh,
                uncheckedBorderColor = Theme.raisedHigh,
            ),
        )
    }
}

/** Catalog navigation stays available even when the EQ itself is off. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommunityPresets(
    presets: List<CommunityEqSnapshot>,
    selectedId: String?,
    enabled: Boolean,
    onOpen: () -> Unit,
    onApply: (CommunityEqSnapshot) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(t("Из сообщества"), color = Theme.textSecondary, style = TypeScale.small.style(FontWeight.SemiBold), modifier = Modifier.weight(1f))
        Box(
            Modifier
                .size(PlusSide)
                .pressable(scale = 0.9f, onClick = onOpen)
                .semantics { contentDescription = t("Открыть пресеты сообщества") }
                .background(Theme.raised.copy(alpha = CHIP_ALPHA), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = Theme.text, modifier = Modifier.size(18.dp))
        }
    }
    if (presets.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        for (preset in presets) {
            key(preset.id) {
                Box(Modifier.alpha(if (enabled) 1f else DISABLED_ALPHA)) {
                    Chip(preset.name, on = preset.id == selectedId, enabled = enabled, onClick = { onApply(preset) })
                }
            }
        }
    }
}

/** Personal presets retain their existing key and name replacement; saving isn't the catalog button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Presets(
    mine: List<EqMath.Preset>,
    current: EqualizerMatch?,
    enabled: Boolean,
    onApply: (EqMath.Preset) -> Unit,
    onSave: () -> Unit,
    onDelete: (EqMath.Preset) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Text(t("Мои"), color = Theme.textSecondary, style = TypeScale.small.style(FontWeight.SemiBold), modifier = Modifier.weight(1f))
        TextButton(onClick = onSave, enabled = enabled) { Text(t("Сохранить текущий")) }
    }
    if (mine.isNotEmpty()) FlowRow(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.gutter)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        for (preset in mine) {
            UserChip(preset, on = current?.builtin == false && current.name == preset.name, enabled, onApply, onDelete)
        }
    }
    var allBuiltins by remember { mutableStateOf(false) }
    Text(
        t("Встроенные"), color = Theme.textSecondary, style = TypeScale.small.style(FontWeight.SemiBold),
        modifier = Modifier.padding(horizontal = Sp.gutter),
    )
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        val presets = if (allBuiltins) EqMath.presets else (EqMath.presets.take(3) + EqMath.presets.filter { current?.builtin == true && current.name == it.name }).distinct()
        for (preset in presets) {
            Chip(t(preset.name), on = current?.builtin == true && current.name == preset.name, enabled = enabled, onClick = { onApply(preset) })
        }
        if (EqMath.presets.size > 3) Chip(t(if (allBuiltins) "Свернуть" else "Показать все"), false, true, { allBuiltins = !allBuiltins })
    }
}

/** Свой пресет: короткое нажатие применяет, долгое — меню «Удалить». */
@Composable
private fun UserChip(
    preset: EqMath.Preset,
    on: Boolean,
    enabled: Boolean,
    onApply: (EqMath.Preset) -> Unit,
    onDelete: (EqMath.Preset) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Chip(preset.name, on, enabled, onClick = { onApply(preset) }, onLongClick = { menu = true })
        PopupMenu(
            expanded = menu,
            onDismiss = { menu = false },
            items = listOf(MenuItem(label = t("Удалить"), onClick = { onDelete(preset) }, destructive = true)),
        )
    }
}

@Composable
internal fun Chip(label: String, on: Boolean, enabled: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    Box(
        Modifier
            .heightIn(min = Ctl.m)
            .pressable(scale = 0.94f, enabled = enabled, onLongClick = onLongClick, onClick = onClick)
            .background(if (on) Theme.accent else Theme.raised.copy(alpha = CHIP_ALPHA), CircleShape)
            .padding(horizontal = Sp.s3, vertical = Sp.s2),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (on) Theme.accentInk else Theme.text,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Bands(gains: List<Double>, response: EqCurve.Response, active: Int?, enabled: Boolean, onActive: (Int?) -> Unit, onGain: (Int, Double) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme.raised.copy(alpha = BANDS_ALPHA), RoundedCornerShape(BandsRadius))
            .padding(horizontal = Sp.s3 + 2.dp, vertical = Sp.s3 - 2.dp),
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        Text(t("Полосы эквалайзера"), style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text)
        EqMath.frequencies.forEachIndexed { band, frequency ->
            val gain = gains.getOrElse(band) { 0.0 }
            val available = response.bands[band] != null
            val on = available && active == band
            Row(Modifier.alpha(if (available) 1f else DISABLED_ALPHA), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                Text(
                    text = EqMath.label(frequency),
                    style = TypeScale.small.style(FontWeight.SemiBold, mono = true),
                    color = if (on) Theme.text else Theme.textSecondary,
                    maxLines = 1,
                    modifier = Modifier.width(FrequencyWidth),
                )
                BandSlider(
                    gain = gain,
                    active = on,
                    enabled = enabled && available,
                    description = EqMath.label(frequency),
                    onActive = { onActive(if (it) band else null) },
                    onGain = { onGain(band, it) },
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = EqualizerLogic.gainLabel(gain),
                    style = TypeScale.small.style(FontWeight.SemiBold, mono = true),
                    color = if (on) Theme.text else Theme.textTertiary,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(GainWidth),
                )
            }
        }
    }
}

/** Горизонтальный ползунок ±12 дБ: середина — 0, заливка от нуля к значению; тап и протяжка по горизонтали. */
@Composable
private fun BandSlider(
    gain: Double,
    active: Boolean,
    enabled: Boolean,
    description: String,
    onActive: (Boolean) -> Unit,
    onGain: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = Theme.accent
    val thumb = if (active) Theme.accent else Theme.text
    val trackColor = Theme.text.copy(alpha = TRACK_ALPHA)
    val tick = Theme.line
    val currentOnGain by rememberUpdatedState(onGain)
    val currentOnActive by rememberUpdatedState(onActive)
    val currentEnabled by rememberUpdatedState(enabled)
    Canvas(
        modifier
            .height(BandRowHeight)
            .semantics {
                contentDescription = description
                if (!enabled) disabled()
            }
            .pointerInput(Unit) {
                detectTapGestures { offset -> if (currentEnabled) currentOnGain(EqualizerLogic.gainAt((offset.x / size.width).toDouble())) }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (!currentEnabled) return@detectHorizontalDragGestures
                        currentOnActive(true)
                        currentOnGain(EqualizerLogic.gainAt((offset.x / size.width).toDouble()))
                    },
                    onDragEnd = { currentOnActive(false) },
                    onDragCancel = { currentOnActive(false) },
                    onHorizontalDrag = { change, _ ->
                        if (currentEnabled) currentOnGain(EqualizerLogic.gainAt((change.position.x / size.width).toDouble()))
                    },
                )
            },
    ) {
        fun x(db: Double): Float = size.width * ((db + EqMath.MAX_DB) / (2 * EqMath.MAX_DB)).toFloat()
        val centerY = size.height / 2
        val trackHeight = TrackHeight.toPx()
        drawRoundRect(trackColor, Offset(0f, centerY - trackHeight / 2), Size(size.width, trackHeight), CornerRadius(trackHeight / 2))
        val from = minOf(x(gain), x(0.0))
        drawRoundRect(
            accent.copy(alpha = FILL_ALPHA),
            Offset(from, centerY - trackHeight / 2),
            Size(kotlin.math.abs(x(gain) - x(0.0)), trackHeight),
            CornerRadius(trackHeight / 2),
        )
        val tickHeight = ZeroTickHeight.toPx()
        drawLine(tick, Offset(x(0.0), centerY - tickHeight / 2), Offset(x(0.0), centerY + tickHeight / 2), strokeWidth = 1.dp.toPx())
        drawCircle(thumb, (if (active) ActiveThumbRadius else ThumbRadius).toPx(), Offset(x(gain), centerY))
    }
}
