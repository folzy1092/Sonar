package com.folzy.sonar.core.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

// Сертификат подписи APK с GitHub обязан совпадать с сертификатом установленного Sonar (docs/UPDATE_CHANNELS.md,
// «Android дополнительно»): сверяются SHA-256 сертификатов до передачи файла установщику. Чистая часть — [ApkSigners].

/** Сравнение подписантов — чистые функции, проверяются юнит-тестами на JVM. */
object ApkSigners {
    /** SHA-256 сертификатов строчным hex. */
    fun fingerprints(certificates: List<ByteArray>): Set<String> = certificates.mapTo(mutableSetOf()) { certificate ->
        MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** Тот же набор сертификатов; пустой с любой стороны (не прочитался) — не совпадает. */
    fun same(installed: List<ByteArray>, candidate: List<ByteArray>): Boolean =
        installed.isNotEmpty() && candidate.isNotEmpty() && fingerprints(installed) == fingerprints(candidate)
}

/** Проверка подписанта скачанного APK (у теста — подмена). Блокирующая: вызывать на IO. */
fun interface ApkSignerCheck {
    fun sameSignerAsInstalled(apk: File): Boolean
}

/** `PackageManager`: на Android 9+ — `GET_SIGNING_CERTIFICATES`, ниже (или если архив не отдал `signingInfo`) — `GET_SIGNATURES`. */
class PackageSignerCheck(private val context: Context) : ApkSignerCheck {
    override fun sameSignerAsInstalled(apk: File): Boolean {
        val manager = context.packageManager
        val archivePackage = runCatching { archiveInfo(manager, apk, 0)?.packageName }.getOrNull()
        if (archivePackage != context.packageName) return false
        val installed = certificates { flags -> installedInfo(manager, flags) }
        val candidate = certificates { flags -> archiveInfo(manager, apk, flags) }
        return ApkSigners.same(installed, candidate)
    }

    private fun certificates(read: (Int) -> PackageInfo?): List<ByteArray> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = runCatching { read(PackageManager.GET_SIGNING_CERTIFICATES) }.getOrNull()?.signingInfo
            if (info != null) {
                // текущий подписант: при нескольких — все, иначе последний в истории ротации
                val current = if (info.hasMultipleSigners()) info.apkContentsSigners?.toList()
                else info.signingCertificateHistory?.lastOrNull()?.let { listOf(it) }
                if (!current.isNullOrEmpty()) return current.map { it.toByteArray() }
            }
        }
        @Suppress("DEPRECATION")
        val legacy = runCatching { read(PackageManager.GET_SIGNATURES) }.getOrNull()?.signatures
        return legacy?.map { it.toByteArray() }.orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun installedInfo(manager: PackageManager, flags: Int): PackageInfo? = manager.getPackageInfo(context.packageName, flags)

    @Suppress("DEPRECATION")
    private fun archiveInfo(manager: PackageManager, apk: File, flags: Int): PackageInfo? = manager.getPackageArchiveInfo(apk.path, flags)
}
