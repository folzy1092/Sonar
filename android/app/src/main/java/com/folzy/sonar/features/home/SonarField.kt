package com.folzy.sonar.features.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Paint
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.R
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

// Android — features/home/SonarField.kt, менять в обоих местах: порт `ios/Sonar/Features/Home/SonarField.swift`. Математика
// кадра — `FieldFrame.kt`, здесь только рисование и жизненный цикл. Герой Главной: сетка точек, размер точки — яркость
// фигуры (знак Sonar → шар со светом → две волны). Касание — фигура пружинит, как желе, и лёгкий тактильный отклик.
// Рисует Canvas одной проходкой по ~1800 точкам без аллокаций на точку; 30 кадров/с (во время касания — 60, в энергосбережении
// и когда приложение не на переднем плане — 15); `active = false` — пауза. Не перенесено: «Уменьшить движение» — на Android
// это масштаб анимаций «0» (`ANIMATOR_DURATION_SCALE`): тогда поле рисуется один раз и не идёт.

/** Допуск кадра, нс: на 60 Гц кадры идут через 16.7 мс, и без запаса 33.3 мс «30 кадров/с» то и дело превращались бы в 20. */
private const val FRAME_SLACK_NANOS = 4_000_000L
private const val NANOS_PER_SECOND = 1_000_000_000.0

/** Проб маски знака по оси на клетку — 2 (как 4 пробы iPhone), бит-карта в [LOGO_SCALE] раз подробнее: проба — пиксель №1 и №4 из 6. */
private const val LOGO_SCALE = 6
private const val LOGO_PROBE_A = 1
private const val LOGO_PROBE_B = 4
private const val LOGO_SIDE = 0.92
private const val ALPHA_HIT = 128

@Composable
fun SonarField(active: Boolean, playing: Boolean, color: Color, modifier: Modifier = Modifier, onTap: () -> Unit = {}) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val haptics = LocalHapticFeedback.current
    val lowPower by rememberPowerSave(context)
    val foreground by rememberAppForeground()
    val reduceMotion = remember(context, active) { animationsOff(context) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val grid = remember(box, density) { FieldGrid(box.width / density.toDouble(), box.height / density.toDouble(), SonarFieldMath.STEP) }
    val logo = remember(grid) { FieldLogo.mask(context, grid) }
    val pokes = remember { PokeBoard() }
    var time by remember { mutableDoubleStateOf(nowSeconds()) }
    val lowPowerNow = rememberUpdatedState(lowPower)
    val foregroundNow = rememberUpdatedState(foreground)
    val onTapNow = rememberUpdatedState(onTap)
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    val fx = remember { DotFx() }

    LaunchedEffect(active, reduceMotion) {
        if (!active || reduceMotion) return@LaunchedEffect
        var last = 0L
        while (true) {
            val frame = withFrameNanos { it }
            val now = nowSeconds()
            pokes.prune(now)
            val interval = SonarFieldMath.frameInterval(pokes.isPoking, lowPowerNow.value, foregroundNow.value)
            if (frame - last < (interval * NANOS_PER_SECOND).toLong() - FRAME_SLACK_NANOS) continue
            last = frame
            time = now
        }
    }

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged { box = it }
            .pointerInput(Unit) {
                detectTapGestures { at ->
                    pokes.add(at.x / density.toDouble(), at.y / density.toDouble(), nowSeconds())
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onTapNow.value()
                }
            }
            .clearAndSetSemantics {},
    ) {
        if (grid.cols <= 0 || grid.rows <= 0) return@Canvas
        val t = time
        paint.color = color.toArgb()
        val frame = FieldFrame(grid, t, playing)
        val maxR = grid.step * 0.5
        val live = pokes.live(t)
        // точка, которую даже все касания разом не надуют до видимой, — пропускается сразу
        val cutoff = SonarFieldMath.MIN_RADIUS / maxR / SonarFieldMath.POKE_MAX_SCALE.pow(live.size)
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            native.save()
            native.scale(density, density)
            for (row in 0 until grid.rows) {
                for (col in 0 until grid.cols) {
                    var v = frame.value(col, row, logo)
                    if (v < cutoff) continue
                    var cx = grid.centerX(col) + frame.driftDx(col, row)
                    var cy = grid.centerY(row) + frame.driftDy(col, row)
                    v *= frame.driftScale(col, row)
                    for (i in live.indices) {
                        SonarFieldMath.play(live[i], cx, cy, t, fx)
                        cx += fx.dx
                        cy += fx.dy
                        v = min(1.0, v * fx.scale)
                    }
                    val r = maxR * v
                    if (r < SonarFieldMath.MIN_RADIUS) continue
                    native.drawCircle(cx.toFloat(), cy.toFloat(), r.toFloat(), paint)
                }
            }
            native.restore()
        }
    }
}

private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

/** Живые касания; меняется только на главном потоке (касание, кадр), рисование читает снимок списка. */
private class PokeBoard {
    private var list: List<FieldPoke> = emptyList()
    private var kindCounter = -1

    val isPoking: Boolean get() = list.isNotEmpty()

    fun add(x: Double, y: Double, now: Double) {
        kindCounter += 1
        list = SonarFieldMath.addPoke(FieldPoke(x, y, now, kindCounter % KINDS), list, now)
    }

    /** Отыгравшие касания убираем — поле возвращается к спокойным 30 кадрам/с. */
    fun prune(now: Double) {
        if (list.isNotEmpty() && list.any { now - it.time >= SonarFieldMath.POKE_LIFE }) list = SonarFieldMath.alive(list, now)
    }

    fun live(now: Double): List<FieldPoke> = if (list.isEmpty()) list else SonarFieldMath.alive(list, now)

    private companion object {
        /** Эффектов по кругу: разлёт, вихрь, подскок. */
        const val KINDS = 3
    }
}

/** Маска знака: точка внутри — 1, края смягчены размытием ([SonarFieldMath.blurMask]). */
private object FieldLogo {
    fun mask(context: Context, grid: FieldGrid): FloatArray {
        val cols = grid.cols
        val rows = grid.rows
        if (cols <= 0 || rows <= 0) return FloatArray(0)
        val hits = FloatArray(cols * rows)
        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_logo)?.mutate() ?: return hits
        val w = cols * LOGO_SCALE
        val h = rows * LOGO_SCALE
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        // знак вписан в квадрат по центру поля; координаты — в пикселях карты (клетка = LOGO_SCALE пикселей)
        val side = min(grid.width, grid.height) * LOGO_SIDE
        val k = LOGO_SCALE / grid.step
        val left = ((grid.width - side) / 2 - grid.originX) * k
        val top = ((grid.height - side) / 2 - grid.originY) * k
        drawable.setBounds(left.roundToInt(), top.roundToInt(), (left + side * k).roundToInt(), (top + side * k).roundToInt())
        drawable.draw(canvas)
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        bitmap.recycle()
        val probes = intArrayOf(LOGO_PROBE_A, LOGO_PROBE_B)
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                var hit = 0f
                for (py in probes) {
                    for (px in probes) {
                        val pixel = pixels[(row * LOGO_SCALE + py) * w + col * LOGO_SCALE + px]
                        if ((pixel ushr 24) >= ALPHA_HIT) hit += 0.25f
                    }
                }
                hits[row * cols + col] = hit
            }
        }
        return SonarFieldMath.blurMask(hits, cols, rows)
    }
}

/** Режим энергосбережения: следим за системным сообщением (`isLowPowerModeEnabled` + уведомление на iPhone). */
@Composable
private fun rememberPowerSave(context: Context): State<Boolean> {
    val manager = remember(context) { context.getSystemService(PowerManager::class.java) }
    val state = remember(manager) { mutableStateOf(manager?.isPowerSaveMode == true) }
    DisposableEffect(context, manager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                state.value = manager?.isPowerSaveMode == true
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        state.value = manager?.isPowerSaveMode == true
        onDispose { context.unregisterReceiver(receiver) }
    }
    return state
}

/** Приложение на переднем плане (`scenePhase == .active`): процесс в состоянии RESUMED. */
@Composable
private fun rememberAppForeground(): State<Boolean> {
    val lifecycle = remember { ProcessLifecycleOwner.get().lifecycle }
    val state = remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            state.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycle.addObserver(observer)
        state.value = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return state
}

/** Системный масштаб анимаций «0» — аналог «Уменьшить движение» (`accessibilityReduceMotion`). */
private fun animationsOff(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
