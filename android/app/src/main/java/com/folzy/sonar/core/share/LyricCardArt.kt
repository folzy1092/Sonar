package com.folzy.sonar.core.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.stats.CoverAccent
import com.folzy.sonar.core.stats.Lch
import com.folzy.sonar.core.stats.Oklch
import com.folzy.sonar.ui.components.CoverLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive

/** Renders only the explicitly selected, already-loaded lyrics. No audio or lyric lookup. */
internal object LyricCardArt {
    private val renderer = Dispatchers.Default.limitedParallelism(1)
    suspend fun cover(context: Context, track: Track): Bitmap? {
        val url = track.coverUrl?.takeIf(String::isNotBlank) ?: return null
        return try {
            val request = ImageRequest.Builder(context).data(SonarApp.downloads.knownCover(url) ?: url)
                .size(1080).allowHardware(false).build()
            (CoverLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private data class Tones(val dark: Int, val sub: Int, val quiet: Int)
    private fun tones(cover: Bitmap?): Tones {
        val accent = cover?.let {
            val side = 64
            val small = Bitmap.createScaledBitmap(it, side, side, true)
            try {
                val pixels = IntArray(side * side)
                small.getPixels(pixels, 0, side, 0, 0, side, side)
                CoverAccent.pick(pixels)
            } finally {
                if (small !== it) small.recycle()
            }
        }
        val lch = accent?.let(Oklch::of) ?: Lch(0.0, 0.0, 0.0)
        fun tone(light: Double, scale: Double, cap: Double) = Oklch.rgb(Lch(light, minOf(lch.c * scale, cap), lch.h)).argb
        return Tones(tone(.17, .45, .045), tone(.84, .35, .05), tone(.70, .3, .04))
    }

    suspend fun render(
        context: Context, lines: List<String>, track: Track, cover: Bitmap?, link: String?, format: LyricCardLayout.Format,
    ): Bitmap = withContext(renderer) {
        ensureActive()
        val bitmap = Bitmap.createBitmap(format.width, format.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val bold = Typeface.create("sans-serif", Typeface.BOLD)
            val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fun measure(text: String, size: Int): Float {
                paint.typeface = bold
                paint.textSize = size.toFloat()
                return paint.measureText(text)
            }
            val layout = LyricCardLayout.layout(lines, format, ::measure)
            val tone = tones(cover)
            val w = format.width.toFloat()
            val h = format.height.toFloat()
            val pad = (w - LyricCardLayout.textWidth) / 2
            val footTop = h - 96f - 104f
            val quoteHeight = layout.verses.sumOf { it.size } * layout.size * 1.14f +
                (layout.verses.size - 1).coerceAtLeast(0) * layout.size * .5f
            val quoteBottomTop = footTop - 64f - quoteHeight
            canvas.drawColor(tone.dark)

            fun crop(image: Bitmap, bounds: RectF, radius: Float = 0f) {
                val factor = maxOf(bounds.width() / image.width, bounds.height() / image.height)
                val width = image.width * factor
                val height = image.height * factor
                val dest = RectF(bounds.centerX() - width / 2, bounds.centerY() - height / 2,
                    bounds.centerX() + width / 2, bounds.centerY() + height / 2)
                canvas.save()
                if (radius > 0) canvas.clipPath(android.graphics.Path().apply {
                    addRoundRect(bounds, radius, radius, android.graphics.Path.Direction.CW)
                }) else canvas.clipRect(bounds)
                paint.color = Color.WHITE
                canvas.drawBitmap(image, null, dest, paint)
                canvas.restore()
            }

            val quoteTop: Float
            if (cover != null && cover.width > 0 && cover.height > 0) {
                val coverHeight = (quoteBottomTop + 140f).coerceIn(h * .4f, h * .75f)
                crop(cover, RectF(0f, 0f, w, coverHeight))
                val fadeTop = coverHeight - 480f
                val stops = FloatArray(9) { it / 8f }
                val colors = IntArray(9) { i ->
                    val x = stops[i]
                    val alpha = (255f * x * x * (3f - 2f * x)).toInt()
                    (tone.dark and 0x00ffffff) or (alpha shl 24)
                }
                paint.shader = LinearGradient(0f, fadeTop, 0f, coverHeight, colors, stops, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, fadeTop, w, coverHeight, paint)
                paint.shader = null
                quoteTop = quoteBottomTop
            } else {
                quoteTop = maxOf(120f, (footTop - quoteHeight) / 2f - 40f)
            }
            fun drawText(text: String, face: Typeface, size: Int, color: Int, x: Float, y: Float, width: Float? = null) {
                if (text.isBlank()) return
                val value = if (width == null) text else LyricCardLayout.fit(text, size, width, { word, px ->
                    paint.typeface = face
                    paint.textSize = px.toFloat()
                    paint.measureText(word)
                })
                paint.typeface = face
                paint.color = color
                paint.textSize = size.toFloat()
                // Canvas's raw drawText does not shape mixed-direction strings; draw a single-line StaticLayout.
                val tp = android.text.TextPaint(paint)
                val measured = android.text.Layout.getDesiredWidth(value, tp).toInt().coerceAtLeast(1) + 2
                val textLayout = android.text.StaticLayout.Builder.obtain(value, 0, value.length, tp, measured)
                    .setIncludePad(false).setMaxLines(1).build()
                canvas.save()
                canvas.translate(x, y - textLayout.getLineBaseline(0))
                textLayout.draw(canvas)
                canvas.restore()
            }
            var y = quoteTop
            for (verse in layout.verses) {
                for (row in verse) {
                    y += layout.size * 1.14f
                    drawText(row, bold, layout.size, Color.WHITE, pad, y - layout.size * .19f)
                }
                y += layout.size * .5f
            }
            val foot = RectF(pad, footTop, pad + 104f, footTop + 104f)
            if (cover != null) crop(cover, foot, 20f) else {
                paint.color = 0x1fffffff
                canvas.drawRoundRect(foot, 20f, 20f, paint)
            }
            val x = pad + 132f
            val width = w - pad - 56f - 40f - x
            drawText(track.title, bold, 38, Color.WHITE, x, footTop + 44f, width)
            drawText(track.artist, medium, 32, tone.sub, x, footTop + 88f, width)
            ContextCompat.getDrawable(context, R.drawable.ic_logo)?.mutate()?.let { logo ->
                val left = (w - pad - (820f + 632f) / 2f * 56f / 820f).toInt()
                val top = (footTop + 24f).toInt()
                logo.setTint(Color.WHITE)
                logo.alpha = 230
                logo.setBounds(left, top, left + 56, top + 56)
                logo.draw(canvas)
            }
            if (!link.isNullOrBlank()) drawText(link.removePrefix("https://"), medium, 26, tone.quiet, pad, h - 48f, w - pad * 2)
            ensureActive()
            bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }
}
