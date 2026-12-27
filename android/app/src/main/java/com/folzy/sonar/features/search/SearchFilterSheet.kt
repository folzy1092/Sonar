package com.folzy.sonar.features.search

import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.blend.BlendCamelot
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.features.settings.ActionRow
import com.folzy.sonar.features.settings.LinkRow
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchFilterSheet(controller: SearchController, state: SearchState, close: () -> Unit) {
    var filters by remember(state.viewKey()) { mutableStateOf(state.filters) }
    var service by remember(state.service) { mutableStateOf(state.service) }
    var remove by remember { mutableStateOf<SavedSearch?>(null) }
    val request = SavedSearch(state.query.trim(), service, if (filters.active) SearchKind.Tracks else state.kind, state.offline, filters)
    val saved = state.saved.filter { it.offline == state.offline }
    fun apply(save: Boolean) {
        controller.applyFilters(state, filters, service, save)
        close()
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = Sp.gutter, vertical = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
            SettingsSection(t("Фильтры поиска"), footer = t("Фильтры применяются к найденным трекам.")) {
                if (state.offline) {
                    val available = ServiceRegistry.all.filter { it.implemented }
                    val choices = listOf(null to t("Любой сервис")) + available.map { it.id.raw to t(it.name) }
                    Picker(R.drawable.ic_filter, t("Источник"), choices, filters.localService) {
                        filters = filters.copy(localService = it)
                    }
                } else {
                    val choices = state.available.ifEmpty { listOf(Service.Soundcloud) }.map { it to t(it.title) }
                    Picker(R.drawable.ic_filter, t("Источник"), choices, service) { service = it }
                    RowDivider()
                    ToggleRow(R.drawable.ic_download, t("Доступно офлайн"), null, filters.downloaded,
                        { filters = filters.copy(downloaded = it) })
                }
                RowDivider()
                Row(Modifier.fillMaxWidth().padding(Sp.s4), verticalAlignment = Alignment.CenterVertically) {
                    Text(t("Год выпуска"), Modifier.weight(1f), color = Theme.text, style = TypeScale.body.style())
                    NumberBox(filters.year, t("Год выпуска"), 4) { filters = filters.copy(year = it) }
                }
                RowDivider()
                RangeRow(t("Длительность, с"), filters.secondsFrom, filters.secondsTo, 6) { from, to ->
                    filters = filters.copy(secondsFrom = from, secondsTo = to)
                }
                RowDivider()
                ToggleRow(R.drawable.ic_wave, t("Без анализа"), null, filters.unanalyzed, { selected ->
                    filters = filters.copy(unanalyzed = selected, bpmFrom = null, bpmTo = null, key = null)
                })
                if (!filters.unanalyzed) {
                    RangeRow("BPM", filters.bpmFrom, filters.bpmTo, 3) { from, to ->
                        filters = filters.copy(bpmFrom = from, bpmTo = to)
                    }
                    RowDivider()
                    val keys = listOf(null to t("Любая тональность")) + (0..23).map { it to BlendCamelot.name(it) }.sortedBy { it.second.padStart(3, '0') }
                    Picker(R.drawable.ic_key, t("Тональность"), keys, filters.key) { filters = filters.copy(key = it) }
                }
            }
            if (!filters.valid) {
                Text(t("Проверь год и границы диапазонов."), color = Theme.danger, style = TypeScale.small.style())
            }
            if (LocalConfiguration.current.keyboard == Configuration.KEYBOARD_QWERTY) {
                Text(t("Меню трека — Shift + F10, поставить следующим — Ctrl + Enter."),
                    color = Theme.textSecondary, style = TypeScale.small.style())
            }
            SettingsSection(null) {
                ActionRow(t("Готово"), { apply(false) }, enabled = filters.valid)
                if (request.valid && request !in saved) {
                    RowDivider()
                    ActionRow(t("Сохранить поиск"), { apply(true) })
                }
                if (filters.active) {
                    RowDivider()
                    ActionRow(t("Сбросить фильтры"), { filters = SearchFilters() }, color = Theme.text)
                }
            }
            if (saved.isNotEmpty()) {
                SettingsSection(t("Сохранённые поиски")) {
                    saved.forEachIndexed { i, item ->
                        if (i > 0) RowDivider()
                        val enabled = item.available(state)
                        Row(Modifier.padding(start = Sp.s4, end = Sp.s1), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).pressable(enabled = enabled, onClick = { controller.restore(item); close() })
                                .padding(vertical = Sp.s3)) {
                                Text(item.query, color = Theme.text, style = TypeScale.body.style())
                                Text(if (enabled) item.description() else t("Сервис не подключён"),
                                    color = Theme.textSecondary, style = TypeScale.small.style())
                            }
                            CircleButton(R.drawable.ic_trash, t("Удалить сохранённый поиск"), onClick = { remove = item })
                        }
                    }
                }
            }
        }
    }
    remove?.let { item ->
        ConfirmDialog(t("Удалить сохранённый поиск"), item.query, t("Удалить"),
            onConfirm = { controller.remove(item); remove = null }, onDismiss = { remove = null }, destructive = true)
    }
}

private fun SavedSearch.description(): String {
    val saved = this
    return buildList {
        add(if (offline) t("Офлайн") else t(service.title))
        add(kindTitle(saved.kind))
        filters.localService?.let { source -> ServiceRegistry.byKey(source)?.let { add(t(it.name)) } }
        if (filters.downloaded) add(t("Доступно офлайн"))
        filters.year?.let { add(it.toString()) }
        fun range(title: String, a: Int?, b: Int?) {
            if (a != null || b != null) add("$title ${a ?: "…"}–${b ?: "…"}")
        }
        range(t("Длительность, с"), filters.secondsFrom, filters.secondsTo)
        range("BPM", filters.bpmFrom, filters.bpmTo)
        filters.key?.let { add(BlendCamelot.name(it)) }
        if (filters.unanalyzed) add(t("Без анализа"))
    }.joinToString(" · ")
}

@Composable
private fun <T> Picker(icon: Int, label: String, choices: List<Pair<T, String>>, value: T, select: (T) -> Unit) {
    val chosen = choices.firstOrNull { it.first == value }?.second ?: t("Сервис не подключён")
    if (choices.size < 2) {
        Text("$label · $chosen", Modifier.padding(Sp.s4), style = TypeScale.body.style(), color = Theme.text)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Box {
        LinkRow(icon, label, chosen, onClick = { expanded = true })
        PopupMenu(expanded, { expanded = false }, choices.map { (v, text) -> MenuItem(text, { select(v) }, selected = value == v) })
    }
}

@Composable
private fun RangeRow(title: String, from: Int?, to: Int?, digits: Int, change: (Int?, Int?) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(title, style = TypeScale.body.style(), color = Theme.text)
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            NumberBox(from, t("От"), digits, Modifier.weight(1f), title) { change(it, to) }
            NumberBox(to, t("До"), digits, Modifier.weight(1f), title) { change(from, it) }
        }
    }
}

@Composable
private fun NumberBox(
    value: Int?, label: String, digits: Int, modifier: Modifier = Modifier.width(108.dp), group: String? = null,
    set: (Int?) -> Unit,
) {
    BasicTextField(
        value = value?.toString().orEmpty(),
        onValueChange = { set(it.filter(Char::isDigit).take(digits).toIntOrNull()) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true,
        textStyle = TypeScale.small.style(mono = true).copy(color = Theme.text, textAlign = TextAlign.Center),
        cursorBrush = SolidColor(Theme.text),
        modifier = modifier.heightIn(min = 48.dp).background(Theme.surface, CircleShape).semantics {
            contentDescription = if (group == null) label else "$group · $label"
        },
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                if (value == null) Text(label, Modifier.clearAndSetSemantics { }, style = TypeScale.small.style(), color = Theme.textSecondary)
                inner()
            }
        },
    )
}
