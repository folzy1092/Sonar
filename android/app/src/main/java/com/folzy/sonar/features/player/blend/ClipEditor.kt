package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.blend.ClipBinding
import com.folzy.sonar.playback.blend.ClipEdit
import com.folzy.sonar.playback.blend.ClipLanes
import com.folzy.sonar.playback.blend.ClipMarkers
import com.folzy.sonar.playback.blend.ClipOutput
import com.folzy.sonar.playback.blend.ClipRecipe
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.text.NumberFormat
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ClipDraft(val edit: ClipEdit) {
    var expanded by mutableStateOf(false)
    var binding by mutableStateOf<ClipBinding?>(null)
    var marks by mutableStateOf(edit.original)
        private set
    private var past by mutableStateOf(emptyList<ClipMarkers>())
    val canUndo get() = past.isNotEmpty()

    fun apply(next: ClipMarkers) {
        if (next == marks) return
        edit.renderPlan(next)
        past = past.takeLast(31) + marks
        marks = next
    }

    fun undo() {
        marks = past.lastOrNull() ?: return
        past = past.dropLast(1)
    }

    fun close() {
        expanded = false
        marks = edit.original
        past = emptyList()
        binding = null
    }
}

private enum class Action { SAVE, LOAD, COPY, PASTE }

@Composable
internal fun ClipEditor(draft: ClipDraft, app: SonarApp, address: String, canStore: Boolean,
                        current: () -> Boolean, stop: () -> Unit) = key(draft) {
    BlendPill(t("Настроить пробу"), draft.expanded, Modifier.fillMaxWidth()) {
        stop()
        if (draft.expanded) draft.close() else if (current()) draft.expanded = true
    }
    if (draft.expanded) {
        var error by remember { mutableStateOf(false) }
        LaunchedEffect(address) {
            try {
                val pair = ClipBinding.open(draft.edit, app.noBackupFilesDir, address,
                    { ClipOutput.file(app, it) }, current)
                if (current()) draft.binding = pair
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
            }
        }
        val pair = draft.binding
        when {
            error -> BlendLabel(t("Запись или переход изменились."))
            pair == null -> BlendLabel(t("Загрузка…"))
            else -> ClipFields(draft, pair, canStore, current, stop)
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ClipFields(draft: ClipDraft, pair: ClipBinding, canStore: Boolean,
                       current: () -> Boolean, stop: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var pending by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var stored by remember { mutableStateOf(pair.store.exists) }
    var sharing by remember { mutableStateOf(false) }
    var snap by remember { mutableStateOf(true) }
    val edit = draft.edit
    val d = draft.marks
    fun change(marks: ClipMarkers) {
        if (!pending && current() && marks != draft.marks) {
            stop()
            message = try {
                draft.apply(marks)
                ""
            } catch (_: IllegalArgumentException) {
                t("Для этих границ не хватает записи.")
            }
        }
    }
    fun transfer(action: Action) {
        if (pending || !current()) return
        pending = true
        message = ""
        scope.launch {
            try {
                // Чтение буфера разрешено только явным нажатием.
                val raw = if (action == Action.PASTE) clipboard.getText()?.text.orEmpty() else ""
                pair.verify(current)
                if (!current()) return@launch
                message = when (action) {
                    Action.SAVE -> {
                        check(canStore)
                        withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext().job
                            pair.store.write(edit, d, pair.id) { job.isActive && current() }
                        }
                        stored = true
                        t("Проба сохранена на этом устройстве.")
                    }
                    Action.LOAD -> {
                        val saved = pair.store.restore(edit, pair.id)
                        if (saved == null) t("Запись или переход изменились.") else {
                            stop()
                            draft.apply(saved)
                            ""
                        }
                    }
                    Action.COPY -> {
                        val code = ClipRecipe.export(edit, d, pair.id)
                        clipboard.setText(AnnotatedString(code))
                        t("Скопировано")
                    }
                    Action.PASTE -> {
                        try {
                            val next = ClipRecipe.parse(raw, edit, pair.id)
                            stop()
                            draft.apply(next)
                            t("Рецепт применён к пробе B.")
                        } catch (_: Exception) {
                            t("Проверь версию рецепта и границы перехода.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = t("Запись или переход изменились.")
            } finally {
                pending = false
            }
        }
    }

    val chart = remember(edit, d) { ClipLanes(edit.renderPlan(d), d, edit.bass) }
    val format = remember { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 3 } }
    fun time(ms: Double) = t("{n} с", mapOf("n" to format.format(ms / 1000)))
    BlendLabel(t("Громкость") + " · " + time(chart.seconds * 1000.0))
    ClipLane(chart, true, edit.a.ref, edit.a.durationMs)
    ClipLane(chart, false, edit.b.ref, edit.b.durationMs)
    BlendToggle(t("Привязка к долям"), t("Меняется только вариант B. Очередь и настройки сохраняются."), snap, { snap = it })
    val labels = listOf(t("Начало перехода"), t("Конец перехода"), t("Передача баса"))
    for (i in 0..(if (edit.bass) 2 else 1)) {
        val value = when (i) { 0 -> d.start; 1 -> d.end; else -> d.swap }
        val bounds = edit.bounds(d, i)
        val scale = if (snap) 1 else 64
        val range = ceil(bounds.start * scale).toInt()..floor(bounds.endInclusive * scale).toInt()
        val shown = time(edit.plan.outMs + value * edit.beat)
        if (range.last <= range.first) {
            BlendLabel(labels[i] + " · " + shown)
        } else {
            BlendSliderRow(labels[i], t("Доля {n}", mapOf("n" to format.format(value))), (value * scale).roundToInt().coerceIn(range),
                range, shown) { index ->
                val v = index.toDouble() / scale
                change(when (i) { 0 -> d.copy(start = v); 1 -> d.copy(end = v); else -> d.copy(swap = v) })
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        BlendPill(t("Отмена"), false, Modifier.weight(1f), enabled = !pending && draft.canUndo) {
            if (current()) { stop(); draft.undo(); message = "" }
        }
        BlendPill(t("Как было"), false, Modifier.weight(1f), enabled = !pending && d != edit.original) { change(edit.original) }
    }
    if (canStore) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        if (stored) BlendPill(t("Открыть пробу"), false, Modifier.weight(1f), enabled = !pending) { transfer(Action.LOAD) }
        BlendPill(t("Сохранить пробу"), true, Modifier.weight(1f), enabled = !pending) {
            if (stored) confirm = true else transfer(Action.SAVE)
        }
    }
    if (confirm) ConfirmDialog(t("Заменить сохранённую пробу?"), t("Меняется только вариант B. Очередь и настройки сохраняются."),
        t("Заменить"), onConfirm = { confirm = false; transfer(Action.SAVE) }, onDismiss = { confirm = false })
    BlendPill(t("Рецепт перехода"), sharing, Modifier.fillMaxWidth(), enabled = !pending) { sharing = !sharing }
    if (sharing) {
        BlendLabel(t("Нужны те же файлы в том же порядке. В рецепте нет музыки, ссылок и имён."))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            BlendPill(t("Копировать рецепт"), false, Modifier.weight(1f), enabled = !pending) { transfer(Action.COPY) }
            BlendPill(t("Применить к пробе B"), false, Modifier.weight(1f), enabled = !pending) { transfer(Action.PASTE) }
        }
    }
    if (pending || message.isNotEmpty()) BlendLabel(if (pending) t("Загрузка…") else message)
}

@Composable
private fun ClipLane(chart: ClipLanes, left: Boolean, ref: String, duration: Double) {
    val timing = SonarApp.lyrics.blendVocals(ref, duration)?.timing
    val spans = remember(chart, timing, left) { chart.intervals(timing, left) }
    val label = (if (left) "A" else "B") + " · " + if (spans == null) t("Без разметки вокала")
        else t("Вокал") + " · " + spans.size
    Text(label, style = TypeScale.small.style(), color = Theme.textSecondary)
    val ink = Theme.text
    val accent = Theme.accent
    val description = spans?.joinToString { (start, end) ->
        fun at(v: Float) = t("{n} с", mapOf("n" to "%.2f".format(v * chart.seconds)))
        at(start) + " – " + at(end)
    }.orEmpty()
    Canvas(Modifier.fillMaxWidth().height(46.dp).semantics { if (description.isNotEmpty()) contentDescription = description }) {
        val w = size.width
        val h = size.height
        fun line(x: Float, alpha: Float) = drawLine(ink.copy(alpha = alpha), Offset(w*x, 0f), Offset(w*x, h), 1.dp.toPx())
        chart.bars.forEach { line(it, .18f) }
        chart.swap?.let { line(it, .9f) }
        spans?.forEach { (from, to) -> drawRect(accent.copy(alpha = .3f), Offset(w*from, 0f), Size(w*(to-from), h)) }
        val path = Path()
        (if (left) chart.first else chart.second).forEachIndexed { i, (x, level) ->
            val y = h * (0.94f - 0.88f * level / chart.peak)
            if (i == 0) path.moveTo(w*x, y) else path.lineTo(w*x, y)
        }
        drawPath(path, accent, style = Stroke(width = 2.dp.toPx()))
    }
}
