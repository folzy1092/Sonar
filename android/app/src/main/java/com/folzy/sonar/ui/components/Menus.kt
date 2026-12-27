package com.folzy.sonar.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import com.folzy.sonar.R
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Всплывающее меню (сортировка, фильтр, «⋯» списка): список пунктов, выбранный — с галочкой, опасный — цветом ошибки.

data class MenuItem(
    val label: String,
    val onClick: () -> Unit,
    val selected: Boolean = false,
    val destructive: Boolean = false,
    val enabled: Boolean = true,
)

@Composable
fun PopupMenu(expanded: Boolean, onDismiss: () -> Unit, items: List<MenuItem>, modifier: Modifier = Modifier) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier,
        containerColor = Theme.raisedHigh,
    ) {
        for (item in items) {
            DropdownMenuItem(
                enabled = item.enabled,
                text = {
                    Text(
                        text = item.label,
                        style = TypeScale.body.style(),
                        color = if (!item.enabled) Theme.textSecondary.copy(alpha = 0.6f) else if (item.destructive) Theme.danger else Theme.text,
                    )
                },
                trailingIcon = if (item.selected) {
                    { Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(IconSize.m)) }
                } else null,
                onClick = {
                    onDismiss()
                    item.onClick()
                },
            )
        }
    }
}
