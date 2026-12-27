package com.folzy.sonar.features.home

import androidx.compose.runtime.collectAsState
import com.folzy.sonar.core.share.LocalSettings
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

internal enum class HomeSection(val label: String, val icon: Int) {
    recap("Итоги", R.drawable.ic_calendar),
    resume("Продолжить", R.drawable.ic_play),
    liked("Любимые", R.drawable.ic_heart),
    friends("Сейчас слушают друзья", R.drawable.ic_user_heart),
    community("Сообщество", R.drawable.ic_user),
    server("Чарты Sonar", R.drawable.ic_chart),
    mixes("Для тебя", R.drawable.ic_wave),
    recent("Недавнее", R.drawable.ic_history),
    releases("Свежие релизы", R.drawable.ic_disc),
}

/** Пустой порядок оставляет исходную композицию данной плотности. Видимость от неё не зависит. */
internal data class HomeLayout(val order: List<HomeSection> = emptyList(), val hidden: Set<HomeSection> = emptySet()) {
    fun ordered(grid: Boolean): List<HomeSection> {
        val base = if (!grid) HomeSection.entries else run {
            listOf(HomeSection.recap, HomeSection.resume, HomeSection.liked, HomeSection.mixes, HomeSection.recent, HomeSection.friends,
                HomeSection.community, HomeSection.server, HomeSection.releases)
        }
        return (order + base).distinct()
    }
    fun visible(grid: Boolean) = ordered(grid).filterNot(hidden::contains)

    fun moved(grid: Boolean, id: HomeSection, step: Int): HomeLayout {
        val list = ordered(grid).toMutableList()
        val from = list.indexOf(id)
        val to = from + step
        if (from < 0 || to !in list.indices) return this
        list.add(to, list.removeAt(from))
        return copy(order = list)
    }

    fun encode() = order.joinToString(",") + "|" + hidden.joinToString(",")

    companion object {
        fun read(saved: String): HomeLayout {
            fun parse(s: String) = s.split(',').mapNotNull { key -> HomeSection.entries.find { it.name == key } }.distinct()
            return HomeLayout(parse(saved.substringBefore('|')), parse(saved.substringAfter('|', "")).toSet())
        }
    }
}

@Composable
internal fun rememberHomeLayout(): Pair<HomeLayout, (HomeLayout) -> Unit> {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("home_view", Context.MODE_PRIVATE) }
    var layout by remember(prefs) { mutableStateOf(HomeLayout.read(prefs.getString("sections", null).orEmpty())) }
    val local by LocalSettings.values.collectAsState()
    val shown = remember(local, layout) { (local["home.sections"] as? String)?.let(HomeLayout::read) ?: layout }
    return shown to { next: HomeLayout ->
        LocalSettings.drop("home.sections")
        layout = next
        prefs.edit().putString("sections", next.encode()).apply()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeSectionsSheet(layout: HomeLayout, grid: Boolean, save: (HomeLayout) -> Unit, close: () -> Unit) {
    val list = layout.ordered(grid)
    ModalBottomSheet(onDismissRequest = close, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.s2, vertical = Sp.s3)) {
            item {
                Text(t("Разделы Главной"), color = Theme.text, style = TypeScale.sub.style(),
                    modifier = Modifier.padding(horizontal = Sp.s4, vertical = Sp.s2))
            }
            itemsIndexed(list, key = { _, id -> id.name }) { index, id ->
                val title = t(id.label)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    ToggleRow(id.icon, title, null, id !in layout.hidden, { visible ->
                        save(layout.copy(hidden = if (visible) layout.hidden - id else layout.hidden + id))
                    }, Modifier.weight(1f))
                    CircleButton(R.drawable.ic_arrow_up, t("Выше · {name}", mapOf("name" to title)),
                        { save(layout.moved(grid, id, -1)) }, size = 44.dp, iconSize = 18.dp, enabled = index > 0)
                    CircleButton(R.drawable.ic_arrow_down, t("Ниже · {name}", mapOf("name" to title)),
                        { save(layout.moved(grid, id, 1)) }, size = 44.dp, iconSize = 18.dp, enabled = index < list.lastIndex)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    DialogButton(t("Вернуть по умолчанию"), { save(HomeLayout()) })
                }
            }
        }
    }
}
