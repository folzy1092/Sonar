package com.folzy.sonar.core.account

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.util.Locale
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Это устройство для списка «Устройства» — порт `ios/Sonar/Core/Account/DeviceInfo.swift`: человекочитаемая модель
// («Google Pixel 9»), постоянный id (`SessionVault.deviceId`), версия Android и Sonar. На ПК то же собирает Windows-клиент:
// «Windows 10 (Folzy)». Поля `device` в `POST /auth/login|register`, `PUT /me/device` — docs/API.md §1; **набор полей —
// как у iOS `DeviceDescriptor`, менять во всех местах**. Модель аккаунта (`AccountModels`) здесь не нужна: тело — готовый `JsonObject`.

object DeviceInfo {
    private const val EMULATOR_SUFFIX = " (эмулятор)"
    private const val FALLBACK_NAME = "Android"
    private val EMULATOR_HARDWARE = setOf("goldfish", "ranchu")

    /** «Google Pixel 9», «Samsung SM-S928B»; модель уже с названием производителя («OnePlus 12» у «OnePlus») — без повтора. */
    fun name(manufacturer: String?, model: String?, isEmulator: Boolean = false): String {
        val maker = manufacturer?.trim().orEmpty()
        val device = model?.trim().orEmpty()
        val base = when {
            device.isEmpty() && maker.isEmpty() -> FALLBACK_NAME
            device.isEmpty() -> maker.capitalized()
            maker.isEmpty() || device.startsWith(maker, ignoreCase = true) -> device.capitalized()
            else -> "${maker.capitalized()} $device"
        }
        return if (isEmulator) base + EMULATOR_SUFFIX else base
    }

    /** «Android 15»; версии нет — «Android API 35». */
    fun osVersion(release: String?, sdkInt: Int): String {
        val version = release?.trim().orEmpty()
        return if (version.isEmpty()) "Android API $sdkInt" else "Android $version"
    }

    /** Эмулятор Android Studio: у образов `generic` в отпечатке, `sdk_gphone…` в модели, `goldfish` / `ranchu` в железе. */
    fun looksLikeEmulator(fingerprint: String?, model: String?, hardware: String?): Boolean {
        val print = fingerprint.orEmpty().lowercase(Locale.ROOT)
        val device = model.orEmpty().lowercase(Locale.ROOT)
        return print.startsWith("generic") || print.contains("emulator") || device.contains("emulator") ||
            device.startsWith("sdk_gphone") || hardware?.lowercase(Locale.ROOT) in EMULATOR_HARDWARE
    }

    /** Что уходит на сервер при входе и при каждом запуске: `{id, name, platform, os, app_version, build?}`. */
    fun descriptor(id: String, name: String, os: String, appVersion: String, build: Int?): JsonObject {
        val fields = linkedMapOf<String, JsonElement>(
            "id" to JsonPrimitive(id),
            "name" to JsonPrimitive(name),
            "platform" to JsonPrimitive(NowPushGate.PLATFORM),
            "os" to JsonPrimitive(os),
            "app_version" to JsonPrimitive(appVersion),
        )
        if (build != null) fields["build"] = JsonPrimitive(build)
        return JsonObject(fields)
    }

    /** Это устройство и эта сборка: модель и ОС из `Build`, версия и номер сборки — из манифеста приложения. */
    fun current(context: Context, deviceId: String): JsonObject {
        val emulator = looksLikeEmulator(Build.FINGERPRINT, Build.MODEL, Build.HARDWARE)
        val (version, build) = appVersionAndBuild(context)
        return descriptor(
            id = deviceId,
            name = name(Build.MANUFACTURER, Build.MODEL, emulator),
            os = osVersion(Build.VERSION.RELEASE, Build.VERSION.SDK_INT),
            appVersion = version,
            build = build,
        )
    }

    /** `versionName` и `versionCode` (`CFBundleShortVersionString` / `CFBundleVersion` на iPhone). Не прочиталось — «0.0.0», без номера. */
    private fun appVersionAndBuild(context: Context): Pair<String, Int?> {
        val info = runCatching {
            val manager = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                manager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull() ?: return "0.0.0" to null
        return (info.versionName ?: "0.0.0") to PackageInfoCompat.getLongVersionCode(info).toInt()
    }

    private fun String.capitalized(): String = replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
}
