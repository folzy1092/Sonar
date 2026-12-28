package com.folzy.sonar.features.settings

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.ProfileLook
import com.folzy.sonar.core.account.ProfileLookKey
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Фон и цвет профиля, заданные на ПК, — порт `ProfileBackdrop` iPhone: картинка затемнена и растворяется в фон приложения
// к низу шапки. Нет картинки — страница как была.

private val BackdropHeight = 360.dp
private const val MAX_SIDE = 1_200
private const val DARK_SHADE = 0.5f
private const val LIGHT_SHADE = 0.25f

/** Цвет профиля из оформления на ПК (`profile.color`); не задан — `null` (цвета темы). */
@Composable
fun profileTint(): Color? {
    val values by SonarApp.profileLook.values.collectAsState()
    return ProfileLook.argb(values[ProfileLookKey.COLOR])?.let { Color(it.toInt()) }
}

/** Фон профиля: картинка из `profile.background` вверху страницы. Нет её — ничего не рисует. */
@Composable
fun ProfileBackdrop(modifier: Modifier = Modifier) {
    val values by SonarApp.profileLook.values.collectAsState()
    val raw = values[ProfileLookKey.BACKGROUND]
    val image by androidx.compose.runtime.key(raw) {
        produceState<Bitmap?>(null) { value = withContext(Dispatchers.Default) { decodeProfileImage(raw) } }
    }
    val bitmap = image ?: return
    val shade = if (Theme.tokens.light) LIGHT_SHADE else DARK_SHADE
    Box(
        modifier
            .fillMaxWidth()
            .height(BackdropHeight)
            .clipToBounds()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0.45f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            },
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .height(BackdropHeight)
                .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(6.dp) else Modifier),
        )
        Box(Modifier.fillMaxWidth().height(BackdropHeight).background(Color.Black.copy(alpha = shade)))
    }
}

/** Картинка из data URL, уменьшенная до ~1200 px по длинной стороне (WebP читается); не картинка — `null`. */
internal fun decodeProfileImage(dataUrl: String?, maxSide: Int = MAX_SIDE): Bitmap? {
    val bytes = ProfileLook.imageBytes(dataUrl) ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth !in 1..16000 || bounds.outHeight !in 1..16000) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}
