package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.ArtistLevel
import com.folzy.sonar.core.library.ArtistPref
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.library.Shade
import com.folzy.sonar.core.library.ShadeArtist
import com.folzy.sonar.core.library.ShadeLevel
import com.folzy.sonar.core.library.TasteHidden
import com.folzy.sonar.core.library.TasteHint
import com.folzy.sonar.core.library.TasteHintKind
import com.folzy.sonar.core.library.TasteShades
import com.folzy.sonar.core.library.TasteSource
import com.folzy.sonar.core.library.TasteSources
import com.folzy.sonar.core.library.TasteView
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.features.menus.ArtistTasteChips
import com.folzy.sonar.features.menus.ShadeChips
import com.folzy.sonar.ui.components.PlaylistCollage
import com.folzy.sonar.ui.components.SkeletonBlock
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Профиль → Вкус — порт `TasteSettingsView` iPhone (`Features/Settings/Player/ArtistTasteChips.swift`; на ПК — Плеер →
// Вкус, docs/TASTE_AUTO.md): оттенки из прослушиваний за 90 дней с уровнем на оттенок и на каждого артиста, подсказки
// «Может, чаще?», выставленное руками вне оттенков и сколько треков с 👎. Ядро — `core/library/TasteShades.kt`; заголовок и
// «Назад» рисует навигация корня. Соседей по карте у телефона нет — подсказок «Из окружения» нет, как на iPhone.

private const val HIDDEN_PREFS = "taste"
private const val SEARCH_FROM = 6
private val CollageSide = 72.dp
private val CollageRadius = 10.dp
private val IconButtonSide = 32.dp
private val ScreenTopGap = Sp.s3

/** Всё, что считается один раз при открытии экрана: сырьё, оттенки без уровней и артисты по ключу. */
private class TasteLoaded(val source: TasteSource, val base: TasteView, val byKey: Map<String, ShadeArtist>)

/** Тяжёлый расчёт — вне главного потока: журнал на десятки тысяч строк. */
private suspend fun loadTaste(): TasteLoaded = withContext(Dispatchers.Default) {
    val source = TasteSources.build(
        rows = SonarApp.playLog.rows,
        tracks = SonarApp.playLog.tracks,
        liked = SonarApp.library.liked.value,
        signals = SonarApp.history.signals,
        now = System.currentTimeMillis(),
    )
    val byKey = LinkedHashMap<String, ShadeArtist>()
    for (a in source.artists) byKey.putIfAbsent(a.key, a)
    TasteLoaded(source, TasteShades.view(source.artists, source.edges, emptyMap()), byKey)
}

/** [onPlayMix] — кнопка «Sonar Mix» в пустом состоянии (`playMyWave` iPhone). */
@Composable
fun TasteScreen(onPlayMix: () -> Unit, contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val hiddenPrefs = remember { context.getSharedPreferences(HIDDEN_PREFS, Context.MODE_PRIVATE) }
    val prefs by SonarApp.artistPrefs.prefs.collectAsState()
    val disliked by SonarApp.library.disliked.collectAsState()
    val loaded by produceState<TasteLoaded?>(null) { value = loadTaste() }
    var open by remember { mutableStateOf<String?>(null) }
    var hidden by remember { mutableStateOf(TasteHidden.decode(hiddenPrefs.getString(TasteHidden.KEY, null))) }
    var query by remember { mutableStateOf("") }

    // группы считаются раз — при загрузке; уровни оттенков — из `prefs` при каждой правке (дёшево)
    val shades = remember(loaded, prefs) {
        loaded?.base?.shades.orEmpty().map { it.copy(level = TasteShades.level(it.keys, prefs)) }
    }
    val inShades = remember(shades) { shades.flatMapTo(HashSet()) { it.keys } }
    val hints = remember(loaded, prefs, hidden) {
        loaded?.let { TasteShades.hints(it.source.artists, prefs, emptyList(), hidden, System.currentTimeMillis()) }.orEmpty()
    }
    fun hide(hint: TasteHint) {
        hidden = TasteShades.hide(hidden, hint.id, System.currentTimeMillis())
        hiddenPrefs.edit().putString(TasteHidden.KEY, TasteHidden.encode(hidden)).apply()
    }

    val direction = LocalLayoutDirection.current
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = ScreenTopGap + contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        item { com.folzy.sonar.features.onboarding.StarterTasteSection() }
        item {
            SettingsSection(
                title = t("Оттенки"),
                footer = t("Из того, что ты слушал за 90 дней. «Чаще» и «Реже» двигают артистов в Sonar Mix, «Нет» убирает их"),
            ) {
                val data = loaded
                val view = data?.base
                when {
                    data == null || view == null -> ShadesSkeleton()
                    view.total < TasteShades.MIN_PLAYS -> EmptyShades(onPlayMix)
                    else -> {
                        if (hints.isNotEmpty()) HintBlock(hints, onHide = ::hide)
                        shades.forEachIndexed { index, shade ->
                            if (index > 0 || hints.isNotEmpty()) RowDivider()
                            ShadeRow(shade, data.byKey, prefs, isOpen = open == shade.id, onToggle = { open = if (open == shade.id) null else shade.id })
                        }
                        view.rest?.let { rest ->
                            RowDivider()
                            Text(
                                text = "${t("Остальное")} · ${rest.share}% · ${rest.count} ${tn(rest.count, "артист", "артиста", "артистов")}",
                                style = TypeScale.meta.style(mono = true),
                                color = Theme.textSecondary,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3),
                            )
                        }
                    }
                }
            }
        }
        item {
            val all = ArtistPrefs.list(prefs).filter { it.id !in inShades }
            val shown = ArtistPrefs.list(prefs, query).filter { it.id !in inShades }
            SettingsSection(title = t("Вручную"), footer = t("Кого ты отметил сам и кого нет в оттенках")) {
                if (all.size > SEARCH_FROM) {
                    SearchField(query, onChange = { query = it })
                    RowDivider()
                }
                when {
                    all.isEmpty() -> Note(t("Пусто. Отметить артиста можно в меню трека или на его странице."))
                    shown.isEmpty() -> Note(t("Никого не нашлось"))
                    else -> shown.forEachIndexed { index, item ->
                        if (index > 0) RowDivider()
                        ManualRow(item.pref.name)
                    }
                }
            }
        }
        item {
            SettingsSection(title = t("Не нравится"), footer = t("Треки с отметкой «Не нравится» не попадают в Sonar Mix и похожие")) {
                if (disliked.isEmpty()) {
                    Note(t("Таких треков нет"))
                } else {
                    Text(
                        text = tracksCount(disliked.size),
                        style = TypeScale.body.style(FontWeight.Medium),
                        color = Theme.text,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3),
                    )
                }
            }
        }
    }
}

@Composable
private fun ShadesSkeleton() {
    SkeletonHost(Modifier.padding(horizontal = Sp.s4, vertical = Sp.s3)) {
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            SkeletonBlock(Modifier.fillMaxWidth(0.7f).height(14.dp), radius = 4.dp)
            SkeletonBlock(Modifier.fillMaxWidth(0.5f).height(14.dp), radius = 4.dp)
            SkeletonBlock(Modifier.fillMaxWidth(0.6f).height(14.dp), radius = 4.dp)
        }
    }
}

@Composable
private fun EmptyShades(onPlayMix: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(t("Послушай немного, и тут появятся твои оттенки"), style = TypeScale.body.style(), color = Theme.textSecondary)
        Box(
            Modifier.heightIn(min = Ctl.s).pressable(scale = 0.95f, onClick = onPlayMix).background(Theme.raisedHigh, CircleShape).padding(horizontal = Sp.s4),
            contentAlignment = Alignment.Center,
        ) {
            Text("Sonar Mix", style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
        }
    }
}

/** Уровень оттенку или артисту; «Нет» — их нет совсем: поставленные волной треки уходят из «Далее» ([keys] — `ArtistPrefs.key`). */
private fun setLevel(names: List<String>, keys: Collection<String>, level: ShadeLevel) {
    val store = SonarApp.artistPrefs
    store.replace(TasteShades.with(store.prefs.value, names, level))
    if (level == ShadeLevel.Never) PlaybackService.commands.dropArtists(keys.toSet())
}

@Composable
private fun ShadeRow(
    shade: Shade,
    byKey: Map<String, ShadeArtist>,
    prefs: Map<String, ArtistPref>,
    isOpen: Boolean,
    onToggle: () -> Unit,
) {
    val members = shade.keys.mapNotNull { byKey[it] }
    Column(
        Modifier.fillMaxWidth().animateContentSize().padding(horizontal = Sp.s4, vertical = Sp.s3),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s4)) {
            PlaylistCollage(shade.covers, CollageSide, CollageRadius)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                Text("${shade.share}%", style = TypeScale.h2.style(mono = true), color = Theme.text)
                val names = shade.names.joinToString(", ")
                Row(
                    Modifier.pressable(scale = 0.98f, onClick = onToggle).semantics { selected = isOpen },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.s1),
                ) {
                    Text(
                        text = if (shade.more > 0) t("{names} и ещё {n}", mapOf("names" to names, "n" to "${shade.more}")) else names,
                        style = TypeScale.small.style(),
                        color = Theme.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        painterResource(R.drawable.ic_chevron_down),
                        contentDescription = null,
                        tint = Theme.textSecondary,
                        modifier = Modifier.size(12.dp).rotate(if (isOpen) 180f else 0f),
                    )
                }
            }
        }
        ShadeChips(shade.level, label = t("Оттенок в Sonar Mix"), onPick = { setLevel(members.map { it.name }, shade.keys, it) })
        if (isOpen) {
            for (a in members) {
                Column(Modifier.padding(start = Sp.s4), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(a.name, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ShadeChips(
                        value = TasteShades.level(listOf(a.key), prefs) ?: ShadeLevel.Mid,
                        label = t("Артист в Sonar Mix"),
                        onPick = { setLevel(listOf(a.name), listOf(a.key), it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HintBlock(hints: List<TasteHint>, onHide: (TasteHint) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(t("Может, чаще?"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
        for (hint in hints) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Text(hintText(hint), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
                Box(
                    Modifier
                        .heightIn(min = Ctl.s)
                        .pressable(scale = 0.95f) {
                            SonarApp.artistPrefs.set(hint.name, hint.level)
                            onHide(hint)
                        }
                        .background(Theme.raisedHigh, CircleShape)
                        .padding(horizontal = Sp.s3),
                    contentAlignment = Alignment.Center,
                ) {
                    val title = if (hint.level == ArtistLevel.More) ShadeLevel.More.titleKey else ShadeLevel.Less.titleKey
                    Text(t(title), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
                }
                CloseButton(t("Скрыть")) { onHide(hint) }
            }
        }
    }
}

private fun hintText(hint: TasteHint): String = when (hint.kind) {
    TasteHintKind.Listening -> t("Слушаешь {artist}, включать чаще?", mapOf("artist" to hint.name))
    TasteHintKind.Around -> t("Из окружения {artist}: {name}", mapOf("artist" to hint.from.orEmpty(), "name" to hint.name))
    TasteHintKind.Skips -> t("{artist} часто пропускаешь. Ставить реже?", mapOf("artist" to hint.name))
}

@Composable
private fun CloseButton(description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(IconButtonSide).pressable(scale = 0.85f, onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun ManualRow(name: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = name,
                style = TypeScale.body.style(FontWeight.Medium),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            CloseButton(t("Убрать")) { SonarApp.artistPrefs.set(name, null) }
        }
        ArtistTasteChips(name)
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit) {
    val style = TypeScale.body.style().copy(color = Theme.text)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(Theme.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = Ctl.l).padding(horizontal = Sp.s4), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(t("Найти артиста"), style = style.copy(color = Theme.textTertiary))
                inner()
            }
        },
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = TypeScale.small.style(),
        color = Theme.textSecondary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3),
    )
}
