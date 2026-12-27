package com.folzy.sonar.features.stats

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.history.Credit
import com.folzy.sonar.core.history.PlayRow
import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.history.ListeningHistory
import com.folzy.sonar.core.history.ListeningReport
import com.folzy.sonar.core.history.ListeningSample
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.PlaylistCompare
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.features.library.LibrarySearchField
import com.folzy.sonar.features.library.SmartChip
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.SkeletonBlock
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CalendarLoad(
    val report: ListeningReport, val tracks: Map<String, Track>, val revision: Int,
    val rows: List<PlayRow>, val credits: List<Credit>,
)

@Composable
internal fun CalendarEntry(open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Theme.gutter).pressable(onClick = open)
            .background(Theme.card, RoundedCornerShape(20.dp)).padding(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Icon(painterResource(R.drawable.ic_calendar), null, tint = Theme.accent)
        Text(t("История прослушиваний"), Modifier.weight(1f), color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold))
        Icon(painterResource(R.drawable.ic_chevron_right), null, tint = Theme.textSecondary)
    }
}

@Composable
internal fun ListeningCalendar(
    env: PageEnv,
    owner: Long,
    log: PlayLog = SonarApp.playLog,
    store: PlaylistStore = SonarApp.playlists,
    hide: (String) -> Boolean = { id ->
        val privacy = SonarApp.privacy
        id in privacy.hiddenPlaylists() || privacy.toggleHiddenPlaylist(id)
    },
    close: () -> Unit,
) {
    val revision by log.revision.collectAsState()
    var customZone by remember { mutableStateOf<ZoneId?>(null) }
    val zone = customZone ?: ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    var selectedDate by remember { mutableStateOf<LocalDate?>(null) }
    val date = minOf(selectedDate ?: today, today)
    var zonePicker by remember { mutableStateOf(false) }
    var days by remember { mutableStateOf(30) }
    val locale = remember(I18n.lang) { Locale.forLanguageTag(I18n.lang.code) }
    val dayLabel = remember(locale) { DateTimeFormatter.ofPattern("d MMM y", locale) }
    val clock = remember(zone, locale) { DateTimeFormatter.ofPattern("HH:mm", locale).withZone(zone) }
    fun at(millis: Long) = clock.format(Instant.ofEpochMilli(millis))
    val load = key(owner, date, days, zone) {
        produceState<CalendarLoad?>(null, revision) {
            value = withContext(Dispatchers.Default) {
                val (rows, tracks) = log.snapshot()
                val report = ListeningHistory.report(rows, zone, date, days, System.currentTimeMillis())
                if (owner == SonarApp.account.ownerGeneration.value && revision == log.revision.value) {
                    CalendarLoad(report, tracks, revision, rows, report.period.credits(tracks))
                } else null
            }
        }.value
    }
    var editing by remember(owner, revision) { mutableStateOf<Int?>(null) }
    editing?.let { index ->
        if (load != null) EditListening(load, index, owner, log) { editing = null }
    }
    if (zonePicker) ZonePicker(onDismiss = { zonePicker = false }) { customZone = it }
    BackHandler(!zonePicker && editing == null, onBack = close)
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    LazyColumn(
        state = listState,
        modifier = env.modifier.padding(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
        contentPadding = PaddingValues(
            horizontal = Theme.gutter, vertical = Sp.s2,
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        item("calendar") {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    CircleButton(R.drawable.ic_arrow_left, t("Статистика"), close)
                    Title(t("Календарь"), Modifier.weight(1f).padding(start = Sp.s2))
                    if (selectedDate != null || customZone != null || days != 30) {
                        Action(t("Сбросить фильтры"), Modifier.weight(1f, fill = false)) {
                            selectedDate = null
                            customZone = null
                            days = 30
                        }
                    }
                }
                Action(zone.id, Modifier.semantics { contentDescription = t("Часовой пояс") }) { zonePicker = true }
                CalendarMonth(date, today, load?.report?.month.orEmpty(), locale) { selectedDate = it }
            }
        }
        if (load == null) {
            item("waiting") { SkeletonHost { SkeletonBlock(Modifier.fillMaxWidth().height(128.dp), radius = 20.dp) } }
        } else {
            val report = load.report
            item("sessions") {
                Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    Title(dayLabel.format(date) + " · " + formatDuration(report.month.getValue(date).toInt()))
                    if (report.sessions.isEmpty()) Note(t("За этот день нет прослушиваний"))
                    else Note(t("Новая сессия начинается после паузы от 30 минут."))
                }
            }
            report.sessions.forEachIndexed { index, session ->
                item("session-$index") {
                    Title(t("Сессия") + " ${index + 1} · ${at(session.start)}–${at(session.end)} · " + formatDuration(session.ms.toInt()))
                }
                items(session.plays) { play ->
                    val row = load.rows[play.index]
                    val detail = listOfNotNull(
                        "${at(play.start)}–${at(play.end)}",
                        if (play.estimated) t("Время указано примерно") else null,
                        if (play.overlapMs > 0 && !play.estimated) t("Треки звучали одновременно") + " · " + formatDuration(play.overlapMs.toInt()) else null,
                        if (row.originalMs != null) t("Исправлено на этом устройстве") else null,
                        if (row.excluded) t("Исключено из рекомендаций") else null,
                    ).joinToString(" · ")
                    HistoryTrack(load.tracks[play.ref], detail) { editing = play.index }
                }
            }
            item("comparison") {
                Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                    Title(t("Сравнение периодов"))
                    val periods = listOf(7 to t("7 дней"), 30 to t("30 дней"), 90 to t("90 дней"))
                    SmartChip(periods.first { it.first == days }.second, periods.map { (n, label) ->
                        MenuItem(label, { days = n }, selected = n == days)
                    })
                    for (sample in report.samples) Sample(sample, dayLabel)
                    Note(t("Первое прослушивание определено по истории на этом устройстве."))
                }
            }
            item("details") {
                key(owner, date, days, zone, revision) {
                    PeriodDetails(load, dayLabel) {
                        owner == SonarApp.account.ownerGeneration.value && load.revision == log.revision.value
                    }
                }
            }
            if (report.rediscoveries.isNotEmpty()) {
                item("returns") {
                    Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                        Title(t("Возвращения"))
                        Note(t("Треки, которые ты снова слушаешь после перерыва от 30 дней."))
                    }
                }
                items(report.rediscoveries, key = { "return-${it.ref}" }) {
                    HistoryTrack(load.tracks[it.ref], dayLabel.format(it.previous) + " → " + dayLabel.format(it.day))
                }
                item("save") { PrivatePlaylist(load, owner, log, store, hide) }
            }
        }

    }
}

@Composable
private fun CalendarMonth(
    date: LocalDate, today: LocalDate, entries: Map<LocalDate, Long>, locale: Locale, pick: (LocalDate) -> Unit,
) {
    val month = YearMonth.from(date)
    val first = month.atDay(1)
    val prefix = first.dayOfWeek.value - 1
    val max = entries.values.maxOrNull()?.coerceAtLeast(1) ?: 1
    Column(Modifier.fillMaxWidth().background(Theme.card, RoundedCornerShape(20.dp)).padding(Sp.s2)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleButton(R.drawable.ic_arrow_left, t("Предыдущий месяц"), { pick(date.minusMonths(1)) })
            Text(
                DateTimeFormatter.ofPattern("LLLL y", locale).format(date), Modifier.weight(1f),
                color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold), textAlign = TextAlign.Center,
            )
            CircleButton(R.drawable.ic_arrow_right, t("Следующий месяц"), { pick(minOf(today, date.plusMonths(1))) },
                enabled = month < YearMonth.from(today))
        }
        Row {
            for (day in StatsLogic.WEEKDAY_KEYS) {
                Text(t(day), Modifier.weight(1f), color = Theme.textSecondary, style = TypeScale.meta.style(), textAlign = TextAlign.Center)
            }
        }
        repeat((prefix + month.lengthOfMonth() + 6) / 7) { week ->
            Row {
                repeat(7) { dow ->
                    val n = week * 7 + dow - prefix + 1
                    if (n !in 1..month.lengthOfMonth()) {
                        Spacer(Modifier.weight(1f))
                    } else {
                        val at = month.atDay(n)
                        val on = at == date
                        val duration = entries[at] ?: 0L
                        val label = at.toString() + " · " + formatDuration(duration.toInt())
                        val ink = when {
                            on -> Theme.accentInk
                            at > today -> Theme.textTertiary
                            else -> Theme.text
                        }
                        val fill = if (on) Theme.accent else Theme.accent.copy(
                            alpha = if (duration > 0) 0.12f + 0.22f * duration / max else 0f,
                        )
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp)
                                .pressable(enabled = at <= today) { pick(at) }
                                .semantics { selected = on; contentDescription = label }
                                .padding(2.dp).background(fill, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(n.toString(), color = ink, style = TypeScale.small.style(FontWeight.Medium))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Sample(sample: ListeningSample, label: DateTimeFormatter) {
    Column(
        Modifier.fillMaxWidth().background(Theme.card, RoundedCornerShape(20.dp)).padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Title(label.format(sample.first) + " – " + label.format(sample.last))
        if (sample.plays == 0) Note(t("За этот период нет прослушиваний"))
        else for ((title, value) in listOf(
            t("Прослушивания") to sample.plays.toString(),
            t("Новые артисты") to sample.newArtists.toString(),
            t("Повторы") to sample.repeats.toString(),
            t("Доля уникальных треков") to "${sample.uniquePercent}%",
        )) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Text(title, Modifier.weight(1f), style = TypeScale.small.style(), color = Theme.textSecondary)
                Text(value, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
            }
        }
    }
}

@Composable
internal fun HistoryTrack(track: Track?, detail: String, edit: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
        CoverImage(track?.coverUrl, 44.dp, 10.dp)
        Column(Modifier.weight(1f)) {
            Text(track?.title ?: t("Трек не найден"), color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold))
            if (track != null) Note(track.artist)
            Note(detail)
        }
        if (edit != null) CircleButton(R.drawable.ic_edit, t("Изменить прослушивание"), edit)
    }
}

@Composable
private fun PrivatePlaylist(
    load: CalendarLoad, owner: Long, log: PlayLog, store: PlaylistStore, hide: (String) -> Boolean,
) {
    val lists by store.playlists.collectAsState()
    val tracks = remember(load) { load.report.rediscoveries.mapNotNull { load.tracks[it.ref] } }
    val limited = FreeTestMode.quotasOn(SonarApp.account.user)
    var saved by remember(owner, tracks) { mutableStateOf(false) }
    var error by remember(load) { mutableStateOf<String?>(null) }
    val reason = when {
        saved -> t("Личный плейлист создан")
        tracks.size != load.report.rediscoveries.size -> t("Трек не найден")
        limited && lists.size >= DeepAccess.FREE_PLAYLISTS ->
            t("Без Sonar Deep до {n} своих плейлистов", mapOf("n" to DeepAccess.FREE_PLAYLISTS.toString()))
        limited && tracks.size > PlaylistCompare.FREE_ROWS ->
            t("В новый плейлист помещается до {n} треков", mapOf("n" to PlaylistCompare.FREE_ROWS.toString()))
        else -> null
    }
    Column {
        if (reason != null) Note(reason)
        else {
            Action(t("Создать личный плейлист")) {
                if (saved) return@Action
                val id = SonarApp.account.withCurrentOwner(owner) {
                    if (log.revision.value != load.revision ||
                        limited != FreeTestMode.quotasOn(SonarApp.account.user)) return@withCurrentOwner null
                    val name = PlaylistMath.freeName(t("Возвращения"), store.playlists.value.map { it.name })
                    store.createPrivate(name, tracks, hide)
                }
                saved = id != null
                error = if (saved) null else t("Не удалось сохранить плейлист. Попробуй ещё раз.")
            }
            error?.let { Note(it) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ZonePicker(onDismiss: () -> Unit, change: (ZoneId?) -> Unit) {
    var query by remember { mutableStateOf("") }
    val items = remember { (listOf("UTC") + ZoneId.getAvailableZoneIds().filter { '/' in it }.sorted()).distinct() }
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Theme.gutter).imePadding()) {
            LibrarySearchField(query, { query = it }, hint = t("Часовой пояс"))
            Action(t("Время устройства")) { change(null); onDismiss() }
            LazyColumn {
                val matches = items.filter { it.replace('_', ' ').contains(query.trim().replace('_', ' '), ignoreCase = true) }
                if (matches.isEmpty()) item { Note(t("Ничего не нашлось")) }
                items(matches, key = { it }) { name ->
                    Action(name, Modifier.fillMaxWidth()) { change(ZoneId.of(name)); onDismiss() }
                }
            }
        }
    }
}

@Composable
internal fun Title(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = Theme.text, style = TypeScale.body.style(FontWeight.Bold))
}

@Composable
internal fun Note(text: String) {
    Text(text, color = Theme.textSecondary, style = TypeScale.small.style())
}

@Composable
internal fun Action(text: String, modifier: Modifier = Modifier, click: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier.heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused }
            .background(if (focused) Theme.accent.copy(alpha = 0.18f) else Color.Transparent, RoundedCornerShape(12.dp))
            .pressable(onClick = click),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, color = Theme.accent, style = TypeScale.body.style(FontWeight.SemiBold))
    }
}
