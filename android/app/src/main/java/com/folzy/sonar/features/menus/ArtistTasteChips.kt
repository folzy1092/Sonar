package com.folzy.sonar.features.menus

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.ArtistLevel
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.library.ShadeLevel
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// «Чаще · Реже · Никогда» для артиста и «Чаще · Средне · Реже · Нет» для оттенка — порт `ArtistTasteChips` и `ShadeChips`
// iPhone (`Features/Settings/Player/ArtistTasteChips.swift`; на ПК — `ArtistTasteSeg.svelte`, `ShadeSeg.svelte`). Живут в
// листе трека и на экране «Вкус» (`features/settings/TasteScreen.kt`). Нажатое ещё раз — снять. Выбранное подсвечено,
// «Никогда» / «Нет» — красным. Уровни пишет `ArtistPrefsStore` (`wave.artist_prefs`).

private val SegmentPadding = 4.dp
private const val SEGMENT_BG_ALPHA = 0.6f
private val ArtistChipHeight = 36.dp

/** Что записать артисту после нажатия на [picked]: то же, что уже стоит, — снять (`PlaybackEngine.setArtistTaste`). */
internal fun nextArtistLevel(current: ArtistLevel?, picked: ArtistLevel): ArtistLevel? = if (current == picked) null else picked

/** Тост после выбора уровня в листе трека (`TrackSheet.artistTaste` iPhone). */
internal fun artistTasteMessage(level: ArtistLevel?, name: String): String {
    val params = mapOf("name" to name)
    return when (level) {
        ArtistLevel.More -> t("Будем ставить {name} чаще", params)
        ArtistLevel.Less -> t("Будем ставить {name} реже", params)
        ArtistLevel.Never -> t("{name} больше не попадёт в Sonar Mix и похожие", params)
        null -> t("{name} — снова как обычно", params)
    }
}

/** Ряд кнопок-сегментов; [selected] == `null` — ни одна не выбрана. */
@Composable
private fun <T> SegmentRow(
    options: List<T>,
    selected: T?,
    title: (T) -> String,
    isDanger: (T) -> Boolean,
    label: String,
    minHeight: Dp,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(Theme.raised.copy(alpha = SEGMENT_BG_ALPHA), CircleShape)
            .padding(SegmentPadding)
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(SegmentPadding),
    ) {
        for (option in options) {
            val on = option == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = minHeight)
                    .pressable(scale = 0.95f) { onPick(option) }
                    .clip(CircleShape)
                    .background(if (on) Theme.raisedHigh else Color.Transparent, CircleShape)
                    .semantics { this.selected = on },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title(option),
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = if (on) (if (isDanger(option)) Theme.danger else Theme.text) else Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = Sp.s1),
                )
            }
        }
    }
}

/** «Чаще · Реже · Никогда» для артиста [name]; [onPick] получает уровень, который записан теперь (`null` — снят). */
@Composable
fun ArtistTasteChips(name: String, modifier: Modifier = Modifier, onPick: (ArtistLevel?) -> Unit = {}) {
    val prefs by SonarApp.artistPrefs.prefs.collectAsState()
    val current = ArtistPrefs.level(prefs, name)
    SegmentRow(
        options = ArtistLevel.entries,
        selected = current,
        title = { t(it.titleKey) },
        isDanger = { it == ArtistLevel.Never },
        label = t("Артист в Sonar Mix"),
        minHeight = ArtistChipHeight,
        onPick = { picked ->
            val chosen = nextArtistLevel(ArtistPrefs.level(SonarApp.artistPrefs.prefs.value, name), picked)
            SonarApp.artistPrefs.set(name, chosen)
            // «Никогда» — поставленные волной треки артиста сразу уходят из «Далее» (`PlaybackEngine.setArtistTaste`)
            if (chosen == ArtistLevel.Never) PlaybackService.commands.dropArtists(setOf(ArtistPrefs.key(name)))
            onPick(chosen)
        },
        modifier = modifier,
    )
}

/** «Чаще · Средне · Реже · Нет» для оттенка или одного артиста в нём; [value] == `null` — у артистов разные уровни. */
@Composable
internal fun ShadeChips(value: ShadeLevel?, label: String, onPick: (ShadeLevel) -> Unit, modifier: Modifier = Modifier) {
    SegmentRow(
        options = ShadeLevel.entries,
        selected = value,
        title = { t(it.titleKey) },
        isDanger = { it == ShadeLevel.Never },
        label = label,
        minHeight = Ctl.s,
        onPick = onPick,
        modifier = modifier,
    )
}
