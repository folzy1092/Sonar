package com.folzy.sonar.features.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.BackdropPhoto
import kotlinx.coroutines.launch

import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.ui.theme.MobileLook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BackdropPicker(val busy: Boolean, val select: () -> Unit, val replace: () -> Unit)

@Composable
internal fun rememberBackdropPicker(): BackdropPicker {
    val look = LocalMobileLook.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            try {
                if (BackdropPhoto.replace(context, uri)) look.set(MobileLook.BACKDROP, "custom")
                else Toast.makeText(context, t("Не удалось открыть изображение"), Toast.LENGTH_SHORT).show()
            } finally { busy = false }
        }
    }
    val choose: () -> Unit = { if (!busy) pick.launch("image/*") }
    return BackdropPicker(busy, select = {
        if (!busy) scope.launch {
            if (withContext(Dispatchers.IO) { BackdropPhoto.exists(context) }) look.set(MobileLook.BACKDROP, "custom")
            else choose()
        }
    }, replace = choose)
}
