package com.folzy.sonar.core.importer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.provider.Settings
import com.folzy.sonar.core.update.PackageSignerCheck
import com.folzy.sonar.core.update.SignedUpdateException
import com.folzy.sonar.core.update.SyntheticFeed
import com.folzy.sonar.core.update.UpdateChannels
import com.folzy.sonar.core.update.UpdateManifest
import com.folzy.sonar.core.update.UpdateRules
import java.io.File

/** android/scripts/check-isolated-update.sh. Файл для PackageManager только проверяем и не устанавливаем. */
internal fun checkIsolatedUpdate(context: Context): String {
    check(android.os.Build.MODEL.contains("sdk", ignoreCase = true))
    check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val candidate = File(context.cacheDir, "studio-update-foreign.apk")
    check(candidate.length() in 1..1_000_000)
    val checkSigner = PackageSignerCheck(context)
    check(checkSigner.sameSignerAsInstalled(File(context.applicationInfo.sourceDir)))
    @Suppress("DEPRECATION")
    val archive = checkNotNull(context.packageManager.getPackageArchiveInfo(candidate.path, 0))
    check(archive.packageName == context.packageName && !checkSigner.sameSignerAsInstalled(candidate))

    val feed = SyntheticFeed(candidate.readBytes())
    val channel = UpdateChannels.channel("beta", listOf("beta"))
    check(channel == "beta")
    val release = feed.release(mandatory = true)
    val decision = feed.verify(release, channel = channel)
    decision.verifyApk(candidate)
    val view = UpdateManifest(
        enabled = true, build = 11, version = "1", title = null, notes = "", pageUrl = "",
        apkUrl = decision.downloadUrl, minimumBuild = 1, size = decision.size,
        sections = null, signed = decision,
    )
    check(UpdateRules.isRequired(view, 10))
    val optional = view.copy(minimumBuild = 11, signed = feed.verify(feed.release()))
    check(!UpdateRules.isRequired(optional, 10))
    fun rejected(block: () -> Unit) {
        check(runCatching(block).exceptionOrNull() is SignedUpdateException)
    }
    rejected { feed.verify(release, nowMs = decision.expiresAt) }
    rejected { feed.verify(release, channel = UpdateChannels.channel("stable", listOf("beta"))) }
    rejected { feed.verify(feed.release(build = 9)) }
    return "AND-09 signer=true foreign=false channel=beta expired=false mandatory=both downgrade=false"
}
