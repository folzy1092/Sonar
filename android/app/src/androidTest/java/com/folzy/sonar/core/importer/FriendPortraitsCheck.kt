package com.folzy.sonar.core.importer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.features.friends.friendPortraitCandidate
import java.io.ByteArrayOutputStream

/** Native pixel decode and the same selector as both Compose shelves, no HTTP, users or external media. */
internal fun checkFriendPortraits(): String {
    val png = ByteArrayOutputStream().use { out ->
        val sample = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        sample.eraseColor(Color.BLUE)
        check(sample.compress(Bitmap.CompressFormat.PNG, 100, out))
        sample.recycle()
        out.toByteArray()
    }
    var photos = 0
    var covers = 0
    var missing = 0
    repeat(8) { i ->
        val tile = FriendProfile.TopArtist("Fixture", "sca:${i+1}", "https://tile.invalid/photo/$i",
            "https://tile.invalid/cover/$i", refVerified = i < 6)
        var refreshed: String? = null
        val failures = mutableSetOf<String>()
        while (true) {
            val candidate = friendPortraitCandidate(tile, refreshed, failures)
            if (candidate == null) { missing++; break }
            val decodable = candidate.url.contains("/photo/") && i < 4 ||
                candidate.url.contains("/fresh/") && i < 6 || candidate.url.contains("/cover/") && i == 6
            val bytes = if (decodable) png else byteArrayOf(0, 1)
            val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (image != null) {
                if (candidate.portrait) photos++ else covers++
                image.recycle()
                break
            }
            check(failures.add(candidate.url))
            if (candidate.portrait) refreshed = "https://tile.invalid/fresh/$i"
        }
    }
    check(photos == 6 && covers == 1 && missing == 1)
    return "portrait=6 cover=1 placeholder=1 total=8 (native decode, not live coverage)"
}
