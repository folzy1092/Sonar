package com.folzy.sonar.features.home

import com.folzy.sonar.playback.privateListening
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.home.ChartArtist
import com.folzy.sonar.core.home.Elsewhere
import com.folzy.sonar.core.home.HomeServerMath
import com.folzy.sonar.core.home.SonarCharts
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.SectionTitle
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Android — features/home/HomeServerSection.kt, менять в обоих местах: порт `ios/Sonar/Features/Home/HomeServerViews.swift`
// (на ПК — `components/HomeServer.svelte` + `SonarCharts.svelte`). «Продолжить с …» и «Чарты Sonar» на Главной: колонки
// «Треки · Исполнители · Альбомы», пустые не показываем. Не перенесено: колонка «Плейлисты» — общие плейлисты Sonar
// (`CommunityStore`, маршрут `sharedList`) на Android ещё нет, поэтому колонки нет совсем.

/** Что делает нажатие на строку чартов. */
internal sealed interface ChartAction {
    /** Играть неделю целиком с этого места (контекст «Топ недели»). */
    data class PlayWeek(val index: Int) : ChartAction

    data class OpenAlbum(val ref: String, val title: String) : ChartAction

    data class OpenArtist(val artist: ChartArtist) : ChartAction
}

/** Строка колонки чартов: трек, исполнитель или альбом. */
internal data class ChartRow(
    val id: String,
    val title: String,
    val sub: String,
    val cover: String?,
    val action: ChartAction,
    val round: Boolean = false,
)

internal data class ChartColumn(val title: String, val rows: List<ChartRow>)

/** Очередь «Продолжить»: окно ref, где в нём текущий трек, и сколько очереди осталось за окном. */
internal data class HandoffPlan(val refs: List<String>, val index: Int, val more: Int)

/** Чистые правила блока — без Compose, проверяются на JVM (`HomeServerSectionTest`). */
internal object HomeServerView {
    const val PER_COLUMN = 5

    /** Больше окна сервер и не пришлёт (`QUEUE_MAX` в `now_push.rs`). */
    const val QUEUE_MAX = 200

    /** Дольше сервисы не ждём (как `HANDOFF_WAIT_MS` на ПК): нажали «Продолжить» — ждут музыку, а не таймаут сети. */
    const val HANDOFF_WAIT_MS = 3_000L

    /** Пока поток не заиграл, позицию не переносим — ждём не дольше (iPhone: 60 × 100 мс). */
    const val SEEK_WAIT_MS = 6_000L

    fun listeners(n: Int): String = "$n ${tn(n, "слушатель", "слушателя", "слушателей")}"

    /** Колонки чартов: в очередь — вся неделя; исполнителей берём только у сервисов, чей трек Android умеет достать по ref. */
    fun columns(charts: SonarCharts?): List<ChartColumn> {
        if (charts == null) return emptyList()
        val tracks = charts.week.take(PER_COLUMN).mapIndexed { i, tr ->
            ChartRow(tr.ref, tr.title, "${tr.artist} · ${listeners(tr.listeners)}", tr.coverUrl, ChartAction.PlayWeek(i))
        }
        val artists = charts.artists.filter { a -> a.trackRef?.let(::artistSupported) == true }.take(PER_COLUMN).map { a ->
            ChartRow(a.name, a.name, listeners(a.listeners), a.coverUrl, ChartAction.OpenArtist(a), round = true)
        }
        val albums = charts.albums.take(PER_COLUMN).map { a ->
            ChartRow(a.ref, a.title, a.artist, a.coverUrl, ChartAction.OpenAlbum(a.ref, a.title))
        }
        return listOf(
            ChartColumn(t("Треки"), tracks),
            ChartColumn(t("Исполнители"), artists),
            ChartColumn(t("Альбомы"), albums),
        ).filter { it.rows.isNotEmpty() }
    }

    /** Карточку трека достаём только у SoundCloud и Яндекса (`TrackBackfill.supported`). */
    fun artistSupported(ref: String): Boolean {
        val service = ServiceRegistry.serviceOf(ref)
        return service == ServiceID.Sc || service == ServiceID.Ym
    }

    /** «Название · Исполнитель» и, если в очереди больше одного трека, «· N треков в очереди». */
    fun resumeSubtitle(e: Elsewhere): String {
        val queueLen = plan(e).refs.size
        var sub = "${e.state.track?.title.orEmpty()} · ${e.state.track?.artist.orEmpty()}"
        if (queueLen > 1) {
            sub += " · " + t("{n} {word} в очереди", mapOf("n" to "$queueLen", "word" to tn(queueLen, "трек", "трека", "треков")))
        }
        return sub
    }

    fun plan(e: Elsewhere): HandoffPlan = plan(e.state.ref, e.state.queue, e.state.queueIndex, e.state.queueTotal)

    /**
     * Окно очереди из чужого состояния (`QueueHandoff.plan`). Окно битое (нет списка, индекс мимо, на индексе не текущий
     * трек, пустой ref) — один текущий трек: лучше честно продолжить его, чем начать чужую очередь не с того места.
     */
    fun plan(ref: String, queue: List<String>?, queueIndex: Int?, queueTotal: Int?): HandoffPlan {
        val one = HandoffPlan(listOf(ref), 0, 0)
        if (queue == null || queueIndex == null) return one
        val refs = queue.take(QUEUE_MAX)
        if (queueIndex !in refs.indices || refs[queueIndex] != ref || refs.any { it.isEmpty() }) return one
        val total = queueTotal?.takeIf { it >= 0 } ?: refs.size
        return HandoffPlan(refs, queueIndex, maxOf(0, total - refs.size))
    }

    /** Чьи карточки дотягивать у сервиса: без названия и такие, что сервис умеет, без повторов; от текущего трека вперёд. */
    fun missingRefs(plan: HandoffPlan, titled: Set<String>): List<String> {
        val ordered = plan.refs.drop(plan.index) + plan.refs.take(plan.index)
        return ordered.filter { it !in titled && artistSupported(it) }.distinct()
    }

    /**
     * Очередь треков по порядку окна: ref без карточки с названием выпадает, текущий трек остаётся всегда ([current] — его
     * карточка из состояния). Индекс пересчитан.
     */
    fun assemble(plan: HandoffPlan, cards: Map<String, Track>, current: Track): Pair<List<Track>, Int> {
        val tracks = ArrayList<Track>()
        var index = 0
        plan.refs.forEachIndexed { i, ref ->
            val card = cards[ref]?.takeIf { it.title.isNotEmpty() }
            if (i == plan.index) {
                index = tracks.size
                tracks += card ?: current
            } else if (card != null) {
                tracks += card
            }
        }
        return tracks to index
    }

    /** Поток правда заиграл именно этот трек — можно переносить позицию. */
    fun readyToSeek(state: PlaybackState, ref: String): Boolean =
        state.current?.ref == ref && state.isPlaying && !state.isLoading
}

@Composable
fun HomeServerSection(
    player: PlayerController,
    onOpenAlbum: (ref: String, title: String) -> Unit,
    onOpenArtist: (ref: String, name: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val server = SonarApp.homeServer
    val charts by server.charts.collectAsState()
    val elsewhere by server.elsewhere.collectAsState()
    val dismissedAt by server.dismissedAt.collectAsState()
    val currentRef by remember(player) { player.state.map { it.current?.ref }.distinctUntilChanged() }
        .collectAsState(player.state.value.current?.ref)
    var resuming by remember { mutableStateOf(false) }
    var openingArtist by remember { mutableStateOf(false) }
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    // как `.task(id: scenePhase)` на iPhone: заходим на Главную и возвращаемся в приложение — обновляем
    LaunchedEffect(Unit) {
        ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { server.load() }
    }

    fun continueFrom(e: Elsewhere, device: String) {
        if (resuming) return
        resuming = true
        scope.launch {
            try {
                resume(player, e, device, ::say)
            } finally {
                resuming = false
            }
        }
    }

    fun openArtist(artist: ChartArtist) {
        val trackRef = artist.trackRef
        if (trackRef == null || openingArtist) return // повторный тап на медленной сети — не стопка экранов
        openingArtist = true
        scope.launch {
            try {
                val track = fetchTracks(listOf(trackRef), ARTIST_WAIT_MS)[trackRef]
                val ref = HomeServerMath.artistRef(track, artist.name)
                when {
                    ref != null -> onOpenArtist(ref, artist.name)
                    track != null -> player.play(listOf(track), 0, artist.name)
                    else -> say(t("Не получилось открыть исполнителя"))
                }
            } finally {
                openingArtist = false
            }
        }
    }

    fun open(row: ChartRow) {
        when (val action = row.action) {
            is ChartAction.PlayWeek -> charts?.let { c ->
                player.play(c.week.map { it.toTrack() }, action.index, t("Топ недели"))
            }
            is ChartAction.OpenAlbum -> onOpenAlbum(action.ref, action.title)
            is ChartAction.OpenArtist -> openArtist(action.artist)
        }
    }

    val privateSession by privateListening.state.collectAsState()
    val offer = elsewhere?.takeUnless { privateSession.active }?.takeIf {
        it.updatedAt > dismissedAt && HomeServerMath.shouldOffer(it, currentRef, System.currentTimeMillis())
    }
    val columns = remember(charts) { HomeServerView.columns(charts) }
    Column(modifier.fillMaxWidth()) {
        offer?.let { e ->
            val device = HomeServerMath.deviceName(e.device)
            ResumeCard(
                e = e,
                device = device,
                enabled = !resuming,
                onContinue = { continueFrom(e, device) },
                onDismiss = { server.dismiss(e.updatedAt) },
            )
        }
        if (columns.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter)) {
                SectionTitle(t("Чарты Sonar"))
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val fontEm = with(LocalDensity.current) { TypeScale.small.size.sp.toDp() }
                    // Номер, обложка, два интервала и место для названия с учетом системного шрифта.
                    val minWidth = maxOf(NumberWidth, fontEm) + Ctl.s + Sp.s1 + Sp.s2 * 2 + fontEm * 11
                    val count = chartColumnsPerRow(maxWidth.value, Sp.s4.value, minWidth.value, columns.size)
                    Column(verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
                        columns.chunked(count).forEach { band ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s4),
                                verticalAlignment = Alignment.Top) {
                                band.forEach { column -> ChartColumnView(column, ::open, Modifier.weight(1f)) }
                                repeat(count - band.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Ждать карточку исполнителя дольше, чем очередь: тап ждёт страницу, а не музыку. */
private const val ARTIST_WAIT_MS = 15_000L

/** Очередь с другого устройства (до 200 треков) с того же места; не влезло — тост «и ещё N». */
private suspend fun resume(player: PlayerController, e: Elsewhere, device: String, say: (String) -> Unit) {
    val server = SonarApp.homeServer
    val visibility = privateListening.mark() ?: return
    val playing = player.state.value
    val plan = HomeServerView.plan(e)
    val cards = HashMap<String, Track>()
    for (card in e.tracks) if (!card.title.isNullOrEmpty()) cards[card.ref] = card.toTrack()
    val missing = HomeServerView.missingRefs(plan, cards.keys)
    if (missing.isNotEmpty()) {
        for ((ref, track) in fetchTracks(missing, HomeServerView.HANDOFF_WAIT_MS)) cards.putIfAbsent(ref, track)
    }
    val (tracks, index) = HomeServerView.assemble(plan, cards, e.currentTrack)
    // пока ждали сервисы, включили своё или скрыли плашку — чужая очередь его не перебивает
    val live = player.state.value
    if (!privateListening.publicSince(visibility) || live.timelineEpoch != playing.timelineEpoch ||
        live.queueLayoutEpoch != playing.queueLayoutEpoch || live.pos != playing.pos ||
        live.accountGeneration != playing.accountGeneration || server.elsewhere.value != e ||
        live.current?.ref != playing.current?.ref || server.dismissedAt.value >= e.updatedAt) return
    player.play(tracks, index, t("Продолжено с {device}", mapOf("device" to device)))
    server.dismiss(e.updatedAt)
    if (plan.more > 0) {
        say(
            t(
                "Перенесена часть очереди, ещё {n} {word} на {device}",
                mapOf("n" to "${plan.more}", "word" to tn(plan.more, "трек", "трека", "треков"), "device" to device),
            ),
        )
    }
    val position = e.state.positionMs?.takeIf { it > 0 } ?: return
    val ref = e.state.ref
    // ждём, пока поток правда заиграл; успели переключить трек — позицию не переносим на чужой
    withTimeoutOrNull(HomeServerView.SEEK_WAIT_MS) { player.state.first { HomeServerView.readyToSeek(it, ref) } } ?: return
    if (privateListening.publicSince(visibility) && player.state.value.current?.ref == ref) player.seek(position.toLong())
}

/** Карточки треков у сервиса пачкой: SoundCloud и Яндекс. Не дотянулось за [waitMs] или офлайн — пусто. */
private suspend fun fetchTracks(refs: List<String>, waitMs: Long): Map<String, Track> {
    if (OfflineFlag.isOn) return emptyMap()
    return withTimeoutOrNull(waitMs) {
        val music = SonarApp.music
        val out = HashMap<String, Track>()
        val soundCloud = refs.filter { it.startsWith("sc:") }.map { it.removePrefix("sc:") }
        val yandex = refs.filter { it.startsWith("ym:") }.map { it.removePrefix("ym:") }
        if (soundCloud.isNotEmpty()) {
            MusicCore.attempt { music.withSoundCloud { it.tracksJson(soundCloud) } }
                ?.let { raw -> for (track in music.keep(raw)) out[track.ref] = track }
        }
        val ymGeneration = if (yandex.isNotEmpty()) { music.ready(); music.currentYandexGeneration() } else null
        if (yandex.isNotEmpty()) {
            MusicCore.attempt { music.withYandex(generation = ymGeneration) { it.tracks(yandex) } }?.forEach { out[it.ref] = it }
        }
        music.withYandexGeneration(ymGeneration) { out }
    } ?: emptyMap()
}

/** «Продолжить с …»: обложка и подпись — тоже «Продолжить» (NOT_AI №28: выглядит нажимаемым — нажимается). */
@Composable
private fun ResumeCard(e: Elsewhere, device: String, enabled: Boolean, onContinue: () -> Unit, onDismiss: () -> Unit) {
    val title = t("Продолжить с {device}", mapOf("device" to device))
    Row(
        Modifier
            .fillMaxWidth()
            .background(Theme.raised, RoundedCornerShape(Sp.s4))
            .padding(Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .pressable(scale = 0.98f, enabled = enabled, onClick = onContinue)
                .semantics { contentDescription = title },
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(e.state.track?.coverUrl, Ctl.l, Sp.s2)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = HomeServerView.resumeSubtitle(e),
                    style = TypeScale.meta.style(),
                    color = Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            Modifier
                .height(Ctl.s)
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .pressable(scale = 0.95f, enabled = enabled, onClick = onContinue)
                .background(Theme.accent, CircleShape)
                .padding(horizontal = Sp.s3),
            contentAlignment = Alignment.Center,
        ) {
            Text(t("Продолжить"), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
        }
        val hide = t("Скрыть")
        Box(
            Modifier.size(Ctl.s).pressable(onClick = onDismiss).semantics { contentDescription = hide },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(16.dp))
        }
    }
}

private const val DISABLED_ALPHA = 0.6f

/** Колонка чартов: заголовок и до пяти строк «номер · обложка · название и подпись». */
@Composable
private fun ChartColumnView(column: ChartColumn, onOpen: (ChartRow) -> Unit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(column.title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.textSecondary,
            modifier = Modifier.semantics { heading() })
        column.rows.forEachIndexed { i, row ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = Ctl.l).pressable(scale = 0.98f) { onOpen(row) },
                horizontalArrangement = Arrangement.spacedBy(Sp.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${i + 1}",
                    style = TypeScale.meta.style(mono = true),
                    color = Theme.textTertiary,
                    modifier = Modifier.width(with(LocalDensity.current) { maxOf(NumberWidth, TypeScale.small.size.sp.toDp()) }),
                )
                val side = Ctl.s + Sp.s1
                CoverImage(row.cover, side, if (row.round) side / 2 else Sp.s1 + 2.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = row.title,
                        style = TypeScale.small.style(FontWeight.Medium),
                        color = Theme.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = row.sub,
                        style = TypeScale.meta.style(),
                        color = Theme.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private val NumberWidth = 16.dp
