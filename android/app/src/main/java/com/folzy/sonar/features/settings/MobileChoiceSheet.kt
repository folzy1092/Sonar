package com.folzy.sonar.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.folzy.sonar.R
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MobileChoiceSheet(title: String, choices: List<Pair<String, String>>, selectedId: String, onDismiss: () -> Unit, select: (String) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = Sp.s4).selectableGroup()) {
            Text(
                text = title,
                style = TypeScale.sub.style(),
                color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2).semantics { heading() },
            )
            for ((value, label) in choices) {
                val selected = selectedId == value
                Row(
                    Modifier.fillMaxWidth().heightIn(min = Ctl.l)
                        .selectable(selected = selected, role = Role.RadioButton) {
                            select(value)
                            onDismiss()
                        }
                        .padding(horizontal = Sp.gutter, vertical = Sp.s2),
                    horizontalArrangement = Arrangement.spacedBy(Sp.s3),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, Modifier.weight(1f), style = TypeScale.body.style(), color = Theme.text)
                    if (selected) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(IconSize.m), tint = Theme.accent)
                }
            }
        }
    }
}
