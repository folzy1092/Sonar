package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.smart.SmartCmp
import com.folzy.sonar.core.smart.SmartCondition
import com.folzy.sonar.core.smart.SmartEngine
import com.folzy.sonar.core.smart.SmartField
import com.folzy.sonar.core.smart.SmartHistory
import com.folzy.sonar.core.smart.SmartIs
import com.folzy.sonar.core.smart.SmartMatch
import com.folzy.sonar.core.smart.SmartOutcome
import com.folzy.sonar.core.smart.SmartRules
import com.folzy.sonar.core.smart.SmartRulesJson
import com.folzy.sonar.core.smart.SmartRunner
import com.folzy.sonar.core.smart.SmartSort
import com.folzy.sonar.core.smart.SmartSortBy
import com.folzy.sonar.core.smart.SmartSource
import com.folzy.sonar.core.smart.SmartSources
import com.folzy.sonar.core.smart.SmartTemplate
import com.folzy.sonar.core.smart.SmartWhen
import com.folzy.sonar.core.storage.MOOD_KEYS
import com.folzy.sonar.core.storage.PlaylistDuration
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Конструктор умного плейлиста — порт `ios/Sonar/Features/Library/SmartEditorSheet.swift` (iPhone; на ПК `SmartEditor.svelte`):
// шаблоны (у нового), название, источник, условия (все / любое), порядок и лимит; внизу — сколько треков подходит прямо сейчас.
// Отличие от iPhone: выбор плейлиста-источника — не вложенное меню, а один список («Любимые», «Всё прослушанное», свои плейлисты).

private val SheetPadding = Sp.gutter
private val ChipHeight = 36.dp
private val NumberWidth = 64.dp
private val RowRadius = 18.dp
private val NameHeight = 54.dp
private val SectionGap = Sp.s5
private val InnerGap = 10.dp
private val ChipPadding = 14.dp
private val NamePadding = 18.dp
private val TitleIconGap = 6.dp
private val SectionTitleSize = 13.sp
private const val PREVIEW_DEBOUNCE_MS = 150L
private const val SURFACE_ALPHA = 0.92f
private const val ROW_ALPHA = 0.6f
private const val PREVIEW_ALPHA = 0.7f
private const val DISABLED_ALPHA = 0.4f
private const val MAX_DIGITS = 6
private const val SECONDS_IN_MINUTE = 60.0

/** Что открыть в конструкторе: новый умный плейлист (`editing == null`) или правка существующего. */
data class SmartDraft(val editing: String?, val name: String, val rules: SmartRules) {
    companion object {
        val blank: SmartDraft get() = SmartDraft(editing = null, name = "", rules = SmartRules.blank)

        /** В Bundle попадают имя и правила, без списка найденных треков. */
        internal fun encode(draft: SmartDraft) = arrayListOf(
            draft.editing.orEmpty(), draft.name, SmartRulesJson.encode(draft.rules).toString(),
        )

        internal fun decodeRules(raw: String): SmartRules? {
            val json = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) }.getOrNull() ?: return null
            return SmartRulesJson.decode(json)
        }

        internal fun decode(parts: List<String>): SmartDraft? {
            if (parts.size != 3) return null
            return SmartDraft(parts[0].takeIf(String::isNotEmpty), parts[1], decodeRules(parts[2]) ?: return null)
        }

        val saver = Saver<SmartDraft?, ArrayList<String>>(
            save = { draft -> draft?.let(::encode) }, restore = ::decode,
        )
    }
}

/** Заголовки порядка: поле и ключ строки для `t()` — как `sortTitles` на iPhone. */
private val SortTitles = listOf(
    SmartSortBy.Added to "По дате добавления",
    SmartSortBy.Plays to "По числу прослушиваний",
    SmartSortBy.LastPlayed to "По последнему прослушиванию",
    SmartSortBy.Title to "По названию",
    SmartSortBy.Artist to "По исполнителю",
    SmartSortBy.Duration to "По длительности",
)

/** @param onDone id созданного или изменённого плейлиста; лист закрывается после него. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartEditorSheet(draft: SmartDraft, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val store = SonarApp.smart
    val editing = draft.editing
    var name by rememberSaveable(editing) { mutableStateOf(draft.name) }
    val rulesSaver = remember {
        Saver<SmartRules, String>(
            save = { SmartRulesJson.encode(it).toString() },
            restore = { SmartDraft.decodeRules(it) },
        )
    }
    var rules by rememberSaveable(editing, stateSaver = rulesSaver) { mutableStateOf(draft.rules) }
    val history by produceState(SmartHistory(emptyList())) { value = withContext(Dispatchers.Default) { SmartRunner.history(SonarApp.playLog, SonarApp.history.signals) } }
    val liked by SonarApp.library.liked.collectAsState()
    val likedAt by SonarApp.library.likedAt.collectAsState()
    val moods by SonarApp.library.moods.collectAsState()
    val playlists by SonarApp.playlists.playlists.collectAsState()

    val normalized = rules.normalized
    val problem = SmartEngine.problem(normalized)
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    // любая правка названия или правил убирает прошлую ошибку сохранения
    LaunchedEffect(name, rules) { saveError = null }
    val canSave = PlaylistMath.cleanName(name) != null && problem == null && !saving
    // пересчёт — не на главном потоке и не на каждую цифру: ждём паузу в правках, прошлый расчёт отменяется
    val outcome by produceState<SmartPreview?>(null, normalized, history, liked, likedAt, playlists, moods) {
        value = null
        delay(PREVIEW_DEBOUNCE_MS)
        value = withContext(Dispatchers.Default) { preview(normalized, liked, likedAt, playlists, moods, history) }
    }

    fun save() {
        if (saving) return
        saving = true
        val id = if (editing != null) editing.takeIf { store.update(it, name, normalized) } else store.create(name, normalized)
        if (id == null) {
            // плейлист мог исчезнуть, пока лист открыт: лист остаётся, человек видит, что не сохранилось
            saving = false
            saveError = t("Не удалось сохранить плейлист. Попробуй ещё раз.")
            return
        }
        onDone(id)
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = 720.dp,
        containerColor = Theme.background,
    ) {
        Column(Modifier.navigationBarsPadding().imePadding().fillMaxHeight()) {
            Header(editing == null, canSave, onClose = onDismiss, onSave = ::save, modifier = Modifier.padding(horizontal = SheetPadding))
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = SheetPadding, vertical = Sp.s4),
                verticalArrangement = Arrangement.spacedBy(SectionGap),
            ) {
                if (editing == null) Templates(rules) { template ->
                    name = t(template.name)
                    rules = template.rules
                }
                NameField(name) { name = it }
                Section(t("Откуда брать треки")) { SourcePicker(rules.source, playlists.map { it.id to it.name }) { rules = rules.copy(source = it) } }
                Section(t("Условия")) { Conditions(rules) { rules = it } }
                Section(t("Порядок и лимит")) { Order(rules) { rules = it } }
                outcome?.examples?.forEach { (title, numbers) ->
                    Text(title + " · " + t("Совпали условия {numbers}", mapOf("numbers" to numbers)),
                        style = TypeScale.small.style(), color = Theme.textSecondary)
                }
            }
            saveError?.let { message ->
                Text(
                    message,
                    style = TypeScale.small.style(FontWeight.Medium),
                    color = Theme.danger,
                    modifier = Modifier.padding(horizontal = SheetPadding).padding(bottom = Sp.s2),
                )
            }
            Preview(problem, outcome?.outcome, Modifier.padding(horizontal = SheetPadding).padding(bottom = Sp.s3))
        }
    }
}

private data class SmartPreview(val outcome: SmartOutcome, val examples: List<Pair<String, String>> = emptyList())

/** Что подходит под правила прямо сейчас; чистая функция, зовётся на фоновом потоке. */
private fun preview(
    rules: SmartRules,
    liked: List<Track>,
    likedAt: Map<String, Long>,
    playlists: List<SonarPlaylist>,
    moods: Map<String, List<String>>,
    history: SmartHistory,
): SmartPreview {
    if (SmartEngine.problem(rules) != null) return SmartPreview(SmartOutcome.Invalid)
    val list = SmartSources.candidates(rules.source, liked, likedAt, playlists, SonarApp.playLog.tracks, history, moods)
        ?: return SmartPreview(SmartOutcome.SourceMissing)
    val now = System.currentTimeMillis()
    val matches = SmartEngine.evaluate(rules, list, history, now)
    val examples = if (rules.conditions.isEmpty()) emptyList() else matches.take(3).mapNotNull { track ->
        val item = list.firstOrNull { it.track.ref == track.ref } ?: return@mapNotNull null
        track.title to SmartEngine.reasons(rules, item, history, now).joinToString(", ")
    }
    return SmartPreview(SmartOutcome.Tracks(matches), examples)
}

// region Шапка и верх

@Composable
private fun Header(creating: Boolean, canSave: Boolean, onClose: () -> Unit, onSave: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CircleButton(R.drawable.ic_close, t("Отмена"), onClick = onClose, size = Ctl.l)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_sliders_fill), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(IconSize.m))
            Text(
                text = if (creating) t("Умный плейлист") else t("Правила плейлиста"),
                style = TypeScale.body.style(FontWeight.SemiBold),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = TitleIconGap),
            )
        }
        CircleButton(
            icon = R.drawable.ic_check,
            contentDescription = if (creating) t("Создать") else t("Сохранить"),
            onClick = { if (canSave) onSave() },
            size = Ctl.l,
            modifier = Modifier.alpha(if (canSave) 1f else DISABLED_ALPHA),
        )
    }
}

@Composable
private fun Templates(rules: SmartRules, onPick: (SmartTemplate) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        for (template in SmartTemplate.all) {
            val selected = rules == template.rules
            Box(
                Modifier
                    .height(ChipHeight)
                    .pressable(scale = 0.95f) { onPick(template) }
                    .background(if (selected) Theme.accent else Theme.raised.copy(alpha = SURFACE_ALPHA), CircleShape)
                    .padding(horizontal = ChipPadding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = t(template.name),
                    style = TypeScale.small.style(FontWeight.Medium),
                    color = if (selected) Theme.accentInk else Theme.text,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun NameField(name: String, onChange: (String) -> Unit) {
    BasicTextField(
        value = name,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TypeScale.h2.style().copy(color = Theme.text),
        cursorBrush = SolidColor(Theme.text),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier
            .fillMaxWidth()
            .height(NameHeight)
            .background(Theme.raised.copy(alpha = SURFACE_ALPHA), RoundedCornerShape(RowRadius))
            .semantics { contentDescription = t("Название") }
            .padding(horizontal = NamePadding),
        decorationBox = { inner ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                if (name.isEmpty()) {
                    Text(t("Например, «Вечерний топ»"), Modifier.clearAndSetSemantics { }, style = TypeScale.h2.style(), color = Theme.textTertiary, maxLines = 1)
                }
                inner()
            }
        },
    )
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(InnerGap)) {
        Text(title, style = TypeScale.meta.style(FontWeight.SemiBold).copy(fontSize = SectionTitleSize), color = Theme.textSecondary)
        content()
    }
}

// endregion

// region Источник

@Composable
private fun SourcePicker(source: SmartSource, own: List<Pair<String, String>>, onPick: (SmartSource) -> Unit) {
    val title = when (source) {
        SmartSource.Liked -> t("Любимые")
        SmartSource.Played -> t("Всё прослушанное")
        is SmartSource.Playlist -> own.firstOrNull { it.first == source.id }?.second ?: t("Плейлист")
    }
    val items = buildList {
        add(MenuItem(t("Любимые"), { onPick(SmartSource.Liked) }, selected = source == SmartSource.Liked))
        add(MenuItem(t("Всё прослушанное"), { onPick(SmartSource.Played) }, selected = source == SmartSource.Played))
        if (own.isEmpty()) add(MenuItem(t("Своих плейлистов пока нет"), {}))
        for ((id, playlistName) in own) {
            add(MenuItem(playlistName, { onPick(SmartSource.Playlist(id)) }, selected = (source as? SmartSource.Playlist)?.id == id))
        }
    }
    SmartChip(title, items, wide = true)
}

// endregion

// region Условия

@Composable
private fun Conditions(rules: SmartRules, onChange: (SmartRules) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        if (rules.conditions.size >= 2) {
            val all = t("подходят все")
            val any = t("подходит любое")
            SmartChip(
                text = if (rules.match == SmartMatch.All) all else any,
                items = listOf(
                    MenuItem(all, { onChange(rules.copy(match = SmartMatch.All)) }, selected = rules.match == SmartMatch.All),
                    MenuItem(any, { onChange(rules.copy(match = SmartMatch.Any)) }, selected = rules.match == SmartMatch.Any),
                ),
            )
        }
        if (rules.conditions.isEmpty()) {
            Text(t("Без условий — все треки источника."), style = TypeScale.small.style(), color = Theme.textSecondary)
        }
        rules.conditions.forEachIndexed { index, condition ->
            key(index) {
                val code = rules.codes.getOrNull(index) ?: 1
                val sign = if (code < 0) -1 else 1
                val grouped = code == sign * 2
                val all = rules.match == SmartMatch.All
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
                    Text(t("Условие {n}", mapOf("n" to (index + 1).toString())), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
                    if (index > 0) {
                        val root = if (all) t("И") else t("ИЛИ")
                        val group = if (all) t("ИЛИ в группе") else t("И в группе")
                        SmartChip(if (grouped) group else root, listOf(
                            MenuItem(root, { onChange(rules.setCode(index, sign)) }, selected = !grouped),
                            MenuItem(group, { onChange(rules.setCode(index, sign * 2)) }, selected = grouped),
                        ))
                    }
                    Text(t("НЕ"), style = TypeScale.small.style(FontWeight.Medium),
                        color = if (code < 0) Theme.accent else Theme.textSecondary,
                        modifier = Modifier.pressable(scale = 0.96f) { onChange(rules.setCode(index, -code)) }
                            .background(if (code < 0) Theme.accentSoft else Color.Transparent, CircleShape)
                            .padding(Sp.s3))
                }
                ConditionRow(
                    condition = condition,
                    onChange = { next -> onChange(rules.copy(conditions = rules.conditions.mapIndexed { i, c -> if (i == index) next else c })) },
                    onRemove = { onChange(rules.removeAt(index)) },
                )
            }
        }
        if (rules.conditions.size < SmartRules.MAX_CONDITIONS) AddCondition { field -> onChange(rules.append(field.makeDefault())) }
    }
}

@Composable
private fun AddCondition(onAdd: (SmartField) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .height(Ctl.m)
                .pressable(scale = 0.96f) { open = true }
                .background(Theme.accentSoft, CircleShape)
                .padding(horizontal = ChipPadding),
            horizontalArrangement = Arrangement.spacedBy(Sp.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(IconSize.m))
            Text(t("Добавить условие"), style = TypeScale.small.style(FontWeight.Medium), color = Theme.accent, maxLines = 1)
        }
        PopupMenu(open, { open = false }, SmartField.entries.map { field -> MenuItem(fieldTitle(field), { onAdd(field) }) })
    }
}

private fun fieldTitle(field: SmartField): String = when (field) {
    SmartField.Plays -> t("Сколько раз слушал")
    SmartField.LastPlayed -> t("Когда слушал последний раз")
    SmartField.Added -> t("Когда добавлен")
    SmartField.Service -> t("Сервис")
    SmartField.Artist -> t("Исполнитель")
    SmartField.Duration -> t("Длительность")
    SmartField.NoSkips -> t("Только без пропусков")
    SmartField.Mood -> t("Настроение трека")
}

/** Подпись настроения — ключ `t()` с контекстом, как `TrackMoods.label` iPhone. */
internal fun moodLabel(key: String): String = when (key) {
    "run" -> t("тег::Бег")
    "work" -> t("тег::Работа")
    "night" -> t("тег::Ночь")
    "sleep" -> t("тег::Сон")
    "chill" -> t("тег::Отдых")
    "sad" -> t("тег::Грусть")
    "party" -> t("тег::Вечеринка")
    else -> key
}

/** Одно условие: подпись, сравнение и значение. Значение меняется копией условия. */
@Composable
private fun ConditionRow(condition: SmartCondition, onChange: (SmartCondition) -> Unit, onRemove: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Theme.raised.copy(alpha = ROW_ALPHA), RoundedCornerShape(RowRadius)).padding(Sp.s3),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s2)) { ConditionControls(condition, onChange) }
        Box(
            Modifier
                .size(Ctl.s)
                .pressable(scale = 0.9f, onClick = onRemove)
                .semantics { contentDescription = t("Убрать условие") }
                .background(Theme.raised, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.s))
        }
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, style = TypeScale.small.style(), color = Theme.textSecondary, modifier = modifier)
}

@Composable
private fun ConditionControls(condition: SmartCondition, onChange: (SmartCondition) -> Unit) {
    val days = t("Дней")
    when (condition) {
        is SmartCondition.Plays -> {
            Hint(t("Прослушиваний"))
            Line {
                CmpMenu(condition.op) { onChange(condition.copy(op = it)) }
                NumberField(condition.value, t("Сколько раз")) { onChange(condition.copy(value = it)) }
            }
            Line {
                Hint(t("за"))
                NumberField(condition.days ?: 0, days) { onChange(condition.copy(days = it.takeIf { n -> n != 0 })) }
                Hint(if ((condition.days ?: 0) > 0) t("дн.") else t("дн. (0 — за всё время)"), Modifier.weight(1f, fill = false))
            }
        }
        is SmartCondition.LastPlayed -> {
            Hint(t("Последний раз слушал"))
            Line {
                val before = t("раньше, чем")
                val after = t("позже, чем")
                SmartChip(
                    text = if (condition.op == SmartWhen.Before) before else after,
                    items = listOf(
                        MenuItem(before, { onChange(condition.copy(op = SmartWhen.Before)) }, selected = condition.op == SmartWhen.Before),
                        MenuItem(after, { onChange(condition.copy(op = SmartWhen.After)) }, selected = condition.op == SmartWhen.After),
                    ),
                )
                NumberField(condition.days, days) { onChange(condition.copy(days = it)) }
                Hint(t("дн. назад"), Modifier.weight(1f, fill = false))
            }
        }
        is SmartCondition.Added -> {
            Hint(t("Добавлен за последние"))
            Line {
                NumberField(condition.days, days) { onChange(condition.copy(days = it)) }
                Hint(t("дн."))
            }
        }
        is SmartCondition.Service -> {
            Hint(t("Сервис"))
            Line {
                IsMenu(condition.op) { onChange(condition.copy(op = it)) }
                val current = ServiceID.entries.firstOrNull { it.raw == condition.value }
                SmartChip(
                    text = current?.let { t(ServiceRegistry.info(it).name) } ?: "—",
                    items = ServiceRegistry.implemented.map { info ->
                        MenuItem(t(info.name), { onChange(condition.copy(value = info.id.raw)) }, selected = info.id == current)
                    },
                )
            }
        }
        is SmartCondition.Artist -> {
            Hint(t("Исполнитель"))
            Line {
                IsMenu(condition.op) { onChange(condition.copy(op = it)) }
                TextBox(condition.value, t("Имя или часть имени"), Modifier.weight(1f)) { onChange(condition.copy(value = it)) }
            }
        }
        is SmartCondition.Duration -> {
            Hint(t("Длительность"))
            Line {
                CmpMenu(condition.op) { onChange(condition.copy(op = it)) }
                NumberField(Math.round(condition.value / SECONDS_IN_MINUTE).toInt(), t("Минут")) { onChange(condition.copy(value = it * SECONDS_PER_MINUTE)) }
                Hint(t("мин"))
            }
        }
        SmartCondition.NoSkips -> Hint(t("Хотя бы одно прослушивание и ни одного пропуска в истории этого устройства"))
        is SmartCondition.Mood -> {
            Hint(t("Свой тег"))
            Line {
                IsMenu(condition.op) { onChange(condition.copy(op = it)) }
                SmartChip(
                    text = if (condition.value in MOOD_KEYS) moodLabel(condition.value) else "—",
                    items = MOOD_KEYS.map { key -> MenuItem(moodLabel(key), { onChange(condition.copy(value = key)) }, selected = key == condition.value) },
                )
            }
        }
    }
}

private const val SECONDS_PER_MINUTE = 60

@Composable
private fun Line(content: @Composable RowScope.() -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) { content() }
}

@Composable
private fun CmpMenu(op: SmartCmp, onPick: (SmartCmp) -> Unit) {
    val gte = t("не меньше")
    val lte = t("не больше")
    SmartChip(
        text = if (op == SmartCmp.Gte) gte else lte,
        items = listOf(
            MenuItem(gte, { onPick(SmartCmp.Gte) }, selected = op == SmartCmp.Gte),
            MenuItem(lte, { onPick(SmartCmp.Lte) }, selected = op == SmartCmp.Lte),
        ),
    )
}

@Composable
private fun IsMenu(op: SmartIs, onPick: (SmartIs) -> Unit) {
    val yes = t("условие::это")
    val no = t("условие::не")
    SmartChip(
        text = if (op == SmartIs.Is) yes else no,
        items = listOf(
            MenuItem(yes, { onPick(SmartIs.Is) }, selected = op == SmartIs.Is),
            MenuItem(no, { onPick(SmartIs.Not) }, selected = op == SmartIs.Not),
        ),
    )
}

// endregion

// region Порядок

@Composable
private fun Order(rules: SmartRules, onChange: (SmartRules) -> Unit) {
    val sort = rules.sort ?: SmartSort(SmartSortBy.Added)
    val desc = t("сначала больше / новее")
    val asc = t("сначала меньше / старее")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(InnerGap)) {
        Line {
            SmartChip(
                text = t(SortTitles.firstOrNull { it.first == sort.by }?.second ?: SortTitles[0].second),
                items = SortTitles.map { (by, title) -> MenuItem(t(title), { onChange(rules.copy(sort = sort.copy(by = by))) }, selected = by == sort.by) },
                modifier = Modifier.weight(1f, fill = false),
            )
            SmartChip(
                text = if (sort.desc) desc else asc,
                items = listOf(
                    MenuItem(desc, { onChange(rules.copy(sort = sort.copy(desc = true))) }, selected = sort.desc),
                    MenuItem(asc, { onChange(rules.copy(sort = sort.copy(desc = false))) }, selected = !sort.desc),
                ),
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        Line {
            if (sort.by == SmartSortBy.Plays) {
                Hint(t("за"))
                NumberField(sort.days ?: 0, t("Дней")) { onChange(rules.copy(sort = sort.copy(days = it.takeIf { n -> n != 0 }))) }
                Hint(t("дн."))
            }
            Hint(t("Лимит треков"), Modifier.weight(1f, fill = false))
            NumberField(rules.limit ?: 0, t("Лимит треков")) { onChange(rules.copy(limit = it.takeIf { n -> n != 0 })) }
        }
    }
}

// endregion

// region Сейчас подходит

@Composable
private fun Preview(problem: String?, outcome: SmartOutcome?, modifier: Modifier = Modifier) {
    val text = when {
        problem != null -> t(problem)
        outcome == null -> "…"
        outcome is SmartOutcome.Invalid -> t("Правила не читаются")
        outcome is SmartOutcome.SourceMissing -> t("Исходного плейлиста больше нет")
        outcome.tracks.isEmpty() -> t("Пока ни один трек не подходит")
        else -> {
            val ms = outcome.tracks.sumOf { it.durationMs.toLong() }
            t("Подходит: {tracks}, {time}", mapOf("tracks" to tracksCount(outcome.tracks.size), "time" to PlaylistDuration.text(ms)))
        }
    }
    val color = if (problem == null) Theme.text else Theme.danger
    Row(
        modifier.fillMaxWidth().background(Theme.raised.copy(alpha = PREVIEW_ALPHA), RoundedCornerShape(RowRadius)).padding(Sp.s4),
        horizontalArrangement = Arrangement.spacedBy(InnerGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(R.drawable.ic_sliders_fill),
            contentDescription = null,
            tint = if (problem == null) Theme.accent else Theme.danger,
            modifier = Modifier.size(IconSize.m),
        )
        Text(text, style = TypeScale.small.style(FontWeight.Medium), color = color, modifier = Modifier.weight(1f))
    }
}

// endregion

// region Мелкие элементы

/** Капсула-выбор: текущее значение и стрелка; список открывается по нажатию. */
@Composable
internal fun SmartChip(text: String, items: List<MenuItem>, modifier: Modifier = Modifier, wide: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    Box(if (wide) modifier.fillMaxWidth() else modifier) {
        Row(
            Modifier
                .then(if (wide) Modifier.fillMaxWidth() else Modifier)
                .height(ChipHeight)
                .pressable(scale = 0.97f) { open = true }
                .background(Theme.raised.copy(alpha = SURFACE_ALPHA), CircleShape)
                .padding(horizontal = ChipPadding),
            horizontalArrangement = Arrangement.spacedBy(TitleIconGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                style = TypeScale.small.style(FontWeight.SemiBold),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = wide),
            )
            Icon(painterResource(R.drawable.ic_chevron_down), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.s))
        }
        PopupMenu(open, { open = false }, items)
    }
}

/** Поле числа: только цифры, пусто — 0. */
@Composable
private fun NumberField(value: Int, label: String, onChange: (Int) -> Unit) {
    var text by remember { mutableStateOf(if (value == 0) "" else value.toString()) }
    // значение поменялось снаружи (шаблон, другая строка) — поле показывает его
    LaunchedEffect(value) { if ((text.toIntOrNull() ?: 0) != value) text = if (value == 0) "" else value.toString() }
    BasicTextField(
        value = text,
        onValueChange = { raw ->
            val digits = raw.filter(Char::isDigit).take(MAX_DIGITS)
            text = digits
            onChange(digits.toIntOrNull() ?: 0)
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = TypeScale.small.style(mono = true).copy(color = Theme.text, textAlign = TextAlign.Center),
        cursorBrush = SolidColor(Theme.text),
        modifier = Modifier
            .width(NumberWidth)
            .height(ChipHeight)
            .background(Theme.surface, CircleShape)
            .semantics { contentDescription = label },
        decorationBox = { inner ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (text.isEmpty()) Text("0", Modifier.clearAndSetSemantics { }, style = TypeScale.small.style(mono = true), color = Theme.textTertiary)
                inner()
            }
        },
    )
}

@Composable
internal fun TextBox(value: String, placeholder: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TypeScale.small.style().copy(color = Theme.text),
        cursorBrush = SolidColor(Theme.text),
        modifier = modifier.height(ChipHeight).background(Theme.surface, CircleShape).semantics { contentDescription = placeholder },
        decorationBox = { inner ->
            Box(Modifier.fillMaxSize().padding(horizontal = Sp.s3), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(placeholder, Modifier.clearAndSetSemantics { }, style = TypeScale.small.style(), color = Theme.textTertiary, maxLines = 1)
                inner()
            }
        },
    )
}

// endregion
