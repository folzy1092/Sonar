package com.folzy.sonar.features.player.blend

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.LinkRow
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Профиль → Настройки → «Звук» → «Сведение» (docs/BLEND.md §10.2) — порт `ios/Sonar/Features/Settings/Player/
// BlendSettingsCard.swift` ↔ ПК `pages/settings/BlendSettings.svelte`: вид, длина, «Можно срезать», допуск темпа, тональность
// и отладочная панель для Dev. Значения — те же ключи `audio.blend_*`, что читает плеер (`BlendPrefsState`).
// **Менять во всех местах.** Вид и длина выбираются в листе (`ChoiceSheet` iPhone).

private const val CHECK_SIDE_DP = 22
private const val ICON_SIDE_DP = 24

private enum class Pick { Kind, Length }

@Composable
internal fun BlendSettingsCard() {
    val (prefs, editor) = rememberBlendPrefs()
    val current = prefs.settings
    var pick by remember { mutableStateOf<Pick?>(null) }
    val isDev = SonarDeep.mineReal(SonarApp.account.user).tier == SonarDeep.Tier.Dev

    SettingsSection(title = t("Сведение")) {
        LinkRow(
            icon = BlendScreensLogic.kindIcon(current.type),
            title = t("Вид сведения"),
            value = BlendScreensLogic.kindName(current.type),
            onClick = { pick = Pick.Kind },
        )
        Hint(BlendScreensLogic.kindAbout(current.type))
        RowDivider()
        LinkRow(
            icon = R.drawable.ic_clock,
            title = t("Длина сведения"),
            value = BlendScreensLogic.lengthName(current.lengthSec),
            onClick = { pick = Pick.Length },
        )
        Hint(t("Сколько треки звучат вместе: около 6, 10 или 16 секунд, точно по тактам"))
        RowDivider()
        BlendSliderRow(
            title = t("Можно срезать"),
            hint = t("Сколько секунд конца трека можно пропустить ради лучшего момента; рекомендуется 16"),
            value = current.cutSec.toInt(),
            range = 0..BlendPrefs.CUT_MAX_SEC.toInt(),
            shown = t("{n} с", mapOf("n" to current.cutSec.toInt().toString())),
            onChange = editor::setCut,
        )
        RowDivider()
        BlendSliderRow(
            title = t("Допуск темпа"),
            hint = t("Насколько можно ускорить или замедлить следующий трек, чтобы попасть в долю; дальше без бита"),
            value = current.tempoTolPct.toInt(),
            range = 0..BlendPrefs.TEMPO_TOL_MAX_PCT.toInt(),
            shown = "${current.tempoTolPct.toInt()} %",
            onChange = editor::setTempo,
        )
        RowDivider()
        ToggleRow(
            icon = R.drawable.ic_music,
            title = t("Подгонять тональность"),
            subtitle = t("Сдвигает тон следующего трека на время перехода, если тональности не дружат"),
            checked = current.keyShift,
            onChange = editor::setKeyShift,
        )
        if (isDev) {
            RowDivider()
            ToggleRow(
                icon = R.drawable.ic_sliders,
                title = t("Отладочная панель"),
                subtitle = t("Карточка у плеера: анализ треков, план перехода и его фазы. Только для Dev"),
                checked = prefs.debug,
                onChange = editor::setDebug,
            )
        }
    }
    when (pick) {
        Pick.Kind -> ChoiceSheet(
            title = t("Вид сведения"),
            items = BlendPrefs.types.map { Choice(it.raw, BlendScreensLogic.kindIcon(it), BlendScreensLogic.kindName(it), BlendScreensLogic.kindAbout(it)) },
            selected = current.type.raw,
            onPick = editor::setType,
            onDismiss = { pick = null },
        )
        Pick.Length -> ChoiceSheet(
            title = t("Длина сведения"),
            items = BlendPrefs.lengths.map { Choice(it.toInt().toString(), R.drawable.ic_clock, BlendScreensLogic.lengthName(it), null) },
            selected = current.lengthSec.toInt().toString(),
            onPick = { editor.setLength(it.toIntOrNull() ?: BlendScreensLogic.DEFAULT_LENGTH_SEC) },
            onDismiss = { pick = null },
        )
        null -> Unit
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        style = TypeScale.meta.style(),
        color = Theme.textTertiary,
        modifier = Modifier.padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s3),
    )
}

/** Слайдер с названием, значением справа и пояснением; шаг 1. Пишет на каждое изменение, как на iPhone. */
@Composable
internal fun BlendSliderRow(title: String, hint: String?, value: Int, range: IntRange, shown: String, onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = TypeScale.body.style(), color = Theme.text, modifier = Modifier.weight(1f))
            Text(shown, style = TypeScale.small.style(FontWeight.SemiBold, mono = true), color = Theme.text)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { next -> next.toInt().takeIf { it != value }?.let(onChange) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = range.last - range.first - 1,
            colors = SliderDefaults.colors(
                thumbColor = Theme.accent,
                activeTrackColor = Theme.accent,
                inactiveTrackColor = Theme.raisedHigh,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = title
                stateDescription = shown
            },
        )
        if (hint != null) Text(hint, style = TypeScale.meta.style(), color = Theme.textTertiary)
    }
}

private class Choice(val id: String, @DrawableRes val icon: Int, val title: String, val subtitle: String?)

/** Выбор из списка (`ChoiceSheet` iPhone): значок, название, пояснение, галочка у выбранного; выбор закрывает лист. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceSheet(title: String, items: List<Choice>, selected: String, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().padding(bottom = Sp.s4)) {
            Text(
                title,
                style = TypeScale.sub.style(),
                color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2),
            )
            for (item in items) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .pressable(scale = 0.99f, onClick = {
                            onPick(item.id)
                            onDismiss()
                        })
                        .padding(horizontal = Sp.gutter, vertical = Sp.s2),
                    horizontalArrangement = Arrangement.spacedBy(Sp.s4),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(item.icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(ICON_SIDE_DP.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
                        item.subtitle?.let { Text(it, style = TypeScale.meta.style(), color = Theme.textSecondary) }
                    }
                    if (item.id == selected) {
                        Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(CHECK_SIDE_DP.dp))
                    }
                }
            }
        }
    }
}
