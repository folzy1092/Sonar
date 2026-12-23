package com.folzy.sonar.features.home

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Android — features/home/FieldFrame.kt, менять в обоих местах: порт `ios/Sonar/Features/Home/FieldFrame.swift` и чистой части
// `SonarField.swift` (FieldGrid, течение, игра от касания, размытие маски знака). Здесь нет Compose и Android — всё
// проверяется на JVM (`FieldFrameTest`). Единицы — dp (на iPhone pt): рисование масштабирует канву на плотность экрана.

/** Сетка точек по центру области [width] × [height] с шагом [step]. */
class FieldGrid(val width: Double, val height: Double, val step: Double) {
    val cols: Int = max(0, (width / step).toInt())
    val rows: Int = max(0, (height / step).toInt())
    val originX: Double = (width - cols * step) / 2
    val originY: Double = (height - rows * step) / 2

    fun centerX(col: Int): Double = originX + (col + 0.5) * step

    fun centerY(row: Int): Double = originY + (row + 0.5) * step
}

/** Синусы и косинусы набора углов — таблица на кадр. */
class SinCos(angles: DoubleArray) {
    val sin: DoubleArray = DoubleArray(angles.size) { sin(angles[it]) }
    val cos: DoubleArray = DoubleArray(angles.size) { cos(angles[it]) }
}

/**
 * Кадр SonarField: всё, что зависит только от времени, строки или столбца, считается здесь раз на кадр, а не для каждой из
 * ~1800 точек. Течение точек — сумма «строка + столбец» под синусом, поэтому раскладывается по формуле суммы углов на
 * таблицы строк и столбцов.
 */
class FieldFrame(val grid: FieldGrid, val t: Double, val playing: Boolean) {
    /** Текущая фигура (0 — знак, 1 — шар, 2 — волны) и доля перетекания в следующую. */
    val index: Int
    val k: Double
    private val breath: Double

    /** Нормированные координаты точек: центр 0, по высоте −1…1. */
    private val xs: DoubleArray
    private val ys: DoubleArray

    /** Края поля растворяются — множители по столбцу и строке. */
    private val edgeX: DoubleArray
    private val edgeY: DoubleArray

    /** Блик знака: sin(x·2.2 − t·1.6 + y·1.4). */
    private val sheenCol: SinCos
    private val sheenRow: SinCos
    private val orb: Orb

    /** Волны зависят только от столбца — центры и толщины лент на кадр (пусто, если волн сейчас нет). */
    private val bands: Bands?

    /** Течение: dx = 1.5·sin(row + col), dy = 1.5·cos(col + row), размер = 0.9 + 0.1·sin(col + row). */
    private val dxRow: SinCos
    private val dxCol: SinCos
    private val dyRow: SinCos
    private val dyCol: SinCos
    private val scRow: SinCos
    private val scCol: SinCos

    init {
        val period = HOLD + MORPH
        val phase = t % (period * SHAPES)
        index = (phase / period).toInt()
        val local = phase - index * period
        k = if (local < HOLD) 0.0 else smooth((local - HOLD) / MORPH)
        breath = 1 + (if (playing) 0.12 else 0.05) * sin(t * (if (playing) 3.2 else 1.4))

        val rows = grid.rows.toDouble()
        val cols = grid.cols.toDouble()
        xs = DoubleArray(grid.cols) { (it + 0.5 - cols / 2) / (rows / 2) }
        ys = DoubleArray(grid.rows) { (it + 0.5 - rows / 2) / (rows / 2) }
        val halfW = cols / rows
        edgeX = DoubleArray(xs.size) { max(0.0, 1 - (abs(xs[it]) / halfW).pow(6)) }
        edgeY = DoubleArray(ys.size) { max(0.0, 1 - abs(ys[it]).pow(6)) }
        sheenCol = SinCos(DoubleArray(xs.size) { xs[it] * 2.2 - t * 1.6 })
        sheenRow = SinCos(DoubleArray(ys.size) { ys[it] * 1.4 })
        orb = Orb(t)
        val needsWaves = index == 2 || (k > 0 && (index + 1) % SHAPES == 2)
        bands = if (needsWaves) Bands(xs, halfW, t) else null

        dxRow = SinCos(DoubleArray(grid.rows) { t * 0.9 + it * 0.32 })
        dxCol = SinCos(DoubleArray(grid.cols) { it * 0.07 })
        dyRow = SinCos(DoubleArray(grid.rows) { -it * 0.05 })
        dyCol = SinCos(DoubleArray(grid.cols) { t * 0.75 + it * 0.28 })
        scRow = SinCos(DoubleArray(grid.rows) { it * 0.6 })
        scCol = SinCos(DoubleArray(grid.cols) { t * 1.1 + it * 0.45 })
    }

    /** Яркость точки 0…1: смесь текущей и следующей фигуры, дыхание, рябь. */
    fun value(col: Int, row: Int, logo: FloatArray): Double {
        val current = shape(index, col, row, logo)
        var v = if (k == 0.0) current else current * (1 - k) + shape(index + 1, col, row, logo) * k
        if (v <= 0) return 0.0
        v *= breath
        if (playing) {
            val x = xs[col]
            val y = ys[row]
            v *= 0.86 + 0.14 * sin(sqrt(x * x + y * y) * 7 - t * 4.5)
        }
        return min(1.0, max(0.0, v * edgeX[col] * edgeY[row]))
    }

    /** Течение точки без касаний, по таблицам (то же, что [SonarFieldMath.drift], но без синусов на точку): сдвиг по x, dp. */
    fun driftDx(col: Int, row: Int): Double = 1.5 * (dxRow.sin[row] * dxCol.cos[col] + dxRow.cos[row] * dxCol.sin[col])

    /** Течение точки: сдвиг по y, dp. */
    fun driftDy(col: Int, row: Int): Double = 1.5 * (dyCol.cos[col] * dyRow.cos[row] - dyCol.sin[col] * dyRow.sin[row])

    /** Течение точки: множитель размера (0.8…1). */
    fun driftScale(col: Int, row: Int): Double = 0.9 + 0.1 * (scCol.sin[col] * scRow.cos[row] + scCol.cos[col] * scRow.sin[row])

    private fun shape(i: Int, col: Int, row: Int, logo: FloatArray): Double = when (i % SHAPES) {
        0 -> {
            val at = row * grid.cols + col
            if (at >= logo.size || logo[at] <= 0f) {
                0.0
            } else {
                val sheen = sheenCol.sin[col] * sheenRow.cos[row] + sheenCol.cos[col] * sheenRow.sin[row]
                logo[at] * (0.8 + 0.2 * sheen)
            }
        }
        1 -> orb.value(xs[col], ys[row])
        else -> bands?.value(col, ys[row]) ?: 0.0
    }

    companion object {
        const val SHAPES = 3
        const val HOLD = 6.5
        const val MORPH = 2.5

        fun smooth(v: Double): Double {
            val x = min(1.0, max(0.0, v))
            return x * x * (3 - 2 * x)
        }
    }
}

/** Шар со светом, который ходит по кругу (объём — как полутоновая печать). Свет и центр — на кадр. */
private class Orb(t: Double) {
    private val cx = 0.12 * sin(t * 0.35)
    private val cy = 0.05 * cos(t * 0.5)
    private val lx: Double
    private val ly: Double
    private val lz: Double

    init {
        val x = cos(t * 0.6) * 0.6
        val y = sin(t * 0.6) * 0.45 - 0.35
        val z = 0.7
        val len = sqrt(x * x + y * y + z * z)
        lx = x / len
        ly = y / len
        lz = z / len
    }

    fun value(x: Double, y: Double): Double {
        val dx = (x - cx) / RADIUS
        val dy = (y - cy) / RADIUS
        val d2 = dx * dx + dy * dy
        if (d2 >= 1) return 0.0
        val light = max(0.0, dx * lx + dy * ly + sqrt(1 - d2) * lz)
        val rim = FieldFrame.smooth(min(1.0, (1 - d2) * 6))
        return (0.18 + 0.82 * light) * rim
    }

    private companion object {
        const val RADIUS = 0.82
    }
}

/** Две волны-ленты в каждом столбце, тоньше к краям (центры и толщины — таблицами по столбцам). */
private class Bands(xs: DoubleArray, halfW: Double, t: Double) {
    private val centerA = DoubleArray(xs.size)
    private val thickA = DoubleArray(xs.size)
    private val centerB = DoubleArray(xs.size)
    private val thickB = DoubleArray(xs.size)

    init {
        for (i in xs.indices) {
            val x = xs[i]
            val taper = sqrt(max(0.0, cos(x / halfW * PI / 2)))
            centerA[i] = center(x, t, amp = 0.26, freq = 1.5, speed = 1.1, shift = 0.0)
            thickA[i] = thick(x, t, taper, width = 0.5, shift = 0.0)
            centerB[i] = center(x, t, amp = 0.2, freq = 2.0, speed = -0.8, shift = 1.9)
            thickB[i] = thick(x, t, taper, width = 0.34, shift = 1.9)
        }
    }

    fun value(col: Int, y: Double): Double =
        max(band(y, centerA[col], thickA[col]), band(y, centerB[col], thickB[col]) * 0.8)

    private fun center(x: Double, t: Double, amp: Double, freq: Double, speed: Double, shift: Double): Double =
        amp * sin(x * freq + t * speed + shift) + 0.18 * sin(x * freq * 2.3 - t * speed * 0.7)

    private fun thick(x: Double, t: Double, taper: Double, width: Double, shift: Double): Double =
        width * (0.7 + 0.3 * sin(x * 1.3 - t * 0.9 + shift)) * taper

    private fun band(y: Double, center: Double, thick: Double): Double {
        if (thick <= 0.01) return 0.0
        val d = abs(y - center) / thick
        return if (d < 1) sqrt(FieldFrame.smooth(1 - d)) else 0.0
    }
}

/** Касание: где (dp), когда (с) и какой эффект: по кругу — волна-разлёт, вихрь, подскок. */
data class FieldPoke(val x: Double, val y: Double, val time: Double, val kind: Int = 0)

/** Сдвиг и множитель размера одной точки от касания; один объект переиспользуется на всех точках кадра. */
class DotFx {
    var dx = 0.0
    var dy = 0.0
    var scale = 1.0

    fun reset() {
        dx = 0.0
        dy = 0.0
        scale = 1.0
    }
}

object SonarFieldMath {
    /** Шаг сетки, dp. */
    const val STEP = 8.0

    /** Сколько шевелятся точки после касания, с. */
    const val POKE_LIFE = 1.3

    /** Меньше этого радиуса точка не рисуется, dp. */
    const val MIN_RADIUS = 0.45

    /** Сильнее всего касание надувает точку (подскок) — граница для пропуска пустых точек. */
    const val POKE_MAX_SCALE = 1.45

    /** Сколько касаний играют разом: частые тычки не копят работу на кадр. */
    const val MAX_POKES = 4

    /** Кадр без касаний и во время игры, с. */
    const val CALM_INTERVAL = 1.0 / 30
    const val POKE_INTERVAL = 1.0 / 60

    /** Энергосбережение или приложение не на переднем плане — поле живёт, но реже. */
    const val SAVER_INTERVAL = 1.0 / 15

    /** Hidden/non-interactive windows do not request frames at all. Audio state is independent. */
    fun canAnimate(active: Boolean, foreground: Boolean, focused: Boolean, motionScale: Float): Boolean =
        active && foreground && focused && motionScale > 0f

    /** Visible frame interval: power saving wins over touch. */
    fun frameInterval(poking: Boolean, lowPower: Boolean): Double {
        if (lowPower) return SAVER_INTERVAL
        return if (poking) POKE_INTERVAL else CALM_INTERVAL
    }

    /** Новое касание к живым: отжившие выпадают, живых не больше [MAX_POKES] (самые старые уходят). */
    fun addPoke(poke: FieldPoke, pokes: List<FieldPoke>, now: Double): List<FieldPoke> =
        (alive(pokes, now) + poke).takeLast(MAX_POKES)

    /** Только ещё играющие касания. */
    fun alive(pokes: List<FieldPoke>, now: Double): List<FieldPoke> = pokes.filter { now - it.time < POKE_LIFE }

    /**
     * Течение без касаний: каждая точка плавает на ~1.5 dp по своей медленной синусоиде, соседние — почти в такт, и чуть
     * меняет размер. Формула-образец: в кадре она считается таблицами ([FieldFrame.driftDx] и др.), тест сверяет их с ней.
     * Возвращает (dx, dy, scale).
     */
    fun drift(col: Int, row: Int, t: Double): Triple<Double, Double, Double> {
        val c = col.toDouble()
        val r = row.toDouble()
        val dx = 1.5 * sin(t * 0.9 + r * 0.32 + c * 0.07)
        val dy = 1.5 * cos(t * 0.75 + c * 0.28 - r * 0.05)
        val scale = 0.9 + 0.1 * sin(t * 1.1 + c * 0.45 + r * 0.6)
        return Triple(dx, dy, scale)
    }

    /**
     * Игра от касания — волна идёт от пальца через всю фигуру (не продавливает точку под ним): 0 — точки разлетаются
     * кольцом и пружиной собираются обратно; 1 — вихрь, фигура закручивается вокруг пальца и раскручивается; 2 — подскок:
     * точки по очереди прыгают вверх и надуваются. Результат — в [out] (сначала сбрасывается), без аллокаций на точку.
     */
    fun play(poke: FieldPoke, cx: Double, cy: Double, t: Double, out: DotFx) {
        out.reset()
        val age = t - poke.time
        if (age < 0 || age >= POKE_LIFE) return
        val vx = cx - poke.x
        val vy = cy - poke.y
        val d = max(1.0, sqrt(vx * vx + vy * vy))
        // фронт волны уходит от пальца со скоростью ~420 dp/с; точка «оживает», когда он до неё дошёл
        val local = age - d / 420
        if (local <= 0) return
        val env = exp(-(local * 4.5 + d / 520))
        // затухшая волна (меньше сотой доли сдвига) — не тратим на неё синусы
        if (env <= 0.0007) return
        when (poke.kind) {
            1 -> {
                val wave = sin(local * 9)
                val angle = 0.5 * wave * env * min(1.0, 60 / d + 0.25)
                val ca = cos(angle)
                val sa = sin(angle)
                out.dx = vx * ca - vy * sa - vx
                out.dy = vx * sa + vy * ca - vy
                out.scale = 1 + 0.25 * abs(wave) * env
            }
            2 -> {
                val hop = abs(sin(local * 10)) * env
                out.dy = -10 * hop
                out.scale = 1 + 0.45 * hop
            }
            else -> {
                val wave = sin(local * 12)
                val push = 14 * wave * env
                out.dx = vx / d * push
                out.dy = vy / d * push
                out.scale = 1 + 0.35 * max(0.0, wave) * env
            }
        }
    }

    /**
     * Мягкий край маски знака: размытие 3×3 (центр весит 4, остальные 1) с усилением 1.25, как полутон. [mask] — `cols × rows`,
     * 0…1 (доля из четырёх проб на клетку).
     */
    fun blurMask(mask: FloatArray, cols: Int, rows: Int): FloatArray {
        if (cols <= 0 || rows <= 0) return FloatArray(0)
        val out = FloatArray(cols * rows)
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                var sum = 0f
                var n = 0f
                for (dy in -1..1) {
                    val r = row + dy
                    if (r < 0 || r >= rows) continue
                    for (dx in -1..1) {
                        val c = col + dx
                        if (c < 0 || c >= cols) continue
                        val w = if (dx == 0 && dy == 0) 4f else 1f
                        sum += mask[r * cols + c] * w
                        n += w
                    }
                }
                out[row * cols + col] = min(1f, sum / n * 1.25f)
            }
        }
        return out
    }
}
