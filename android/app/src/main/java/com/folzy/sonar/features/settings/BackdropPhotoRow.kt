package com.folzy.sonar.features.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.BackdropPhoto
import kotlinx.coroutines.launch

@Composable
internal fun BackdropPhotoRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            try {
                if (!BackdropPhoto.replace(context,uri))
                    Toast.makeText(context,t("Не удалось открыть изображение"),Toast.LENGTH_SHORT).show()
            } finally { busy = false }
        }
    }
    ActionRow(t("Выбрать картинку"), { pick.launch("image/*") }, enabled = !busy, busy = busy)
}
