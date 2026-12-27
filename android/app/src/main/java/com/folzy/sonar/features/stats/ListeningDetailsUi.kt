package com.folzy.sonar.features.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.history.Credit
import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PeriodDetails(load: CalendarLoad, label: DateTimeFormatter, current: () -> Boolean) {
    val period = load.report.period
    var artists by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().background(Theme.card, RoundedCornerShape(20.dp)).padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        Title(t("Ретроспектива"))
        Note(label.format(period.first) + " – " + label.format(period.last))
        period.busiest?.let {
            Note(t("Самый активный день") + " · " + label.format(it.key) + " · " + formatDuration(it.value.toInt()))
        }
        val top = period.top
        if (top == null) {
            Note(t("За этот период нет прослушиваний"))
        } else {
            HistoryTrack(load.tracks[top.key], t("Чаще всего звучал") + " · " + top.value)
            if (load.credits.isEmpty()) Note(t("Нет данных о совместных треках"))
            else Action(t("Музыкальные связи"), Modifier.fillMaxWidth()) { artists = true }
            Action(t("Экспорт истории"), Modifier.fillMaxWidth()) { exporting = true }
        }
    }
    if (artists) DetailSheet({ artists = false }) { Connections(load) }
    if (exporting) DetailSheet({ exporting = false }) { ListeningExport(load, current) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailSheet(close: () -> Unit, inset: Boolean = true, content: @Composable () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = if (inset) Theme.gutter else 0.dp).imePadding()) { content() }
    }
}

@Composable
private fun Connections(load: CalendarLoad) {
    var focus by remember { mutableStateOf<Credit?>(null) }
    var peer by remember { mutableStateOf<Credit?>(null) }
    val artist = focus
    val link = peer
    val links = key(artist) {
        produceState<List<Credit>?>(null) {
            value = if (artist == null) load.credits else withContext(Dispatchers.Default) {
                load.report.period.credits(load.tracks, artist)
            }
        }.value
    }
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Title(t("Музыкальные связи"))
        Note(t("Учитываем только треки, у которых указаны соавторы."))
        if (artist != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                CircleButton(R.drawable.ic_arrow_left, if (link == null) t("Музыкальные связи") else artist.name, {
                    if (link == null) focus = null else peer = null
                })
                Title(listOfNotNull(artist.name, link?.name).joinToString(" · "))
            }
        }
        key(artist, link) {
            LazyColumn(contentPadding = PaddingValues(bottom = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                if (link != null) {
                    items(link.tracks, key = { it.ref }) { track ->
                        HistoryTrack(track, formatDuration(track.durationMs))
                    }
                } else {
                    items(links.orEmpty(), key = { it.name }) { item ->
                        Action(item.name + " · " + item.tracks.size, Modifier.fillMaxWidth()) {
                            if (artist == null) focus = item else peer = item
                        }
                    }
                }
            }
        }
    }
}

private fun seconds(ms: Int) = ms.toBigDecimal().movePointLeft(3).stripTrailingZeros().toPlainString()

@Composable
internal fun EditListening(load: CalendarLoad, index: Int, owner: Long, log: PlayLog, close: () -> Unit) {
    val row = load.rows[index]
    val original = row.originalMs ?: row.ms
    var value by remember { mutableStateOf(seconds(row.ms)) }
    var exclude by remember { mutableStateOf(row.excluded) }
    val duration = value.replace(',', '.').toBigDecimalOrNull()?.movePointRight(3)
        ?.takeIf { it.scale() <= 0 && it.signum() > 0 && it <= Int.MAX_VALUE.toBigDecimal() }?.toInt()
    val valid = duration != null && row.canSet(duration, System.currentTimeMillis())
    fun save(ms: Int, omit: Boolean) {
        SonarApp.account.withCurrentOwner(owner) {
            log.adjust(index, load.revision, row, ms, omit, System.currentTimeMillis())
        }
        close()
    }
    DetailSheet(close, inset = false) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(0.8f).verticalScroll(rememberScrollState()).padding(bottom = Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            val inset = Modifier.fillMaxWidth().padding(horizontal = Theme.gutter)
            Column(inset, verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Title(t("Изменить прослушивание"))
                HistoryTrack(load.tracks[row.ref], t("Исходная длительность") + " · " + formatDuration(original))
                Note(t("Поправки действуют только на этом устройстве. Исходная запись сохранится."))
                val label = t("Длительность, с")
                Note(label)
                BasicTextField(
                    value, { if (it.length <= 11 && it.all { c -> c.isDigit() || c == '.' || c == ',' }) value = it },
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).background(Theme.card, RoundedCornerShape(16.dp))
                        .padding(Sp.s3).semantics { contentDescription = label },
                    singleLine = true,
                    textStyle = TypeScale.body.style(mono = true).copy(color = if (valid) Theme.text else Theme.danger),
                    cursorBrush = SolidColor(Theme.text),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                if (!valid) Note(t("Длительность, с") + " · 0.001 – " + seconds(row.maximumMs(System.currentTimeMillis())))
            }
            ToggleRow(R.drawable.ic_headphone, t("Не учитывать в рекомендациях"), null, exclude, { exclude = it })
            if (duration != null && valid && (duration != row.ms || exclude != row.excluded)) {
                Action(t("Сохранить"), inset) { save(duration, exclude) }
            }
            if (row.originalMs != null || row.excluded) {
                Action(t("Вернуть исходную запись"), inset) { save(original, false) }
            }
            Action(t("Отмена"), inset, close)
        }
    }
}
