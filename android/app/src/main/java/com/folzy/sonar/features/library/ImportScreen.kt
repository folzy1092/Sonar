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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.folzy.sonar.core.importer.ImportPage
import com.folzy.sonar.core.importer.ImportSelection
import com.folzy.sonar.core.importer.ImportStatus
import com.folzy.sonar.core.importer.PlaylistImport
import com.folzy.sonar.core.importer.rows
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.ServiceLink
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistCopySize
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
    val progress = session.importer.progress.collectAsState().value
    val link by session.link.collectAsState()
    val previous by session.recoverable.collectAsState()
    val screen = ImportLogic.state(link, progress)
    val input by session.input.collectAsState()
    val name by session.name.collectAsState()
    var selection by remember(session, link) { mutableStateOf<ImportSelection?>(null) }
    val offline by OfflineFlag.state.collectAsState()
    var sourceOffset by rememberSaveable(session, link) { mutableIntStateOf(0) }
    var missingOffset by rememberSaveable(session, link) { mutableIntStateOf(0) }
    var keepRepeats by remember(session, link, progress.state.head) { mutableStateOf(false) }
    val rows = remember(progress.state, progress.running, keepRepeats) {
        if (progress.running) null else progress.state.rows(keepRepeats)
    }
    val state by SonarApp.account.state.collectAsState()
    val testing by FreeTestMode.owner.collectAsState()
    val preview = remember(rows, state, testing) {
        val user = SonarApp.account.user
        val quotas = FreeTestMode.quotasOn(user)
        val n = rows?.tracks?.size ?: 0
        PlaylistCopySize(n, quotas, DeepAccess.importCap(n, SonarDeep.mine(user), quotas))
    }
    var confirming by remember(session, ownerGeneration, progress, preview, keepRepeats) { mutableStateOf(false) }
    val export = rememberReportExport(session)
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    fun save() {
        if (!session.isCurrent() || session.importer.progress.value !== progress) return
        // Повторно сверяем и объём операции, и вместимость плейлиста перед записью.
        val user = SonarApp.account.user
        val sub = SonarDeep.mine(user)
        val total = rows?.tracks?.size ?: 0
        val quotas = FreeTestMode.quotasOn(user)
        val saved = SonarApp.account.withCurrentOwner(ownerGeneration) {
            if (progress !== session.importer.progress.value ||
                preview != PlaylistCopySize(total, quotas, DeepAccess.importCap(total, sub, quotas)) ||
                store.limited() != preview.limited
            ) return@withCurrentOwner null
            session.importer.save(store, name, keepRepeats) { preview.count }
        }
        if (!session.isCurrent()) return
        if (saved == null) {
            // предел плейлистов — причину уже показал `FreeTestMode.notice`
            if (DeepAccess.canCreatePlaylist(store.playlists.value.size, sub, quotas)) say(t("Переносить нечего: ни один трек не нашёлся"))
            return
        }
        val title = store.playlist(saved.id)?.name.orEmpty().take(SAVED_LABEL_MAX)
        say(t("Плейлист «{name}» теперь в медиатеке", mapOf("name" to title)))
    }

    if (confirming) PlaylistCopyConfirmation(name.ifBlank { progress.state.head?.title.orEmpty() }, preview) { confirmed ->
        confirming = false
        if (confirmed) save()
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
                val draft = previous
                if (draft == null) {
                    AskLink(input, { session.input.value = it }, { session.start(input) }, Modifier.padding(horizontal = PageGutter))
                } else {
                    Column(Modifier.padding(horizontal = PageGutter, vertical = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                        Text(draft.head?.title.orEmpty(), style = TypeScale.sub.style(), color = Theme.text)
                        Text(t("Сохранён предыдущий список. Продолжить с места остановки?"), style = TypeScale.body.style(), color = Theme.textSecondary)
                        if (offline) Text(t("Выйди из офлайна, чтобы продолжить поиск."), style = TypeScale.small.style(), color = Theme.textSecondary)
                        ListenCapsule(
                            t("Продолжить импорт"), R.drawable.ic_play, { if (!OfflineFlag.isOn) session.recover(draft) },
                            modifier = Modifier.fillMaxWidth(), enabled = !offline, wrapLabel = true,
                        )
                        Text(
                            t("Начать заново"), style = TypeScale.body.style(), color = Theme.text,
                            modifier = Modifier.pressable(role = Role.Button, onClick = session::reset).padding(vertical = Sp.s3),
                        )
                    }
                }
            }
            ImportScreenState.Reading -> item(key = "reading") {
                Reading({ session.cancel(progress.activeRun) }, Modifier.padding(horizontal = PageGutter))
            }
            is ImportScreenState.Failed -> item(key = "failed") {
                Failed(screen.message, { session.start(link) }, Modifier.padding(horizontal = PageGutter))
            }
            is ImportScreenState.Loaded -> loaded(
                screen = screen,
                progress = progress,
                name = name,
                onName = { session.name.value = it },
                onStop = { session.cancel(progress.activeRun) },
                sourcePage = ImportPage.at(progress.state.tracks.size, sourceOffset),
                missingPage = ImportPage.at(screen.summary.missing.size, missingOffset),
                showSource = { sourceOffset = it },
                showMissing = { missingOffset = it },
                repeats = rows?.repeats.orEmpty(),
                ambiguous = rows?.ambiguous.orEmpty(),
                keepRepeats = keepRepeats,
                previewCount = preview.count,
                toggleRepeats = { keepRepeats = !keepRepeats },
                offline = offline,
                onResume = {
                    if (session.isCurrent() && !OfflineFlag.isOn && session.importer.progress.value === progress) {
                        selection = null
                        session.importer.resumeUnchecked()
                    }
                },
                onRetryMissing = {
                    if (session.isCurrent() && !OfflineFlag.isOn && session.importer.progress.value === progress) {
                        missingOffset = 0
                        selection = null
                        session.importer.retryMissing()
                    }
                },
                onExport = export,
                onSave = { if (preview.needsConfirmation) confirming = true else save() },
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
    sourcePage: ImportPage,
    missingPage: ImportPage,
    showSource: (Int) -> Unit,
    showMissing: (Int) -> Unit,
    repeats: Map<Int, Int>,
    ambiguous: Set<Int>,
    keepRepeats: Boolean,
    previewCount: Int,
    toggleRepeats: () -> Unit,
    offline: Boolean,
    onResume: () -> Unit,
    onRetryMissing: () -> Unit,
    onExport: () -> Unit,
    onSave: () -> Unit,
    onOpenSaved: (String) -> Unit,
    onChoose: (Int) -> Unit,
    onSearch: (com.folzy.sonar.core.model.Track) -> Unit,
) {
    val state = progress.state
    val gutter = Modifier.padding(horizontal = PageGutter)
    item(key = "head") { ImportHeader(screen.head, gutter) }
    item(key = "summary") { SummaryBlock(screen, onStop, gutter) }
    if (progress.sourceChanged) item(key = "source-changed") {
        Text(
            t("Источник изменился. Проверь список перед импортом."), style = TypeScale.body.style(),
            color = Theme.text, modifier = gutter.padding(top = Sp.s3),
        )
    }
    if (!screen.running && screen.savedId == null) item(key = "preview") {
        Column(gutter.padding(top = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            if (ambiguous.isNotEmpty()) Text(
                t("Проверь совпадения — {n}", mapOf("n" to ambiguous.size.toString())),
                style = TypeScale.small.style(), color = Theme.textSecondary,
            )
            if (repeats.size > ambiguous.size) Text(
                if (keepRepeats) t("Убрать повторы из источника") else t("Оставить повторы из источника"),
                style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent,
                modifier = Modifier.pressable(role = Role.Button, onClick = toggleRepeats).padding(vertical = Sp.s3),
            )
            Text(
                t("Будет добавлено треков — {n}", mapOf("n" to previewCount.toString())),
                style = TypeScale.small.style(), color = Theme.textSecondary,
            )
        }
    }
    item(key = "save") { SaveForm(screen, name, onName, onSave, onOpenSaved, gutter) }
    if (!screen.running) item(key = "report") {
        ImportReportActions(
            canResume = screen.savedId == null && !screen.summary.done,
            canRetry = screen.savedId == null && screen.showMissing,
            retryError = progress.retryError,
            offline = offline,
            onResume = onResume,
            onRetry = onRetryMissing,
            onExport = onExport,
            modifier = gutter,
        )
    }
    if (screen.showMissing) {
        item(key = "missing-title") {
            BlockTitle(t("Не нашлись"), gutter)
            ImportPageControls(missingPage, showMissing, gutter)
        }
        val missing = screen.summary.missing.subList(missingPage.start, missingPage.end)
        items(missing.size, key = { "missing-${missing[it]}" }) { position ->
            val index = missing[position]
            val track = state.tracks[index]
            MissingRow(track, { if (screen.savedId == null) onChoose(index) else onSearch(track) }, gutter, number = index + 1)
        }
    }
    item(key = "tracks-title") {
        BlockTitle(if (screen.head.album) t("Треки альбома") else t("Треки плейлиста"), gutter)
        ImportPageControls(sourcePage, showSource, gutter)
    }
    items(sourcePage.end - sourcePage.start, key = { "track-${sourcePage.start + it}" }) { offset ->
        val index = sourcePage.start + offset
        val step = state.selectedStep(index)
        val editable = !screen.running && screen.savedId == null && step != null && step.status != ImportStatus.Kept
        SourceRow(
            state.tracks[index], step, screen.running, gutter,
            number = index + 1,
            repeatOf = repeats[index]?.plus(1),
            ambiguous = index in ambiguous,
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
        if (!screen.running && !summary.done) {
            Text(
                t("Поиск остановлен. Проверено {checked} из {total}.", mapOf(
                    "checked" to summary.checked.toString(), "total" to summary.total.toString(),
                )),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
            )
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
