package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.ImportSelection
import com.folzy.sonar.core.importer.ImportStatus
import com.folzy.sonar.core.importer.PlaylistImport
import com.folzy.sonar.core.providers.ServiceLink
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Перенос по ссылке — порт `ImportScreen` iPhone (`ImportScreen.swift`; ПК — `pages/ImportPage.svelte`): ссылка → «Нашлось N из M»,
// строки оживают по мере поиска пар, ненайденные — отдельным списком с «Искать вручную», внизу шапки — «Создать плейлист».
// Состояние экрана по ходу переноса — `ImportLogic` (`ServicePlaylistsLogic.kt`); строки и шапка — `ImportParts.kt`.

private const val SKELETON_ROWS = 6
private const val SAVED_LABEL_MAX = 100

@Composable
fun ImportScreen(
    session: ImportSession,
    ownerGeneration: Long,
    store: PlaylistStore,
    env: PageEnv,
    onOpenPlaylist: (id: String, name: String) -> Unit,
    onSearch: (query: String) -> Unit,
) {
    val context = LocalContext.current
    val progress by session.importer.progress.collectAsState()
    val link by session.link.collectAsState()
    val screen = ImportLogic.state(link, progress)
    val input by session.input.collectAsState()
    val name by session.name.collectAsState()
    var selection by remember(session, link) { mutableStateOf<ImportSelection?>(null) }
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    fun save() {
        if (!session.isCurrent()) return
        // Sonar Deep: без подписки при включённых пределах (и в «Тест Free») — до 2000 треков за раз и до 5 своих плейлистов
        val user = SonarApp.account.user
        val sub = SonarDeep.mine(user)
        var total = 0
        var kept = 0
        val quotas = FreeTestMode.quotasOn(user)
        val saved = SonarApp.account.withCurrentOwner(ownerGeneration) {
            session.importer.save(store, name) { n -> DeepAccess.importCap(n, sub, quotas).also { total = n; kept = it } }
        }
        if (!session.isCurrent()) return
        if (saved == null) {
            // предел плейлистов — причину уже показал `FreeTestMode.notice`
            if (DeepAccess.canCreatePlaylist(store.playlists.value.size, sub, quotas)) say(t("Переносить нечего: ни один трек не нашёлся"))
            return
        }
        val title = store.playlist(saved.id)?.name.orEmpty().take(SAVED_LABEL_MAX)
        if (kept < total) {
            val text = t("Перенесено {n} из {total}: без Sonar Deep — до {n} треков за раз", mapOf("n" to "$kept", "total" to "$total"))
            say(if (FreeTestMode.activeFor(user?.id)) t("Режим тестирования Free") + ". " + text + " " + FreeTestMode.quotaTestNote() else text)
        } else {
            say(t("Плейлист «{name}» теперь в медиатеке", mapOf("name" to title)))
        }
    }

    LazyColumn(
        state = listState,
        modifier = env.modifier,
        contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
    ) {
        item(key = "title") {
            Text(
                text = t("Перенести по ссылке"),
                style = TypeScale.display.style(FontWeight.SemiBold),
                color = Theme.text,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = PageGutter).padding(top = Sp.s4),
            )
        }
        if (link.isNotEmpty()) item(key = "another") {
            Text(
                text = t("Другая ссылка"),
                color = Theme.textSecondary,
                style = TypeScale.small.style(FontWeight.SemiBold),
                modifier = Modifier.padding(horizontal = PageGutter)
                    .pressable(role = Role.Button, onClick = session::reset).padding(vertical = Sp.s2),
            )
        }
        when (screen) {
            ImportScreenState.Ask -> item(key = "ask") {
                AskLink(input, { session.input.value = it }, { session.start(input) }, Modifier.padding(horizontal = PageGutter))
            }
            ImportScreenState.Reading -> item(key = "reading") {
                Reading(session::cancel, Modifier.padding(horizontal = PageGutter))
            }
            is ImportScreenState.Failed -> item(key = "failed") {
                Failed(screen.message, { session.start(link) }, Modifier.padding(horizontal = PageGutter))
            }
            is ImportScreenState.Loaded -> loaded(
                screen = screen,
                progress = progress,
                name = name,
                onName = { session.name.value = it },
                onStop = session::cancel,
                onSave = ::save,
                onOpenSaved = { id -> if (session.isCurrent()) onOpenPlaylist(id, store.playlist(id)?.name.orEmpty()) },
                onChoose = { index -> selection = session.importer.selection(index) },
                onSearch = { track -> if (session.isCurrent()) onSearch(PlaylistImport.manualQuery(track)) },
            )
        }
    }
    selection?.let { target ->
        ImportVersionSheet(
            target = target,
            state = progress.state,
            onChoose = { candidate ->
                SonarApp.account.withCurrentOwner(ownerGeneration) { session.importer.choose(target, candidate) }
                selection = null
            },
            onDismiss = { selection = null },
        )
    }
}

@Composable
private fun AskLink(input: String, onInput: (String) -> Unit, onGo: () -> Unit, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val ok = ServiceLink.looksLikeLink(input)
    Column(modifier.padding(top = Sp.s5), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(
            text = t("Каждому треку — пара в подключённых сервисах"),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
        )
        CapsuleField(
            value = input,
            onValueChange = onInput,
            placeholder = "https://…",
            keyboardType = KeyboardType.Uri,
            focusRequester = focus,
            onGo = { if (ok) onGo() },
        )
        ListenCapsule(t("Перенести"), R.drawable.ic_transfer, onClick = onGo, modifier = Modifier.fillMaxWidth(), enabled = ok)
    }
}

/** Источник читается: причина ожидания словами и каркас строк. */
@Composable
private fun Reading(onStop: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.padding(top = Sp.s5), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(t("Читаю список треков…"), style = TypeScale.small.style(), color = Theme.textSecondary)
        Text(t("Остановить"), color = Theme.textSecondary, modifier = Modifier.pressable(role = Role.Button, onClick = onStop).padding(vertical = Sp.s2))
        TrackRowsSkeleton(rows = SKELETON_ROWS)
    }
}

@Composable
private fun Failed(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.padding(top = Sp.s5), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
        Text(t("Не открылось"), style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text)
        HintCard(R.drawable.ic_info, message)
        ListenCapsule(t("Повторить"), R.drawable.ic_refresh, onClick = onRetry, modifier = Modifier.fillMaxWidth())
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.loaded(
    screen: ImportScreenState.Loaded,
    progress: com.folzy.sonar.core.importer.ImportProgress,
    name: String,
    onName: (String) -> Unit,
    onStop: () -> Unit,
    onSave: () -> Unit,
    onOpenSaved: (String) -> Unit,
    onChoose: (Int) -> Unit,
    onSearch: (com.folzy.sonar.core.model.Track) -> Unit,
) {
    val state = progress.state
    val gutter = Modifier.padding(horizontal = PageGutter)
    item(key = "head") { ImportHeader(screen.head, gutter) }
    item(key = "summary") { SummaryBlock(screen, onStop, gutter) }
    item(key = "save") { SaveForm(screen, name, onName, onSave, onOpenSaved, gutter) }
    if (screen.showMissing) {
        item(key = "missing-title") { BlockTitle(t("Не нашлись"), gutter) }
        items(screen.summary.missing.size, key = { "missing-${screen.summary.missing[it]}" }) { position ->
            val index = screen.summary.missing[position]
            val track = state.tracks[index]
            MissingRow(track, { if (screen.savedId == null) onChoose(index) else onSearch(track) }, gutter)
        }
    }
    item(key = "tracks-title") { BlockTitle(if (screen.head.album) t("Треки альбома") else t("Треки плейлиста"), gutter) }
    items(state.tracks.size, key = { "track-$it" }) { index ->
        val step = state.selectedStep(index)
        val editable = !screen.running && screen.savedId == null && step != null && step.status != ImportStatus.Kept
        SourceRow(
            state.tracks[index], step, screen.running, gutter,
            manual = index in state.choices,
            onChoose = if (editable) ({ onChoose(index) }) else null,
        )
    }
}

@Composable
private fun SummaryBlock(screen: ImportScreenState.Loaded, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val summary = screen.summary
    val found = tn(summary.matched, "Нашёлся {n} из {total}", "Нашлось {n} из {total}", "Нашлось {n} из {total}")
        .replace("{n}", summary.matched.toString())
        .replace("{total}", summary.total.toString())
    val share by animateFloatAsState(PlaylistImport.progressShare(summary).toFloat(), label = "import-progress")
    Column(modifier.padding(top = Sp.s5), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Text(found, style = TypeScale.sub.style(FontWeight.Bold), color = Theme.text, modifier = Modifier.weight(1f))
            if (screen.running) {
                Text(
                    text = t("Остановить"),
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = Theme.textSecondary,
                    modifier = Modifier.pressable(role = Role.Button, onClick = onStop).padding(vertical = Sp.s2),
                )
            }
        }
        if (screen.running) {
            Text(t("Ищу пары в подключённых сервисах…"), style = TypeScale.small.style(), color = Theme.textSecondary)
        } else if (summary.missing.isNotEmpty()) {
            val n = summary.missing.size
            Text("$n " + tn(n, "трек не нашёлся", "трека не нашлись", "треков не нашлись"), style = TypeScale.small.style(), color = Theme.textSecondary)
        }
        ProgressBar(share, screen.running)
    }
}

@Composable
private fun ProgressBar(share: Float, running: Boolean) {
    Box(Modifier.padding(top = Sp.s1).fillMaxWidth().height(4.dp).background(Theme.raised, CircleShape)) {
        Box(
            Modifier
                .fillMaxWidth(share.coerceIn(0f, 1f))
                .height(4.dp)
                .background(if (running) Theme.accent else Theme.success, CircleShape),
        )
    }
}

@Composable
private fun SaveForm(
    screen: ImportScreenState.Loaded,
    name: String,
    onName: (String) -> Unit,
    onSave: () -> Unit,
    onOpenSaved: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.padding(top = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        CapsuleField(name, onName, placeholder = screen.head.title.ifEmpty { t("Название") }, enabled = screen.savedId == null)
        val savedId = screen.savedId
        if (savedId != null) {
            ListenCapsule(t("Открыть плейлист"), R.drawable.ic_check, onClick = { onOpenSaved(savedId) }, modifier = Modifier.fillMaxWidth())
        } else {
            ListenCapsule(t("Создать плейлист"), R.drawable.ic_transfer, onClick = onSave, modifier = Modifier.fillMaxWidth(), enabled = screen.canSave)
        }
    }
}
