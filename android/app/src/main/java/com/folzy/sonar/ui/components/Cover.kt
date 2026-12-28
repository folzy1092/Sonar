package com.folzy.sonar.ui.components

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import okio.Path.Companion.toOkioPath
import coil3.compose.AsyncImage
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.ui.theme.Theme

// Обложка — порт `CoverImage` iPhone (`DesignSystem/Components/TrackRow.swift`): картинка по ссылке или нота на тёмном,
// мягкое появление 120 мс. Грузит Coil через общий `Http.client`, чтобы офлайн-сторож видел и картинки.

private const val FADE_MS = 120
private const val PLACEHOLDER_ICON_RATIO = 0.4f
private val MinIcon = 14.dp
private val MaxIcon = 40.dp

/** Один загрузчик картинок на приложение: сеть — `Http.client` (первым в цепочке стоит сторож офлайна). */
object CoverLoader {
    @Volatile
    private var loader: ImageLoader? = null

    internal fun limit(context: Context): Int {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        return CoverLimits.checked(prefs.getInt(CoverLimits.KEY, CoverLimits.DEFAULT))
    }

    internal fun disk(context: Context): CoverDiskCache =
        checkNotNull(get(context).diskCache as? CoverDiskCache)

    fun get(context: Context): ImageLoader = loader ?: synchronized(this) {
        val app = context.applicationContext
        loader ?: ImageLoader.Builder(app)
            .diskCache {
                // Тот же каталог Coil 3, чтобы офлайн остались старые обложки.
                CoverDiskCache(app.cacheDir.resolve("coil3_disk_cache").toOkioPath(), CoverLimits.bytes(limit(app)))
            }
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { Http.client })) }
            .build()
            .also { loader = it }
    }
}

/** Квадратная обложка стороной [size]; без ссылки или пока грузится — нота на `Theme.raised`. */
@Composable
fun CoverImage(
    url: String?, size: Dp, cornerRadius: Dp, modifier: Modifier = Modifier,
    onCover: ((androidx.compose.ui.graphics.painter.Painter) -> Unit)? = null,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(cornerRadius)
    val icon = (size * PLACEHOLDER_ICON_RATIO).coerceIn(MinIcon, MaxIcon)
    Box(
        modifier.size(size).clip(shape).background(Theme.raised),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_music), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(icon))
        if (!url.isNullOrBlank()) {
            // скачанный трек: обложка из файла, сеть не нужна (в офлайне её и нет) — `DownloadStore.knownCover` (по памяти, без диска)
            val inspecting = LocalInspectionMode.current
            // версия обложек растёт, когда обложка докачалась или стёрлась — картинка обновится сама, без перерисовки
            val coversVersion = if (inspecting) 0 else SonarApp.downloads.coversVersion.collectAsState().value
            val local = remember(url, coversVersion) { if (inspecting) null else SonarApp.downloads.knownCover(url) }
            val request = remember(url, local) {
                ImageRequest.Builder(context).data(local ?: url).apply {
                    if (android.animation.ValueAnimator.areAnimatorsEnabled()) crossfade(FADE_MS)
                }.build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                onSuccess = { onCover?.invoke(it.painter) },
                imageLoader = CoverLoader.get(context),
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size),
            )
        }
    }
}
