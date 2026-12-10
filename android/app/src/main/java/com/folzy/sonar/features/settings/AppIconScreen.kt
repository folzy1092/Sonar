package com.folzy.sonar.features.settings

import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.appicon.AppIcon
import com.folzy.sonar.core.appicon.AppIconSwitcher
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.shortcuts.AppShortcuts
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// Профиль → настройки → «Значок приложения» (iPhone: Интерфейс → Вид → `AppIconSettingsView.swift`, ПК: `AppIconPicker.svelte`):
// отдельный экран, сетка образцов по три в ряд, нажатие меняет значок в лаунчере. Раздела «Вид» на Android пока нет, поэтому
// строка в корне настроек. Что выбрано — помнит сам Android (состояние `activity-alias`), список — `core/appicon/AppIcon.kt`.

private const val COLUMNS = 3
private val PreviewSide = 72.dp
private val PreviewRadius = 16.dp

@DrawableRes
internal fun previewOf(icon: AppIcon): Int = when (icon) {
    AppIcon.Glass -> R.drawable.icon_preview_glass
    AppIcon.Flat -> R.drawable.icon_preview_flat
    AppIcon.Bevel -> R.drawable.icon_preview_bevel
    AppIcon.Puff -> R.drawable.icon_preview_puff
    AppIcon.Block -> R.drawable.icon_preview_block
    AppIcon.Echo -> R.drawable.icon_preview_echo
    AppIcon.Well -> R.drawable.icon_preview_well
    AppIcon.Chrome -> R.drawable.icon_preview_chrome
    AppIcon.Carved -> R.drawable.icon_preview_carved
    AppIcon.Light -> R.drawable.icon_preview_light
    AppIcon.Black -> R.drawable.icon_preview_black
    AppIcon.White -> R.drawable.icon_preview_white
}

@Composable
fun AppIconScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val switcher = remember { AppIconSwitcher(context.applicationContext) }
    var current by remember { mutableStateOf(switcher.current()) }
    val direction = LocalLayoutDirection.current

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = Sp.s2 + contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        item {
            SettingsSection(
                title = null,
                // лаунчер на пару секунд может пропасть и вернуться или перезапуститься — система, а не сбой приложения
                footer = t("Меняет значок на домашнем экране. Лаунчер может на пару секунд перезапуститься. Это нормально"),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(Sp.s3),
                    verticalArrangement = Arrangement.spacedBy(Sp.s3),
                ) {
                    AppIcon.entries.chunked(COLUMNS).forEach { rowIcons ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                            rowIcons.forEach { icon ->
                                IconTile(
                                    icon = icon,
                                    selected = icon == current,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        if (icon == current) return@IconTile
                                        if (switcher.apply(icon)) {
                                            current = icon
                                            // ярлыки привязаны к значку, с которого запускают: выложить заново, не на главном потоке
                                            scope.launch(Dispatchers.IO) { AppShortcuts.publish(context) }
                                        } else {
                                            Toast.makeText(context, t("Не получилось сменить значок"), Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IconTile(icon: AppIcon, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val title = t(icon.titleKey)
    val shape = RoundedCornerShape(Theme.cardRadius)
    Column(
        modifier = modifier
            .clip(shape)
            .border(BorderStroke(if (selected) Line.strong else Line.hair, if (selected) Theme.accent else Theme.line), shape)
            .pressable(onClick = onClick, role = Role.RadioButton)
            .semantics(mergeDescendants = true) {
                this.selected = selected
                contentDescription = title
            }
            .padding(vertical = Sp.s3),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Image(
            painter = painterResource(previewOf(icon)),
            contentDescription = null,
            modifier = Modifier.size(PreviewSide).clip(RoundedCornerShape(PreviewRadius)),
        )
        Text(
            text = title,
            style = TypeScale.meta.style(FontWeight.SemiBold),
            color = if (selected) Theme.text else Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
