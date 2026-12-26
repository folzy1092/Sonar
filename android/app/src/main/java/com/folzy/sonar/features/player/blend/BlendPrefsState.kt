package com.folzy.sonar.features.player.blend

import com.folzy.sonar.core.share.LocalSettings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.blend.BlendKeyNames
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.TransitionMode
import com.folzy.sonar.core.flags.FeatureFlags
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.blend.DecksPrefs

// Настройки сведения для экранов: читаются из `SharedPreferences` "settings" теми же ключами и тем же разбором, что у плеера
// (`DecksPrefs`, docs/SETTINGS.md), и обновляют экран на каждое изменение. Пишутся теми же типами, что `SettingsStore.set` на
// iPhone: Boolean, Int, String. **Менять в обоих местах: iOS `SettingsStore`-ключи `audio.blend*`, Android.**

private const val SETTINGS_PREFS = "settings"
private const val DEBUG_KEY = "audio.blend_debug"

/** Снимок настроек сведения на момент отрисовки. */
internal class BlendPrefsSnapshot(
    val enabled: Boolean,
    val crossfadeSec: Double,
    val settings: BlendSettings,
    val debug: Boolean,
) {
    val mode: TransitionMode get() = BlendScreensLogic.modeOf(enabled, crossfadeSec)
}

/**
 * Сведение — Sonar Deep: без подписки при включённых пределах (и в «Тест Free») оно не звучит (`ServiceDeckHost.blendOn`),
 * настройка `audio.blend` при этом цела. Один замок на тумблер, выбор режима и «Играть со сведением» из сета — как
 * `SonarDeep.locked(SonarDeep.mine())` на iPhone и `deepLocked(mySubscription())` на ПК.
 */
internal object BlendDeepLock {
    fun locked(user: AccountUser?): Boolean = DeepAccess.locked(SonarDeep.mine(user))

    /** Замок закрыт — причина тостом ([FreeTestMode.notice]), true: действие не выполнять и настройку не писать. */
    fun refused(user: AccountUser?): Boolean {
        if (!locked(user)) return false
        FreeTestMode.notice(FreeTestMode.deepReason(FreeTestMode.activeFor(user?.id)))
        return true
    }

    /** Подсказка под переключателем «Сведение», когда замок закрыт (`BlendButton.svelte`, `BlendSheet.swift`). */
    fun hint(user: AccountUser?): String =
        if (FreeTestMode.activeFor(user?.id)) t("Режим тестирования Free: сведение не звучит, настройка сохранится")
        else t("Сведение — только с Sonar Deep. Настройка сохранится")
}

/** Вошедший аккаунт; экран перерисуется на смене аккаунта, подписки и режима «Тест Free» (от них зависит замок сведения). */
@Composable
internal fun rememberBlendDeepUser(): AccountUser? {
    val state by SonarApp.account.state.collectAsState()
    val testOwner by FreeTestMode.owner.collectAsState()
    return remember(state, testOwner) { SonarApp.account.user }
}

/** Запись настроек сведения. [user] — чьи права проверять (в приложении — вошедший аккаунт; тесты подставляют своего). */
internal class BlendPrefsEditor(
    private val prefs: SharedPreferences,
    private val user: () -> AccountUser? = { SonarApp.account.user },
) {
    fun snapshot(): BlendPrefsSnapshot {
        val read = DecksPrefs.of(prefs)
        return BlendPrefsSnapshot(
            enabled = read.blendEnabled,
            crossfadeSec = read.crossfadeSec,
            settings = read.blendSettings(),
            debug = prefs.all[DEBUG_KEY] == true,
        )
    }

    fun setEnabled(on: Boolean) {
        if (on && refusedByDeep()) return
        LocalSettings.drop(BlendKeyNames.ENABLED)
        prefs.edit().putBoolean(BlendKeyNames.ENABLED, on).apply()
    }

    /** Выбор режима: `audio.blend` и `audio.crossfade` вместе, как `applyMode` на iPhone. */
    fun setMode(mode: TransitionMode) {
        if (mode == TransitionMode.BLEND && refusedByDeep()) return
        val values = BlendScreensLogic.pick(mode, snapshot().crossfadeSec)
        LocalSettings.drop(BlendKeyNames.ENABLED, BlendKeyNames.CROSSFADE)
        prefs.edit()
            .putBoolean(BlendKeyNames.ENABLED, values.blend)
            .putInt(BlendKeyNames.CROSSFADE, values.crossfade.toInt())
            .apply()
    }

    /** Сведение — Sonar Deep: без подписки при включённых пределах (и в «Тест Free») не включаем, причина — тостом. */
    private fun refusedByDeep(): Boolean = BlendDeepLock.refused(user())

    fun setCrossfade(sec: Int) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.CROSSFADE) }.putInt(BlendKeyNames.CROSSFADE, sec).apply()

    fun setType(raw: String) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.TYPE) }.putString(BlendKeyNames.TYPE, raw).apply()

    fun setLength(sec: Int) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.LENGTH) }.putInt(BlendKeyNames.LENGTH, sec).apply()

    fun setTiming(mode: String) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.TIMING) }.putString(BlendKeyNames.TIMING, mode).apply()
    fun setStart(sec: Int) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.START_BEFORE) }.putInt(BlendKeyNames.START_BEFORE, sec.coerceIn(1, 45)).apply()
    fun setCut(sec: Int) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.CUT) }.putInt(BlendKeyNames.CUT, sec).apply()

    fun setTempo(pct: Int) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.TEMPO) }.putInt(BlendKeyNames.TEMPO, pct).apply()

    fun setKeyShift(on: Boolean) = prefs.edit().also { LocalSettings.drop(BlendKeyNames.KEY) }.putBoolean(BlendKeyNames.KEY, on).apply()

    fun setDebug(on: Boolean) = prefs.edit().putBoolean(DEBUG_KEY, on).apply()
}

/** Редактор и живой снимок: экран перерисуется, когда любой ключ в "settings" поменялся (в том числе из другого листа). */
@Composable
internal fun rememberBlendPrefs(): Pair<BlendPrefsSnapshot, BlendPrefsEditor> {
    val context = LocalContext.current
    val prefs = remember { context.applicationContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE) }
    val editor = remember(prefs) { BlendPrefsEditor(prefs) }
    var version by remember { mutableIntStateOf(0) }
    // слушатель держим в `remember`: `SharedPreferences` хранит его слабой ссылкой
    val listener = remember { SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> version += 1 } }
    DisposableEffect(prefs) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val local by LocalSettings.values.collectAsState()
    val snapshot = remember(version, editor, local) { editor.snapshot() }
    return snapshot to editor
}

/**
 * Сведение отключено дистанционно (`core/flags/RemoteFlags.kt`): управление неактивно, а настройка `audio.blend` не меняется.
 * Перечитывается, когда приходит новый документ или наступает срок (`tick`).
 */
@Composable
internal fun rememberBlendRemoteOff(): Boolean {
    val flags = SonarApp.remoteFlags
    val tick by flags.tick.collectAsState()
    return remember(tick) { flags.isOff(FeatureFlags.BLEND) }
}
