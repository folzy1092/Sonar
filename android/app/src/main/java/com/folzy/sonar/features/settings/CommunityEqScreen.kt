package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.community.CommunityEqOwner
import com.folzy.sonar.core.community.CommunityEqPreset
import com.folzy.sonar.core.community.CommunityEqPublish
import com.folzy.sonar.core.community.CommunityEqSnapshot
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.player.EqualizerCurve
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberCommunityEqOwner(): CommunityEqOwner? {
    val account = SonarApp.account
    val state by account.state.collectAsState()
    val generation by account.ownerGeneration.collectAsState()
    val id = (state as? AccountState.SignedIn)?.user?.id ?: return null
    if (account.withCurrentOwner(generation) { account.user?.id == id } != true) return null
    return CommunityEqOwner(SonarApp.communityEqServer, id, generation)
}

@Composable
internal fun communityEqCopies(owner: CommunityEqOwner?): List<CommunityEqSnapshot> {
    val shelf = SonarApp.communityEqCopies
    val revision by shelf.revision.collectAsState()
    return remember(owner, revision) { if (owner == null) emptyList() else shelf.list(owner) }
}

/** Both Settings and the EQ editor open this exact page. Back dismisses only this window, leaving its opener alive. */
@Composable
internal fun CommunityEqScreen(onDismiss: () -> Unit) {
    val owner = rememberCommunityEqOwner()
    val offline by OfflineFlag.state.collectAsState()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Column(Modifier.fillMaxSize().background(Theme.background).safeDrawingPadding().imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(end = Sp.gutter),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(painterResource(R.drawable.ic_back), contentDescription = t("Назад"), tint = Theme.text)
                }
                Column(Modifier.weight(1f)) {
                    Text(t("Сообщество"), style = TypeScale.meta.style(), color = Theme.textSecondary)
                    Text(t("Эквалайзер"), style = TypeScale.display.style(), color = Theme.text)
                }
            }
            if (owner == null) {
                Text(
                    t("Войди в аккаунт Sonar, чтобы открыть каталог пресетов."),
                    Modifier.padding(Sp.gutter), style = TypeScale.body.style(), color = Theme.textSecondary,
                )
            } else {
                // Drops all catalog UI, coroutine work and draft upon any session boundary (even A → logout → A).
                key(owner) { CommunityEqCatalog(owner, offline) }
            }
        }
    }
}

@Composable
private fun CommunityEqCatalog(owner: CommunityEqOwner, offline: Boolean) {
    val account = SonarApp.account
    val api = SonarApp.communityEq
    val shelf = SonarApp.communityEqCopies
    val cached = communityEqCopies(owner).mapTo(HashSet()) { it.id }
    val context = LocalContext.current
    val sound = remember(context) { SoundPrefs.of(context) }
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<CommunityEqPreset>>(emptyList()) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableStateOf(false) }
    var draftGains by remember { mutableStateOf<List<Double>?>(null) }
    var removing by remember { mutableStateOf<CommunityEqPreset?>(null) }

    fun current(): Boolean = account.withCurrentOwner(owner.generation) { account.user?.id == owner.accountId } == true

    fun operate(failure: String, onFailure: () -> Unit = {}, block: suspend (String) -> Unit) {
        if (offline || busy) return
        val session = account.sessionForOwner(owner.generation, owner.accountId) ?: return
        busy = true
        note = null
        scope.launch {
            try {
                block(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (current()) {
                    onFailure()
                    note = when ((error as? ApiError)?.code) {
                        "eq_preset_limit" -> t("Сними одну публикацию, прежде чем добавить новую")
                        "too_many" -> t("Слишком много попыток. Попробуй через минуту")
                        "not_found" -> t("Пресет не найден")
                        else -> t(failure)
                    }
                }
            } finally {
                if (current()) busy = false
            }
        }
    }

    fun load(before: String?) {
        operate("Не получилось загрузить пресеты", onFailure = { retry = true }) { session ->
            val page = api.catalog(session, before)
            if (current()) {
                items = ((if (before == null) emptyList() else items) + page.items).distinctBy { it.id }
                cursor = page.nextBefore?.takeUnless { it.isBlank() || it == before }
                loaded = true
                retry = false
            }
        }
    }

    LaunchedEffect(offline) {
        if (!offline && !loaded) load(null)
    }

    if (offline) {
        Text(
            t("Каталог недоступен офлайн. Добавленные пресеты остались в эквалайзере."),
            Modifier.padding(Sp.gutter), style = TypeScale.body.style(), color = Theme.textSecondary,
        )
        return
    }

    note?.let {
        Text(it, Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2), color = Theme.textSecondary, style = TypeScale.small.style())
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(Sp.gutter),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        item {
            Text(t("Добавь пресет к себе и примени его из эквалайзера, когда захочешь."), color = Theme.textSecondary)
            TextButton(
                enabled = !busy,
                onClick = { draftGains = sound.state.value.eqGains.toList() },
            ) { Text(t("Опубликовать свой")) }
            if (!loaded && busy) Text(t("Загружаем пресеты…"), color = Theme.textSecondary)
            if (loaded && items.isEmpty()) Text(t("Пока нет опубликованных пресетов"), color = Theme.textSecondary)
        }
        items(items, key = { it.id }) { item ->
            SettingsCard {
                Column(Modifier.padding(Sp.s3)) {
                    Text(
                        item.name, style = TypeScale.sub.style(), color = Theme.text,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        item.author, style = TypeScale.small.style(), color = Theme.textSecondary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                EqualizerCurve(item.gains, active = null, enabled = true, modifier = Modifier.height(76.dp).padding(horizontal = Sp.s3))
                Row(Modifier.padding(horizontal = Sp.s2), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                    val already = item.id in cached
                    TextButton(
                        enabled = !already && !busy,
                        onClick = {
                            operate("Не получилось сохранить пресет") { session ->
                                val snapshot = api.snapshot(session, item.id)
                                account.withCurrentOwner(owner.generation) {
                                    if (account.user?.id == owner.accountId) {
                                        shelf.add(owner, snapshot)
                                        note = t("Добавлено в «Из сообщества». Звук не изменился")
                                    }
                                }
                            }
                        },
                    ) { Text(t(if (already) "Добавлено" else "Добавить к себе")) }
                    if (item.mine) {
                        TextButton(enabled = !busy, onClick = { removing = item }) {
                            Text(t("Снять публикацию"), color = if (busy) Theme.textTertiary else Theme.danger)
                        }
                    }
                }
            }
        }
        if (retry || cursor != null) {
            item {
                TextButton(enabled = !busy, onClick = { load(cursor) }) {
                    Text(t(if (retry) "Повторить" else "Показать еще пресеты"))
                }
            }
        }
    }

    draftGains?.let { gains ->
        PublishEqDialog(gains, onDismiss = { draftGains = null }, onPublish = { draft ->
            draftGains = null
            operate("Не получилось опубликовать пресет") { session ->
                val item = api.publish(session, draft)
                if (current()) {
                    // Initial cursor still points at the older end of the page, so the new first row doesn't affect it.
                    items = (listOf(item) + items).distinctBy { it.id }
                    note = t("Пресет опубликован")
                }
            }
        })
    }

    removing?.let { item ->
        ConfirmDialog(
            title = t("Снять публикацию «{name}»", mapOf("name" to item.name)),
            message = t("Уже добавленные копии останутся в эквалайзере."),
            confirmLabel = t("Снять публикацию"),
            destructive = true,
            onDismiss = { removing = null },
            onConfirm = {
                removing = null
                operate("Не получилось снять публикацию") { session ->
                    api.unpublish(session, item.id)
                    if (current()) {
                        items = items.filterNot { it.id == item.id }
                        note = t("Публикация снята. Уже добавленные копии остались")
                    }
                }
            },
        )
    }
}

@Composable
private fun PublishEqDialog(
    gains: List<Double>,
    onDismiss: () -> Unit,
    onPublish: (CommunityEqPublish) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    val draft = remember(name, gains) { CommunityEqPublish.create(name, gains) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Theme.raisedHigh,
        title = { Text(t("Опубликовать пресет"), color = Theme.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Text(t("Другие пользователи Sonar увидят название, кривую и твое имя из профиля."), color = Theme.textSecondary)
                EqualizerCurve(gains, active = null, enabled = true, modifier = Modifier.height(80.dp))
                OutlinedTextField(
                    name, { name = it }, Modifier.fillMaxWidth(),
                    label = { Text(t("Название")) },
                    supportingText = { Text(t("От 1 до 24 символов")) },
                    singleLine = true,
                    isError = name.isNotEmpty() && draft == null,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = draft != null, onClick = { draft?.let(onPublish) }) { Text(t("Опубликовать пресет")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Отмена")) } },
    )
}
