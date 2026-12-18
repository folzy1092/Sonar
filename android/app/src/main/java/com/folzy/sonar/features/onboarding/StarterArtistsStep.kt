package com.folzy.sonar.features.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.onboarding.*
import com.folzy.sonar.core.providers.*
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One host outside navigation: a later login from Settings, a restored account and initial setup use the same flow. */
@Composable
fun StarterArtistsHost(onboarding: OnboardingStore) {
    val store = SonarApp.starterArtists
    val account by SonarApp.account.state.collectAsState()
    val uid = (account as? AccountState.SignedIn)?.user?.id
    val offline by OfflineFlag.state.collectAsState()
    val reachable by SonarApp.account.reachable.collectAsState()
    val services by SonarApp.music.status.collectAsState()
    val current by store.state.collectAsState()
    val lifecycle = remember { ProcessLifecycleOwner.get().lifecycle }
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val session = remember(account) { store.session()?.takeIf { it.uid == uid } }
    LaunchedEffect(uid, session, offline, reachable, foreground) {
        if (foreground && !offline && reachable) store.refresh(session)
    }
    val gate = current?.takeIf { it.uid == uid }?.decision
    val svc = ServiceID.entries.find { it.raw == gate?.pendingService }
    if (session == null || svc == null || gate?.status != "pending" || offline || !reachable || !foreground ||
        svc !in OnboardingStore.connectedIds(services)) return
    val generation = gate.connectionGeneration ?: return
    key(uid, svc, generation) {
        StarterArtistDialog(svc, onChoose = { artists ->
            store.choose(session, artists, generation)
            if (SonarApp.account.user?.id == uid && onboarding.step == OnboardingCore.Step.Service) onboarding.finishService()
        })
    }
}

@Composable
private fun StarterArtistDialog(source: ServiceID, onChoose: suspend (List<StarterArtist>) -> Unit) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptyList<StarterCandidate>()) }
    var liked by remember { mutableStateOf(emptyList<StarterCandidate>()) }
    var result by remember { mutableStateOf(emptyList<StarterCandidate>()) }
    var busy by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(source, retry) {
        try { liked = SonarApp.music.starterLikes(source) } catch (e: CancellationException) { throw e }
        catch (_: Exception) { liked = emptyList() }  // search stays available without accessible likes
    }
    LaunchedEffect(source, query, retry) {
        result = emptyList(); error = false
        val term = query.trim()
        if (term.isEmpty()) { busy = false; return@LaunchedEffect }
        busy = true
        try { delay(300); result = SonarApp.music.starterSearch(source, term) } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true } finally { busy = false }
    }
    fun toggle(c: StarterCandidate) {
        selected = when {
            selected.any { it.ref == c.ref } -> selected.filterNot { it.ref == c.ref }
            selected.size < 2 -> selected + c
            else -> selected
        }
    }
    fun save(choices: List<StarterCandidate>) {
        if (saving) return
        saving = true; saveError = false
        scope.launch {
            try { onChoose(choices.map { StarterArtist(it.ref, it.name, source.raw) }) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { saveError = true } finally { saving = false }
        }
    }
    Dialog(onDismissRequest = {}) {
        Surface(color = Theme.surface, shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 620.dp).imePadding().padding(16.dp),
                   verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("Кого ты слушаешь?"), style = MaterialTheme.typography.titleLarge, color = Theme.text)
                Text(t("Выбери одного или двух исполнителей. С них начнутся твои рекомендации в Sonar Mix."), color = Theme.textSecondary)
                OutlinedTextField(query, { query = it.take(128) }, label = { Text(t("Поиск исполнителя")) }, singleLine = true,
                                  modifier = Modifier.fillMaxWidth(), enabled = !saving)
                val entries = if (query.isBlank()) liked else result
                LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                    if (selected.isNotEmpty()) item { Text(t("Выбранные исполнители"), color = Theme.textSecondary) }
                    items(selected, key = { "selected:" + it.ref }) { artist ->
                        StarterRow(artist, true, !saving) { toggle(artist) }
                    }
                    item {
                        Text(if (query.isBlank()) t("Из твоих лайков в {service}", mapOf("service" to t(ServiceRegistry.info(source).name)))
                             else t("Результаты поиска"), color = Theme.textSecondary)
                    }
                    if (busy) item { Text(t("Поиск…"), color = Theme.textSecondary) }
                    if (error) item { TextButton(onClick = { retry++ }) { Text(t("Не получилось найти исполнителей. Попробуй ещё раз.")) } }
                    if (!busy && !error && entries.isEmpty()) item { Text(t("Исполнителей не нашли."), color = Theme.textSecondary) }
                    items(entries.filterNot { a -> selected.any { it.ref == a.ref } }, key = { it.ref }) { artist ->
                        StarterRow(artist, false, !saving && selected.size < 2) { toggle(artist) }
                    }
                }
                if (selected.size == 2) Text(t("Чтобы выбрать другого, сними одну отметку."), color = Theme.textSecondary)
                if (saveError) Text(t("Не удалось сохранить выбор. Попробуй ещё раз."), color = Theme.textSecondary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { save(emptyList()) }, enabled = !saving) { Text(t("Пропустить")) }
                    Button(onClick = { save(selected) }, enabled = selected.isNotEmpty() && !saving) { Text(t("Продолжить")) }
                }
            }
        }
    }
}

@Composable
private fun StarterRow(artist: StarterCandidate, checked: Boolean, enabled: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { click() }).padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(artist.avatar, 36.dp, 18.dp)
        Column(Modifier.weight(1f)) {
            Text(artist.name, color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            artist.example?.let { Text(it, color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
    }
}


@Composable
fun StarterTasteSection() {
    val store = SonarApp.starterArtists
    val scoped by store.state.collectAsState()
    val account by SonarApp.account.state.collectAsState()
    val uid = (account as? AccountState.SignedIn)?.user?.id ?: return
    val rows = scoped?.takeIf { it.uid == uid && it.decision.status == "selected" }?.decision?.artists.orEmpty()
    if (rows.isEmpty()) return
    key(uid) {
        val scope = rememberCoroutineScope()
        var pending by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf(false) }
        Column {
            Text(t("Для первых рекомендаций"), color = Theme.text, style = MaterialTheme.typography.titleMedium)
            rows.forEach { artist ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(artist.name, Modifier.weight(1f), color = Theme.text)
                    TextButton(enabled = pending == null, onClick = {
                        val s = store.session()?.takeIf { it.uid == uid } ?: return@TextButton
                        pending = artist.ref; error = false
                        scope.launch {
                            try { store.remove(s, artist) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { error = true } finally { pending = null }
                        }
                    }) { Text(t("Убрать")) }
                }
            }
            if (error) Text(t("Не удалось убрать исполнителя. Попробуй ещё раз."), color = Theme.textSecondary)
        }
    }
}
