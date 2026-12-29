package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Covers
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.smart.SmartOutcome
import com.folzy.sonar.core.smart.SmartPlaylistDef
import com.folzy.sonar.core.smart.SmartPlaylistStore
import com.folzy.sonar.core.smart.SmartRules
import com.folzy.sonar.core.smart.SmartRunner
import com.folzy.sonar.core.smart.SmartSource
import com.folzy.sonar.core.storage.PlaylistDuration
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PlaylistCollage
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

// Умный плейлист — порт `ios/Sonar/Features/Library/SmartPlaylistScreen.swift` (iPhone; на ПК `SmartPlaylistPage.svelte`).
// Треки считаются заново при открытии и после любой правки медиатеки — лайк, прослушивание, правка исходного плейлиста или
// правил. Порядок задают правила, поэтому свайпа «убрать» нет; «Сохранить как обычный плейлист» делает снимок.
// Отличия от iPhone: поиска внутри списка нет (его нет и у остальных списков Android), а значка ползунков рядом с названием
// нет — значок на кнопке «Изменить правила» и на плитке в Медиатеке; строка «из Любимых · 2 условия» стоит над числом треков.

private val CollageSide = 220.dp
private val CollageRadius = 24.dp
private val EmptyArtHeight = 100.dp
private val EmptyArtIcon = 92.dp
private const val GLOW_ALPHA = 0.35f
private val ArtElevation = Sp.s5
private val SpinnerSize = 28.dp
private const val EMPTY_ART_ALPHA = 0.92f

/** Что считает экран: определение плейлиста и итог пересчёта; `null` у итога — ещё считается. */
private data class SmartState(val def: SmartPlaylistDef?, val outcome: SmartOutcome?)

/** Определение по id, пересчитываемое при каждой правке того, что на него влияет. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun smartStates(store: SmartPlaylistStore, id: String): Flow<SmartState> {
    val library = SonarApp.library
    val playlists = SonarApp.playlists
    val log = SonarApp.playLog
    val def = store.lists.map { list -> list.firstOrNull { it.id == id } }.distinctUntilChanged()
    // всё, от чего зависит пересчёт, кроме самого плейлиста: меняется любое — считаем заново
    val inputs = combine(log.revision, library.liked, library.likedAt, library.moods, playlists.playlists) { _, _, _, _, _ -> }
    return combine(def, inputs) { found, _ -> found }
        .onStart { store.ready.first { it } }
        .mapLatest { found ->
            if (found == null) SmartState(null, null) else SmartState(found, withContext(Dispatchers.Default) { SmartRunner.run(found, library, playlists, log, SonarApp.history.signals) })
        }
}

@Composable
fun SmartPlaylistScreen(
    id: String,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
    onClose: () -> Unit,
) {
    val store = SonarApp.smart
    val playlists = SonarApp.playlists
    val context = LocalContext.current
    val state by produceState<SmartState?>(null, id) { smartStates(store, id).collect { value = it } }
    val playing by currentRef.collectAsState(initial = null)
    val own by playlists.playlists.collectAsState()
    var editor by rememberSaveable(stateSaver = SmartDraft.saver) { mutableStateOf<SmartDraft?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }

    val def = state?.def
    val outcome = state?.outcome
    // умный плейлист удалили — назад
    val gone = state != null && def == null
    LaunchedEffect(gone) { if (gone) onClose() }

    val title = def?.name ?: t("Умный плейлист")
    val tracks = outcome?.tracks.orEmpty()
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun openEditor() {
        val current = def ?: return
        editor = SmartDraft(editing = current.id, name = current.name, rules = current.parsed ?: SmartRules.blank)
    }

    fun snapshot() {
        if (tracks.isEmpty()) {
            say(t("В плейлисте нет треков — сохранять нечего"))
            return
        }
        val copy = playlists.create(title, tracks) ?: return
        say(t("«{name}» сохранён как обычный плейлист — {tracks}", mapOf("name" to title, "tracks" to tracksCount(tracks.size))))
        onOpenPlaylist(copy, title)
    }

    TrackListScreen(
        tracks = tracks,
        title = title,
        subtitle = countLine(tracks),
        kicker = SmartPlaylistText.subtitle(def, own),
        art = { SmartArt(tracks) },
        empty = null,
        currentRef = playing,
        env = env,
        onPlay = { list, index -> onPlay(list, index, title) },
        onRemove = { _, _ -> null },
        onUndo = {},
        titleInHeader = true,
        removable = false,
        placeholder = if (outcome is SmartOutcome.Tracks && tracks.isNotEmpty()) null else ({ SmartPlaceholder(outcome) }),
        actions = {
            CircleButton(R.drawable.ic_sliders, t("Изменить правила"), onClick = ::openEditor, size = Ctl.l)
        },
        headerMenu = { _, _ ->
            Box {
                CircleButton(R.drawable.ic_more_h, t("Ещё"), onClick = { menu = true }, size = Ctl.l)
                PopupMenu(
                    expanded = menu,
                    onDismiss = { menu = false },
                    items = buildList {
                        add(MenuItem(t("Изменить правила"), onClick = ::openEditor))
                        if (tracks.isNotEmpty()) add(MenuItem(t("Сохранить как обычный плейлист"), onClick = ::snapshot))
                        add(MenuItem(t("Удалить плейлист"), onClick = { deleting = true }, destructive = true))
                    },
                )
            }
        },
    )

    editor?.let { draft -> SmartEditorSheet(draft = draft, onDone = {}, onDismiss = { editor = null }) }
    if (deleting) {
        ConfirmDialog(
            title = t("Удалить плейлист?"),
            message = t("Треки останутся в Любимых и сервисах — удалится только список"),
            confirmLabel = t("Удалить"),
            destructive = true,
            onConfirm = {
                deleting = false
                store.delete(id)
                say(t("Плейлист «{name}» удалён", mapOf("name" to title)))
            },
            onDismiss = { deleting = false },
        )
    }
}

/** «12 треков, 45 мин» — как у своего плейлиста; пусто — только число. */
private fun countLine(tracks: List<Track>): String =
    TrackListLogic.countLine(tracks.size, tracks.sumOf { it.durationMs.toLong() }, withDuration = true)

@Composable
private fun SmartArt(tracks: List<Track>) {
    val covers = remember(tracks) { Covers.collage(tracks) }
    if (covers.isEmpty()) {
        Box(Modifier.height(EmptyArtHeight), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_sliders_fill),
                contentDescription = null,
                tint = Theme.text,
                modifier = Modifier.size(EmptyArtIcon).alpha(EMPTY_ART_ALPHA),
            )
        }
    } else {
        PlaylistCollage(
            covers = covers,
            size = CollageSide,
            cornerRadius = CollageRadius,
            modifier = Modifier.shadow(
                elevation = ArtElevation,
                shape = RoundedCornerShape(CollageRadius),
                ambientColor = Theme.glow.copy(alpha = GLOW_ALPHA),
                spotColor = Theme.glow.copy(alpha = GLOW_ALPHA),
            ),
        )
    }
}

/** Вместо строк: считается, правила не читаются, источника нет или ни один трек не подходит. */
@Composable
private fun SmartPlaceholder(outcome: SmartOutcome?) {
    when (outcome) {
        null -> Box(Modifier.fillMaxWidth().padding(top = Sp.s6), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Theme.textSecondary, modifier = Modifier.size(SpinnerSize), strokeWidth = Line.strong)
        }
        SmartOutcome.Invalid -> Hint(
            t("Правила этого плейлиста не читаются"),
            t("Похоже, их сохранила более новая версия Sonar. Открой «Изменить правила» и собери их заново."),
        )
        SmartOutcome.SourceMissing -> Hint(t("Исходного плейлиста больше нет"), t("Выбери другой источник в «Изменить правила»."))
        is SmartOutcome.Tracks -> Hint(t("Пока ни один трек не подходит"), t("Слушай и лайкай дальше — плейлист обновится сам. Или ослабь правила."))
    }
}

@Composable
private fun Hint(title: String, text: String) {
    HintCard(R.drawable.ic_sliders, title + "\n" + text, Modifier.padding(horizontal = PageGutter).padding(top = Sp.s6))
}

/** Подписи умного плейлиста — без Compose, чтобы плитка Медиатеки и шапка экрана говорили одно и то же. */
object SmartPlaylistText {
    /** «Умный плейлист · из Любимых · 2 условия»; правила не читаются — только «Умный плейлист». */
    fun subtitle(def: SmartPlaylistDef?, playlists: List<com.folzy.sonar.core.storage.SonarPlaylist>): String {
        val rules = def?.parsed ?: return t("Умный плейлист")
        val parts = ArrayList<String>()
        parts.add(t("Умный плейлист"))
        parts.add(
            when (val source = rules.source) {
                SmartSource.Liked -> t("из Любимых")
                SmartSource.Played -> t("из всего прослушанного")
                is SmartSource.Playlist -> t("из «{name}»", mapOf("name" to (playlists.firstOrNull { it.id == source.id }?.name ?: t("плейлиста"))))
            },
        )
        val n = rules.conditions.size
        if (n > 0) parts.add("$n " + tn(n, "условие", "условия", "условий"))
        return parts.joinToString(" · ")
    }
}
