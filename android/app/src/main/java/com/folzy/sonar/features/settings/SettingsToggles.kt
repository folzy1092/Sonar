package com.folzy.sonar.features.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Строка с переключателем (`SystemToggle` iPhone) и сегменты (`SystemSegments`): значок, название, пояснение мелко.
// В `SettingsKit` их нет — добавлены здесь вместе с экранами офлайна.

private val ToggleRowHeight = 58.dp
private val IconSide = 24.dp
private val SegmentHeight = 36.dp
private const val DISABLED_SEGMENT_ALPHA = 0.4f

@Composable
internal fun ToggleRow(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ToggleRowHeight)
            .alpha(if (enabled) 1f else 0.5f)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = if (checked) Theme.accent else Theme.textSecondary,
            modifier = Modifier.size(IconSide),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
            if (subtitle != null) Text(subtitle, style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = null, // Вся подписанная строка — один переключатель для TalkBack и клавиатуры.
            colors = SwitchDefaults.colors(
                checkedThumbColor = Theme.accentInk,
                checkedTrackColor = Theme.accent,
                checkedBorderColor = Theme.accent,
                uncheckedThumbColor = Theme.textSecondary,
                uncheckedTrackColor = Theme.raisedHigh,
                uncheckedBorderColor = Theme.raisedHigh,
            ),
        )
    }
}

/** Строка с заголовком и пояснением без значения справа (`SystemRow`). */
@Composable
internal fun InfoRow(@DrawableRes icon: Int, title: String, subtitle: String?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ToggleRowHeight)
            .padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSide))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
            if (subtitle != null) Text(subtitle, style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
    }
}

/** Выбор из нескольких вариантов в одну строку: выбранный — акцентом. */
@Composable
internal fun <T> Segments(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    /** Варианты, которые сейчас выбрать нельзя (приглушены, нажатие не срабатывает). */
    disabled: Set<T> = emptySet(),
    capsule: Boolean = false,
) {
    val shape = RoundedCornerShape(if (capsule) 28.dp else 10.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.s3, vertical = Sp.s2)
            .clip(shape)
            .background(Theme.raisedHigh, shape)
            .then(if (capsule) Modifier.padding(4.dp) else Modifier)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(if (capsule) 4.dp else 0.dp),
    ) {
        options.forEach { (value, title) ->
            val on = value == selected
            val blocked = value in disabled
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = if (capsule) 40.dp else SegmentHeight)
                    .clip(shape)
                    .background(if (on) Theme.accent else Theme.raisedHigh, shape)
                    .alpha(if (blocked) DISABLED_SEGMENT_ALPHA else 1f)
                    .selectable(selected = on, enabled = !blocked, role = Role.Tab) { onSelect(value) }
                    .padding(horizontal = Sp.s1, vertical = Sp.s1),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    title,
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = if (on) Theme.accentInk else Theme.textSecondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
