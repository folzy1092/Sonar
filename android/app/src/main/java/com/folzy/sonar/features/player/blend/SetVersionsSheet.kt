package com.folzy.sonar.features.player.blend

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.blend.BlendType
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.blend.BlendSetState
import com.folzy.sonar.playback.blend.SetEntry
import com.folzy.sonar.playback.blend.SetVersion
import com.folzy.sonar.playback.blend.SetVersionFiles
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun SetEntry.label(): String {
    val title = if (beforeRestore) t("До восстановления") else t("Сохранённая версия")
    return title + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(createdMs))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetVersionsSheet(
    state: BlendSetState, source: () -> List<Track>, onDismiss: () -> Unit, restored: () -> Unit,
) {
    val list = state.sourceList ?: return
    val store = SonarApp.blendSets
    val app = LocalContext.current.applicationContext as SonarApp
    val local = rememberSetFiles()
    val server = remember(state.session) { app.apiClient.currentBase() }
    val owner = remember(state.session) { SonarApp.account.user?.id }
    val archive = remember(state.session) { SetVersionFiles(app.noBackupFilesDir, server, owner, list) }
    val currentSource by rememberUpdatedState(source)
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<SetEntry>?>(null) }
    var selected by remember { mutableStateOf<SetEntry?>(null) }
    var version by remember(selected) { mutableStateOf<SetVersion?>(null) }
    var confirming by remember(selected) { mutableStateOf(false) }
    var changed by remember(selected) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun active(): Boolean {
        if (state !== store.state.value || state.ownerGeneration != SonarApp.account.ownerGeneration.value ||
            owner != SonarApp.account.user?.id || app.apiClient.currentBase() != server) return false
        return list.matches(state.sourceCards, currentSource())
    }

    LaunchedEffect(archive) {
        try {
            val items = withContext(Dispatchers.IO) { archive.entries() }
            entries = items
            selected = items.firstOrNull()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = t("Не удалось восстановить версию")
        }
    }
    LaunchedEffect(selected) {
        val entry = selected ?: return@LaunchedEffect
        error = null
        try {
            val saved = withContext(Dispatchers.IO) { archive.read(entry) }
            changed = saved.source != state.sourceCards || saved.replacement?.let {
                withContext(Dispatchers.IO) { local.recover(state, it) == null }
            } == true
            version = saved
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = t("Не удалось восстановить версию")
        }
    }

    fun commit(target: SetVersion?) {
        if (busy || !active()) return
        busy = true
        error = null
        scope.launch {
            try {
                val bridge = SonarApp.blendBridge
                val entry = store.recordVersion(state, archive, local, bridge.settings(), bridge.crossfadeSec,
                    bridge.pitchLinked, target, ::active) { ref, duration -> SonarApp.lyrics.blendVocals(ref, duration)?.timing }
                if (target == null) {
                    entries = listOf(entry) + entries.orEmpty()
                    selected = entry
                    Toast.makeText(app, t("Версия сохранена"), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(app, t("Версия восстановлена"), Toast.LENGTH_SHORT).show()
                    restored()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = if (target == null) t("Не удалось сохранить версию") else t("Не удалось восстановить версию")
                if (target?.replacement != null) {
                    changed = withContext(Dispatchers.IO) {
                        runCatching { local.recover(state, target.replacement) }.getOrNull() == null
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    val valid = active()
    val saved = version
    ModalBottomSheet(onDismissRequest = onDismiss, sheetMaxWidth = 720.dp, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = Sp.gutter)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleButton(R.drawable.ic_close, t("Закрыть"), onDismiss, size = Ctl.l)
                Text(t("Версии сета"), Modifier.weight(1f).padding(horizontal = Sp.s2),
                    style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
                if (selected != null) CircleButton(R.drawable.ic_plus, t("Сохранить версию"),
                    { commit(null) }, size = Ctl.l, enabled = !busy && valid)
            }
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                item { Text(state.name, style = TypeScale.sub.style(), color = Theme.text) }
                error?.let { message -> item { Text(message, color = Theme.danger, style = TypeScale.body.style()) } }
                if (!valid || changed) item { BlendLabel(t("Источник изменился")) }
                if (entries?.isEmpty() == true) item {
                    BlendLabel(t("Сохранённых версий пока нет."))
                    ListenCapsule(t("Сохранить версию"), R.drawable.ic_plus, { commit(null) },
                        Modifier.fillMaxWidth(), enabled = !busy && valid, wrapLabel = true)
                }
                selected?.let { entry ->
                    item {
                        val choices = entries.orEmpty()
                        val choose = if (choices.size > 1 && !busy) Modifier.pressable(role = Role.Button,
                            onClick = { menu = true }) else Modifier
                        Row(Modifier.fillMaxWidth().then(choose).heightIn(min = Ctl.l), verticalAlignment = Alignment.CenterVertically) {
                            Text(entry.label(), Modifier.weight(1f), style = TypeScale.body.style(), color = Theme.accent)
                            if (choices.size > 1) Icon(painterResource(R.drawable.ic_chevron_down), null, tint = Theme.accent)
                        }
                        if (menu) PopupMenu(true, { menu = false }, choices.map { choice ->
                            MenuItem(choice.label(), { selected = choice; menu = false }, selected = choice == selected)
                        })
                    }
                }
                if (busy || saved == null && entries?.isEmpty() != true && error == null) item { BlendLabel(t("Загрузка…")) }
                if (saved != null) {
                    item {
                        val curve = saved.energy?.joinToString(" → ") { "$it%" } ?: t(SetCurve.valueOf(saved.curve.uppercase()).title)
                        val minutes = if (saved.minutes == 0) t("Весь список") else t("{n} мин", mapOf("n" to saved.minutes.toString()))
                        BlendCard {
                            Text(listOf(tracksCount(saved.order.size), curve, minutes,
                                t("Закреплено {n}", mapOf("n" to saved.pins.size.toString()))).joinToString(" · "),
                                style = TypeScale.body.style(), color = Theme.text)
                            saved.durationMs?.let { BlendLabel("≈ " + BlendScreensLogic.time(it)) }
                            BlendLabel(t("Настройки звука останутся текущими."))
                            BlendPill(t("Восстановить версию"), false, Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                enabled = valid && !busy && !changed) { confirming = true }
                        }
                    }
                    item { BlendLabel(t("Точки переходов")) }
                    itemsIndexed(saved.order, key = { _, slot -> slot }) { index, slot ->
                        SetVersionRow(saved, index, slot)
                    }
                }
            }
        }
    }
    if (confirming && saved != null) ConfirmDialog(
        title = t("Восстановить версию?"),
        message = t("Текущая версия останется на этом устройстве.") + "\n" + t("Настройки звука останутся текущими."),
        confirmLabel = t("Восстановить версию"),
        onConfirm = { confirming = false; commit(saved) },
        onDismiss = { confirming = false },
    )
}

@Composable
private fun SetVersionRow(saved: SetVersion, index: Int, slot: Int) {
    val track = saved.source[slot]
    val swap = saved.replacement?.takeIf { it.slot == slot }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            if (slot in saved.pins) Icon(painterResource(R.drawable.ic_pin_fill), t("Закреплённое"), tint = Theme.accent)
            Text("${index + 1}. ${swap?.title ?: track.title} · ${swap?.artist ?: track.artist}",
                style = TypeScale.body.style(), color = Theme.text)
        }

        val cut = saved.transitions.getOrNull(index) ?: return@Column
        val kind = when (cut.kind) {
            "crossfade" -> t("Кроссфейд")
            "unknown" -> t("Без точек перехода")
            else -> BlendScreensLogic.kindName(BlendType.valueOf(cut.kind.uppercase()))
        }
        fun clock(ms: Double) = BlendScreensLogic.time(ms) + "." + (ms.toLong() % 1000).toString().padStart(3, '0')
        val points = if (cut.outMs == null || cut.inMs == null || cut.overlapMs == null) kind else {
            "$kind · ${clock(cut.outMs)} → ${clock(cut.inMs)} · " + t("Звучат вместе") + " " + clock(cut.overlapMs)
        }
        Text(points, style = TypeScale.meta.style(), color = Theme.textSecondary)
    }
}
