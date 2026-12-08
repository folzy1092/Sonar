package com.folzy.sonar.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Всплывающее меню (сортировка, фильтр, «⋯» списка): список пунктов, выбранный — с галочкой, опасный — цветом ошибки.

data class MenuItem(
    val label: String,
    val onClick: () -> Unit,
    val selected: Boolean = false,
    val destructive: Boolean = false,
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
                text = {
                    Text(
                        text = item.label,
                        style = TypeScale.body.style(),
                        color = if (item.destructive) Theme.danger else Theme.text,
                        maxLines = 1,
                    )
                },
                trailingIcon = if (item.selected) {
                    { Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(20.dp)) }
                } else null,
                onClick = {
                    onDismiss()
                    item.onClick()
                },
            )
        }
    }
}
