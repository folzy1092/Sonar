package com.folzy.sonar.features.player

import com.folzy.sonar.core.share.LocalSettings

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.stats.CoverAccent
import com.folzy.sonar.core.stats.Rgb
import com.folzy.sonar.ui.components.CoverLoader
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal object PlayerSurfacePreferences {
    private const val PREFS = "settings"
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(prefs: SharedPreferences) = PlayerSurfaceSpec.read(
        runCatching { prefs.getString(PlayerSurfaceSpec.MATERIAL, null) }.getOrNull(),
        runCatching { prefs.getInt(PlayerSurfaceSpec.OPACITY, PlayerSurfaceSpec.DEFAULT_OPACITY) }.getOrNull(),
    )

    @Composable fun observe(): PlayerSurfaceSpec {
        val context = LocalContext.current
        val prefs = remember(context) { prefs(context) }
        var spec by remember(prefs) { mutableStateOf(read(prefs)) }
        DisposableEffect(prefs) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == PlayerSurfaceSpec.MATERIAL || key == PlayerSurfaceSpec.OPACITY) spec = read(prefs)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            spec = read(prefs)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val local by LocalSettings.values.collectAsState()
        return PlayerSurfaceSpec.read(local[PlayerSurfaceSpec.MATERIAL] as? String ?: spec.material.raw,
            local[PlayerSurfaceSpec.OPACITY] as? Int ?: spec.opacity)
    }

    fun setMaterial(context: Context, material: PlayerMaterial) {
        LocalSettings.drop(PlayerSurfaceSpec.MATERIAL)
        prefs(context).edit().putString(PlayerSurfaceSpec.MATERIAL, material.raw).apply()
    }

    fun setOpacity(context: Context, opacity: Int) {
        LocalSettings.drop(PlayerSurfaceSpec.OPACITY)
        prefs(context).edit().putInt(PlayerSurfaceSpec.OPACITY, opacity.coerceIn(PlayerSurfaceSpec.MIN_OPACITY, PlayerSurfaceSpec.MAX_OPACITY)).apply()
    }
}

private data class ArtworkLayer(val accent: Rgb?, val image: ImageBitmap?)
private data class SurfaceScope(
    val spec: PlayerSurfaceSpec,
    val palette: PlayerCoverPalette,
    val light: Boolean,
    val image: ImageBitmap? = null,
    val imageAlpha: Float = 1f,
) {
    fun tint(role: PlayerSurfaceRole) = Color(palette[role].argb)
}

private val LocalPlayerBackdrop = compositionLocalOf { PlayerBackdropKind.Unknown }

@Composable
internal fun ProvidePlayerBackdrop(backdrop: PlayerBackdropKind, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalPlayerBackdrop provides backdrop, content = content)
}

private val LocalPlayerSurface = compositionLocalOf {
    SurfaceScope(PlayerSurfaceSpec.read(null, null), PlayerCoverPalette.from(null, false), false)
}

@Composable
private fun playerPalette(accent: Rgb?, light: Boolean, animateColors: Boolean): PlayerCoverPalette {
    val target = remember(accent, light) { PlayerCoverPalette.from(accent, light) }
    if (!animateColors) return target
    var displayed by remember(light) { mutableStateOf(target) }
    LaunchedEffect(target) {
        // При следующем переключении продолжим с видимого кадра, без очереди анимаций.
        val start = displayed
        if (start != target) animate(0f, 1f, animationSpec = tween(PlayerBackdropSpec.FADE_MS)) { progress, _ ->
            displayed = start.towards(target, progress)
        }
    }
    return displayed
}

/**
 * One current-artwork request, one cached low-resolution blurred texture for all player surfaces.
 * No per-pill RenderEffect, no capture of arbitrary screen content and no blur on text/icons.
 * A new key immediately clears previous artwork; cancellation cannot publish a stale track.
 */
@Composable
internal fun ProvidePlayerSurfaces(coverUrl: String?, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val inspecting = LocalInspectionMode.current
    val light = Theme.tokens.light
    val spec = PlayerSurfacePreferences.observe()
    val coverVersion = if (inspecting) 0 else SonarApp.downloads.coversVersion.collectAsState().value
    val local = remember(coverUrl, coverVersion, inspecting) {
        if (inspecting || coverUrl.isNullOrBlank()) null else SonarApp.downloads.knownCover(coverUrl)
    }
    val offline by OfflineFlag.state.collectAsState()
    val request = remember(coverUrl, local, offline, light, inspecting) {
        PlayerCoverRequest(coverUrl.takeUnless { inspecting }, local, offline)
    }
    val samples = remember { PlayerCoverSamples<ArtworkLayer>() }
    LaunchedEffect(request) {
        samples.update(request) { source, network ->
            val imageRequest = ImageRequest.Builder(context).data(source)
                .networkCachePolicy(network).size(PlayerSurfacePolicy.SIDE).allowHardware(false).build()
            val result = CoverLoader.get(context).execute(imageRequest) as? SuccessResult ?: return@update null
            withContext(Dispatchers.Default) {
                val bitmap = result.image.toBitmap()
                val side = PlayerSurfacePolicy.SIDE
                val small = Bitmap.createScaledBitmap(bitmap, side, side, true)
                val pixels = IntArray(side * side)
                small.getPixels(pixels, 0, side, 0, 0, side, side)
                val accent = CoverAccent.forPlayer(pixels)
                val image = if (Build.VERSION.SDK_INT >= PlayerSurfaceSpec.GLASS_MIN_SDK) {
                    Bitmap.createBitmap(PlayerSurfacePolicy.blurredArtwork(pixels, accent, light), side, side, Bitmap.Config.ARGB_8888)
                        .asImageBitmap()
                } else null
                ArtworkLayer(accent, image)
            }
        }
    }
    val layer = samples.current(request)
    val motion = !inspecting && rememberPlayerMotionAllowed()
    val palette = playerPalette(layer?.accent, light, motion)
    val alpha = if (motion && spec.showsOpacity && layer?.image != null) {
        val fade = remember(request) { Animatable(0f) }
        LaunchedEffect(fade) { fade.animateTo(1f, tween(PlayerBackdropSpec.FADE_MS)) }
        fade.value
    } else 1f
    CompositionLocalProvider(LocalPlayerSurface provides SurfaceScope(spec, palette, light, layer?.image, alpha), content = content)
}

@Composable
internal fun playerSurfaceTint(role: PlayerSurfaceRole): Color = LocalPlayerSurface.current.tint(role)

/**
 * The same image coordinates are sampled across the viewport rather than stretching one copy
 * into each pill. The artwork layer is already blurred; clipping and tint affect only this background.
 * Else render a truly translucent tint over an actual gradient or page, with a separate contrast
 * guard. If the backdrop is unavailable (queue modal), or Matte is selected, use a solid tint.
 */
@Composable
internal fun Modifier.playerSurface(role: PlayerSurfaceRole, shape: Shape): Modifier {
    val scope = LocalPlayerSurface.current
    val tint = scope.tint(role)
    val image = scope.image
    val backdrop = if (role == PlayerSurfaceRole.Mini) PlayerBackdropKind.Dynamic else LocalPlayerBackdrop.current
    val renderer = scope.spec.renderer(Build.VERSION.SDK_INT, image != null, backdrop)
    if (renderer == PlayerSurfaceRender.Solid) {
        return clip(shape).drawWithCache { onDrawBehind { drawRect(tint) } }
    }
    val overlay = tint.copy(alpha = scope.spec.opacity / 100f)
    if (renderer != PlayerSurfaceRender.BlurredArtwork || image == null) {
        val page = Theme.background
        val top = Theme.tint
        val backgrounds = if (backdrop == PlayerBackdropKind.Gradient) listOf(
            Rgb.ofPixel(page.toArgb()), Rgb.ofPixel(top.toArgb()),
        ) else emptyList()
        val guard = (if (scope.light) Color.White else Color.Black).copy(
            alpha = remember(backgrounds, scope.light) { PlayerSurfacePolicy.scrimAlpha(backgrounds, scope.light) },
        )
        return clip(shape).drawWithCache {
            onDrawBehind {
                // Both paints are translucent, independent of text: real pixels underneath remain visible.
                drawRect(guard)
                drawRect(overlay)
            }
        }
    }
    val viewport = LocalWindowInfo.current.containerSize
    var offset by remember { mutableStateOf(IntOffset.Zero) }
    return clip(shape).onGloballyPositioned {
        val p = it.positionInWindow()
        if (p.x.isFinite() && p.y.isFinite()) offset = IntOffset(p.x.roundToInt(), p.y.roundToInt())
    }.drawWithCache {
        onDrawBehind {
            drawRect(tint)
            val position = offset
            val width = maxOf(viewport.width, position.x + size.width.roundToInt(), 1)
            val height = maxOf(viewport.height, position.y + size.height.roundToInt(), 1)
            val side = maxOf(width, height)
            // Center-cropped like PlayerLargeBackdrop; all pills sample the same blurred image coordinates.
            drawImage(image, dstOffset = IntOffset((width - side) / 2 - position.x, (height - side) / 2 - position.y),
                dstSize = IntSize(side, side), alpha = scope.imageAlpha)
            drawRect(overlay)
        }
    }
}
