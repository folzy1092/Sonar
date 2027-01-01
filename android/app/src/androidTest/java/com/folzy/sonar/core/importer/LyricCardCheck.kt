package com.folzy.sonar.core.importer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.share.LyricCardArt
import com.folzy.sonar.core.share.LyricCardLayout
import java.io.ByteArrayOutputStream

/** Native renderer: synthetic input/cover only, no account, network or real lyrics. */
internal suspend fun checkLyricCard(context: Context): String {
    val track = Track("local:synthetic", "Test title", "Test artist")
    val cover = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(150, 70, 90)) }
    try {
        for (format in LyricCardLayout.Format.entries) {
            for (image in listOf(cover, null)) {
                val bitmap = LyricCardArt.render(context, listOf("Synthetic row A", "Synthetic row B"), track, image, null, format)
                try {
                    check(bitmap.width == format.width && bitmap.height == format.height)
                    val ink = bitmap.getPixel(110, format.height / 2)
                    check(Color.alpha(ink) == 255)
                    val output = ByteArrayOutputStream()
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    val bytes = output.toByteArray()
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    check(bounds.outWidth == format.width && bounds.outHeight == format.height)
                } finally {
                    bitmap.recycle()
                }
            }
        }
        return "lyric-card: 4 feed/story with/without cover PNG renders"
    } finally {
        cover.recycle()
    }
}
