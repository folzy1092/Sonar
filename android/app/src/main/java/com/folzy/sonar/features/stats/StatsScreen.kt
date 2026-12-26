package com.folzy.sonar.features.stats

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.history.ArtistStat
import com.folzy.sonar.core.history.ListeningStats
import com.folzy.sonar.core.history.StatsBucket
import com.folzy.sonar.core.history.StatsEngine
import com.folzy.sonar.core.history.StatsPeriod
import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.SkeletonBlock
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

// Профиль → «Статистика» — порт `StatsView.swift` iPhone (как ПК `Stats.svelte`): по журналу прослушиваний на телефоне
// (`PlayLog`) — время, прослушивания, треки, артисты, «к прошлому периоду», столбики по дням / месяцам, кольцо по часам
// суток, дни недели, серия дней, топ артистов и треков. Периоды — неделя / месяц / год / всё время (`stats.period` в
// настройках). Тап по треку — играть топ с него, по артисту — его страница. Внизу — «Итоги» месяцев и лет
// (`RecapSection`). Расчёты — `core/history/ListeningStats.kt` на `Dispatchers.Default`, подписи — `StatsLogic`.
// Отличие от iPhone: тактильного отклика на тап по столбику нет.

private const val SETTINGS_PREFS = "settings"
private const val PLAY_CONTEXT = "stats"
private const val BAR_DENSE_FROM = 14
private val Orange = Color(0xFFFF9500)
private val HeroRadius = 26.dp
private val CardRadius = 24.dp
private val MinorRadius = 20.dp
private val ChartHeight = 130.dp
private val SmallChartHeight = 128.dp
private val RingSide = 128.dp
private val AvatarSide = 96.dp
private val ArtistWidth = 104.dp
private val TrackCover = 44.dp
private val ScreenTopGap = Sp.s3
private val SectionTitleStyle = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)

private data class StatsLoad(val stats: ListeningStats, val hasRows: Boolean)

/**
 * @param currentRef ссылка играющего трека — его строка в топе подсвечена.
 * @param onPlay играть топ треков с выбранного.
 */
@Composable
fun StatsScreen(
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onOpenArtist: (ref: String, name: String) -> Unit,
    onOpenRecap: (RecapRef) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE) }
    var period by remember { mutableStateOf(StatsLogic.periodOf(prefs.getString(StatsLogic.PERIOD_KEY, null))) }
    fun choose(next: StatsPeriod) {
        period = next
        prefs.edit().putString(StatsLogic.PERIOD_KEY, StatsLogic.raw(next)).apply()
    }
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    var calendar by remember(owner) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    if (calendar) {
        key(owner) { ListeningCalendar(env, owner) { calendar = false } }
        return
    }
    val log = SonarApp.playLog
    val revision by log.revision.collectAsState()
    val load by key(owner) {
        produceState<StatsLoad?>(null, period, revision) {
            value = withContext(Dispatchers.Default) {
                val (rows, tracks) = log.snapshot()
                if (owner != SonarApp.account.ownerGeneration.value) null
                else StatsLoad(StatsEngine.compute(rows, tracks, period, System.currentTimeMillis()), rows.isNotEmpty())
            }
        }
    }
    val playing by currentRef.collectAsState(initial = null)
    PageScrollEffects(listState, env)

    LazyColumn(
        state = listState,
        modifier = env.modifier,
        contentPadding = PaddingValues(top = ScreenTopGap + env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        item(key = "period") { PeriodSegments(period, ::choose, Modifier.padding(horizontal = Theme.gutter)) }
        item(key = "history") { CalendarEntry { calendar = true } }
        val current = load
        when {
            current == null -> item(key = "skeleton") {
                SkeletonHost(Modifier.padding(horizontal = Theme.gutter)) {
                    SkeletonBlock(Modifier.fillMaxWidth().height(260.dp), radius = HeroRadius)
                }
            }
            current.stats.isEmpty -> item(key = "empty") {
                EmptyStats(showAll = period != StatsPeriod.All && current.hasRows, onShowAll = { choose(StatsPeriod.All) })
            }
            else -> statsContent(current.stats, playing, onPlay, onOpenArtist)
        }
        item(key = "recaps") { RecapSection(onOpenRecap, Modifier.padding(horizontal = Theme.gutter, vertical = Sp.s2)) }
    }
}

private fun LazyListScope.statsContent(
    stats: ListeningStats,
    playing: String?,
    onPlay: (List<Track>, Int, String) -> Unit,
    onOpenArtist: (String, String) -> Unit,
) {
    val side = Modifier.padding(horizontal = Theme.gutter)
    item(key = "hero") { Hero(stats, side) }
    item(key = "chart") { Chart(stats, side) }
    item(key = "ring") {
        Row(side.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            HoursCard(stats, Modifier.weight(1f).fillMaxHeight())
            WeekdaysCard(stats, Modifier.weight(1f).fillMaxHeight())
        }
    }
    item(key = "minor") { Minor(stats, side) }
    if (stats.artists.isNotEmpty()) item(key = "artists") { Artists(stats.artists, onOpenArtist) }
    if (stats.tracks.isNotEmpty()) item(key = "tracks") { Tracks(stats.tracks, playing, onPlay, side) }
}

// MARK: - Периоды

/** Неделя · Месяц · Год · Всё время: капсулы, выбранная — акцентом (`SystemSegments` iPhone). */
@Composable
private fun PeriodSegments(selected: StatsPeriod, onPick: (StatsPeriod) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .background(Theme.raised.copy(alpha = 0.6f), CircleShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (period in StatsPeriod.entries) {
            val on = period == selected
            Box(
                Modifier
                    .weight(1f)
                    .height(40.dp)
                    .pressable(scale = 0.96f) { if (!on) onPick(period) }
                    .background(if (on) Theme.accent else Color.Transparent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = t(StatsLogic.periodTitleKey(period)),
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = if (on) Theme.accentInk else Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = Sp.s1),
                )
            }
        }
    }
}

@Composable
private fun EmptyStats(showAll: Boolean, onShowAll: () -> Unit) {
    val shape = RoundedCornerShape(HeroRadius)
    Column(
        Modifier
            .padding(horizontal = Theme.gutter)
            .fillMaxWidth()
            .background(Theme.card, shape)
            .padding(horizontal = 22.dp, vertical = 34.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(64.dp).background(Theme.accentSoft, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_headphone_fill), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(30.dp))
        }
        Text(t("Пока пусто"), style = TypeScale.sub.style(FontWeight.Bold), color = Theme.text)
        Text(
            text = t("Слушай музыку: засчитывается трек, прослушанный хотя бы наполовину (или 30 секунд)."),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            textAlign = TextAlign.Center,
        )
        if (showAll) {
            Box(
                Modifier
                    .padding(top = 4.dp)
                    .height(44.dp)
                    .pressable(onClick = onShowAll)
                    .background(Theme.accent, CircleShape)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(t("Показать за всё время"), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
            }
        }
    }
}

// MARK: - Данные

/** Главные числа: время крупно, под ним прослушивания, треки, артисты, «к прошлому периоду». */
@Composable
private fun Hero(stats: ListeningStats, modifier: Modifier = Modifier) {
    val hours = stats.totalHours >= 1
    val value = if (hours) stats.totalHours else stats.totalMinutes
    val shape = RoundedCornerShape(HeroRadius)
    val accent = Theme.accent
    Column(
        modifier
            .fillMaxWidth()
            .background(Brush.linearGradient(listOf(accent.copy(alpha = 0.32f), accent.copy(alpha = 0.06f))), shape)
            .border(BorderStroke(1.dp, accent.copy(alpha = 0.25f)), shape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.Bottom) {
            CountUpText(value, size = 56f, weight = FontWeight.ExtraBold, color = Theme.text)
            Text(
                text = if (hours) tn(value, "час", "часа", "часов") else tn(value, "минута", "минуты", "минут"),
                style = TypeScale.sub.style(FontWeight.Normal),
                color = Theme.textSecondary,
                modifier = Modifier.padding(bottom = 10.dp).weight(1f),
            )
            stats.deltaPct?.let { DeltaChip(it, Modifier.padding(bottom = 12.dp)) }
        }
        Row(Modifier.fillMaxWidth()) {
            HeroCell(stats.plays, tn(stats.plays, "Прослушивание", "Прослушивания", "Прослушиваний"), Modifier.weight(1f))
            HeroCell(stats.trackCount, tn(stats.trackCount, "Трек", "Трека", "Треков"), Modifier.weight(1f))
            HeroCell(stats.artistCount, tn(stats.artistCount, "Артист", "Артиста", "Артистов"), Modifier.weight(1f))
        }
    }
}

@Composable
private fun HeroCell(value: Int, label: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        CountUpText(value, size = 22f, weight = FontWeight.Bold, color = Theme.text)
        Text(label, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DeltaChip(delta: Int, modifier: Modifier = Modifier) {
    val up = delta >= 0
    val tint = if (up) Theme.success else Theme.danger
    val label = StatsLogic.deltaLabel(delta, t("к прошлому периоду"))
    Row(
        modifier
            .height(28.dp)
            .background(tint.copy(alpha = 0.14f), CircleShape)
            .padding(horizontal = 10.dp)
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(if (up) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down), contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
        Text("${kotlin.math.abs(delta)}%", style = TypeScale.small.style(FontWeight.Bold, mono = true), color = tint)
    }
}

@Composable
private fun StatCard(radius: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.background(Theme.card, RoundedCornerShape(radius))) { content() }
}

/** Столбики по дням / месяцам. Тап — время этого дня, ещё раз — снять. */
@Composable
private fun Chart(stats: ListeningStats, modifier: Modifier = Modifier) {
    val buckets = stats.buckets
    var selectedStart by remember(stats) { mutableStateOf<Long?>(null) }
    val top = maxOf(1L, buckets.maxOfOrNull { it.ms } ?: 1L)
    val selected = buckets.firstOrNull { it.start == selectedStart }
    val zone = remember { ZoneId.systemDefault() }
    val locale = remember(I18n.lang) { Locale.forLanguageTag(I18n.lang.code) }
    StatCard(CardRadius, modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = selected?.let { StatsLogic.bucketTitle(it, zone, locale) } ?: t("Время прослушивания"),
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = StatsLogic.durationText(selected?.ms ?: stats.totalMs),
                    style = TypeScale.small.style(FontWeight.Medium, mono = true),
                    color = Theme.textSecondary,
                    maxLines = 1,
                )
            }
            Row(
                Modifier.fillMaxWidth().height(ChartHeight),
                horizontalArrangement = Arrangement.spacedBy(if (buckets.size > BAR_DENSE_FROM) 3.dp else 7.dp),
            ) {
                buckets.forEachIndexed { index, bucket ->
                    val highlighted = if (selectedStart == null) index == buckets.lastIndex else bucket.start == selectedStart
                    StatBar(
                        fraction = StatsLogic.fraction(bucket.ms, top),
                        index = index,
                        highlighted = highlighted,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                selectedStart = if (selectedStart == bucket.start) null else bucket.start
                            },
                    )
                }
            }
            AxisLabels(buckets, zone)
        }
    }
}

@Composable
private fun AxisLabels(buckets: List<StatsBucket>, zone: ZoneId) {
    Row(Modifier.fillMaxWidth()) {
        buckets.forEachIndexed { index, bucket ->
            val label = StatsLogic.axisLabel(bucket, index, buckets.size, zone) { t(it) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                // подпись шире столбика не режем и не переносим: соседние пустые, места хватает
                Text(label, style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium), color = Theme.textTertiary, maxLines = 1, softWrap = false, modifier = Modifier.wrapContentWidth(unbounded = true))
            }
        }
    }
}

/** Кольцо часов суток: 24 лепестка, длина — сколько слушал в этот час; в центре — пик. */
@Composable
private fun HoursCard(stats: ListeningStats, modifier: Modifier = Modifier) {
    StatCard(CardRadius, modifier) {
        Column(Modifier.fillMaxWidth().padding(vertical = Sp.s4), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val peakLabel = stats.peakHour?.let { "%02d:00".format(it) }
            val description = peakLabel?.let { "${t("пик прослушивания")} ${stats.peakHour}:00" } ?: ""
            Box(Modifier.size(RingSide).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
                HoursRing(stats.hours, stats.peakHour, Modifier.size(RingSide))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(peakLabel ?: "—", style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"), color = Theme.text)
                    Text(t("пик"), style = TypeScale.meta.style(), color = Theme.textTertiary)
                }
            }
            Text(t("По часам"), style = TypeScale.meta.style(FontWeight.Medium), color = Theme.textSecondary)
        }
    }
}

/** Дни недели: семь столбиков, любимый — акцентом. */
@Composable
private fun WeekdaysCard(stats: ListeningStats, modifier: Modifier = Modifier) {
    val top = maxOf(1, stats.weekdays.maxOrNull() ?: 1)
    StatCard(CardRadius, modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = Sp.s4), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().height(SmallChartHeight), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (day in 0 until 7) {
                    val favorite = day == stats.favWeekday
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatBar(StatsLogic.fraction(stats.weekdays[day].toLong(), top.toLong()), day, favorite, Modifier.weight(1f).fillMaxWidth())
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            // подпись шире столбика не режем: вылезает за него целиком, по центру
                            Text(
                                text = t(StatsLogic.WEEKDAY_KEYS[day]),
                                style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                                color = if (favorite) Theme.text else Theme.textTertiary,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.wrapContentWidth(unbounded = true),
                            )
                        }
                    }
                }
            }
            Text(t("По дням недели"), style = TypeScale.meta.style(FontWeight.Medium), color = Theme.textSecondary)
        }
    }
}

/** Мелкие итоги: серия, треков в день, любимый день. */
@Composable
private fun Minor(stats: ListeningStats, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MinorCell(
            icon = if (stats.streakDays > 1) R.drawable.ic_fire_fill else R.drawable.ic_fire,
            tint = if (stats.streakDays > 1) Orange else Theme.textSecondary,
            value = { CountUpText(stats.streakDays, 22f, FontWeight.Bold, Theme.text) },
            label = tn(stats.streakDays, "день подряд", "дня подряд", "дней подряд"),
            modifier = Modifier.weight(1f),
        )
        MinorCell(
            icon = R.drawable.ic_music,
            tint = Theme.textSecondary,
            value = { CountUpText(stats.perDay, 22f, FontWeight.Bold, Theme.text) },
            label = tn(stats.perDay, "трек в день", "трека в день", "треков в день"),
            modifier = Modifier.weight(1f),
        )
        MinorCell(
            icon = R.drawable.ic_calendar,
            tint = Theme.textSecondary,
            value = {
                Text(
                    text = stats.favWeekday?.let { t(StatsLogic.WEEKDAY_KEYS[it]) } ?: "—",
                    style = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
                    color = Theme.text,
                )
            },
            label = t("любимый день недели"),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MinorCell(@DrawableRes icon: Int, tint: Color, value: @Composable () -> Unit, label: String, modifier: Modifier = Modifier) {
    StatCard(MinorRadius, modifier.fillMaxHeight()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            value()
            Text(label, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Artists(list: List<ArtistStat>, onOpenArtist: (String, String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(t("Любимые артисты"), style = SectionTitleStyle, color = Theme.text, modifier = Modifier.padding(horizontal = Theme.gutter))
        LazyRow(contentPadding = PaddingValues(horizontal = Theme.gutter), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(list, key = { _, artist -> artist.id }) { index, artist -> ArtistCard(artist, index, onOpenArtist) }
        }
    }
}

@Composable
private fun ArtistCard(artist: ArtistStat, index: Int, onOpenArtist: (String, String) -> Unit) {
    val ref = artist.ref
    val plays = "${artist.plays} ${tn(artist.plays, "раз", "раза", "раз")}"
    Column(
        Modifier
            .width(ArtistWidth)
            .pressable(scale = 0.95f, enabled = ref != null) { if (ref != null) onOpenArtist(ref, artist.name) },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box {
            CoverImage(artist.avatarUrl, AvatarSide, AvatarSide / 2)
            if (index < 3) {
                Box(
                    Modifier
                        .size(26.dp)
                        .background(Theme.accent, CircleShape)
                        .border(2.dp, Theme.background, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${index + 1}", style = TypeScale.meta.style(FontWeight.ExtraBold), color = Theme.accentInk)
                }
            }
        }
        Text(artist.name, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(StatsLogic.durationText(artist.ms), style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
        Text(plays, style = TypeScale.meta.style(), color = Theme.textTertiary, maxLines = 1)
    }
}

@Composable
private fun Tracks(
    list: List<TrackStat>,
    playing: String?,
    onPlay: (List<Track>, Int, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val top = maxOf(1, list.maxOfOrNull { it.plays } ?: 1)
    val all = remember(list) { list.map { it.track } }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(t("Любимые треки"), style = SectionTitleStyle, color = Theme.text)
        list.forEachIndexed { index, item ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .pressable(scale = 0.98f) { onPlay(all, index, PLAY_CONTEXT) }
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(Sp.s3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${index + 1}",
                    style = TypeScale.small.style(FontWeight.Bold, mono = true),
                    color = if (index < 3) Theme.accent else Theme.textTertiary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(22.dp),
                )
                CoverImage(item.track.coverUrl, TrackCover, 8.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = item.track.title,
                        style = TypeScale.small.style(FontWeight.SemiBold),
                        color = if (playing == item.track.ref) Theme.accent else Theme.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(item.track.artist, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box(
                        Modifier
                            .fillMaxWidth(StatsLogic.fraction(item.plays.toLong(), top.toLong()).coerceAtLeast(MIN_TRACK_BAR))
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(Theme.accent.copy(alpha = 0.55f)),
                    )
                }
                Text("${item.plays}", style = TypeScale.small.style(FontWeight.SemiBold, mono = true), color = Theme.textSecondary)
            }
        }
    }
}

private const val MIN_TRACK_BAR = 0.02f
