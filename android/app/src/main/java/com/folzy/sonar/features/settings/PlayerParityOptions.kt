package com.folzy.sonar.features.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.LocalSettings
import java.util.Locale

internal object MobileOption {
    const val QUEUE = "queue.view"
    const val FOLLOW = "queue.add_following"
    const val LEFT = "gestures.player.left"
    const val RIGHT = "gestures.player.right"
    const val WHY = "player.wave_why"
    const val HAPTICS = "general.haptics"
}

@Composable
internal fun <T> observe(key: String, load: (SharedPreferences) -> T): T {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var value by remember(prefs, key) { mutableStateOf(load(prefs)) }
    DisposableEffect(prefs, key) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed == key) value = load(prefs)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        value = load(prefs)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return value
}
@Composable
internal fun mobileFlag(key: String, fallback: Boolean): Boolean {
    val layer by LocalSettings.values.collectAsState()
    val base = observe(key) { it.getBoolean(key, fallback) }
    return layer[key] as? Boolean ?: base
}
@Composable
internal fun queueCovers(): Boolean {
    val layer by LocalSettings.values.collectAsState()
    val base = observe(MobileOption.QUEUE) { it.getString(MobileOption.QUEUE, "extended") }
    return (layer[MobileOption.QUEUE] as? String ?: base) != "normal"
}
private fun Context.setFlag(key: String, on: Boolean) {
    LocalSettings.drop(key)
    getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(key, on).apply()
}
@Composable
internal fun QueueAppearanceOptions() {
    val ctx = LocalContext.current
    SettingsSection(t("Вид очереди")) {
        Segments(listOf("normal" to t("Обычный"), "extended" to t("Развернутый")), if (queueCovers()) "extended" else "normal", {
            LocalSettings.drop(MobileOption.QUEUE)
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(MobileOption.QUEUE, it).apply()
        })
    }
}
@Composable
internal fun ReasonOption() {
    val ctx = LocalContext.current
    SettingsCard { ToggleRow(R.drawable.ic_info, t("Почему этот трек"), null, mobileFlag(MobileOption.WHY, false),
        { ctx.setFlag(MobileOption.WHY, it) }) }
}
@Composable
internal fun HapticsOption() {
    val ctx = LocalContext.current
    SettingsSection(t("Отклик")) { ToggleRow(R.drawable.ic_wave, t("Тактильный отклик"), null, mobileFlag(MobileOption.HAPTICS, true),
        { ctx.setFlag(MobileOption.HAPTICS, it) }) }
}

private object SilentFeedback : HapticFeedback { override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {} }
@Composable
internal fun AppFeedback(content: @Composable () -> Unit) {
    val system = LocalHapticFeedback.current
    CompositionLocalProvider(LocalHapticFeedback provides if (mobileFlag(MobileOption.HAPTICS, true)) system else SilentFeedback, content = content)
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext !== this) baseContext.activity() else null
    else -> null
}
@Composable
internal fun InterfaceLanguage() {
    val ctx = LocalContext.current
    val raw = observe(I18n.LANGUAGE_KEY) { it.getString(I18n.LANGUAGE_KEY, null) }
    val languages = listOf("" to t("Как в системе")) + Lang.entries.map { lang ->
        val locale = Locale.forLanguageTag(lang.code)
        lang.code to locale.getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }
    }
    var choosing by remember { mutableStateOf(false) }
    SettingsSection(t("Язык")) { LinkRow(R.drawable.ic_translate, t("Язык интерфейса"), languages.firstOrNull { it.first == raw }?.second ?: languages.first().second, { choosing = true }) }
    if (choosing) MobileChoiceSheet(t("Язык интерфейса"), languages, raw.orEmpty(), { choosing = false }) { code ->
        if (code != raw.orEmpty()) {
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(I18n.LANGUAGE_KEY, code).apply()
            I18n.install(ctx)
            ctx.activity()?.recreate()
        }
    }
}

@Composable
internal fun AddFollowingOption() {
    val ctx = LocalContext.current
    SettingsCard { ToggleRow(R.drawable.ic_list_check, t("Добавлять следующие"), null, mobileFlag(MobileOption.FOLLOW, true),
        { ctx.setFlag(MobileOption.FOLLOW, it) }) }
}
internal enum class PlayerGesture(val key: String, val label: String, val fallback: String) {
    Left(MobileOption.LEFT, "Свайп влево", "next"),
    Right(MobileOption.RIGHT, "Свайп вправо", "previous"),
    MiniLeft("gestures.mini.left", "Свайп влево", "next"),
    MiniRight("gestures.mini.right", "Свайп вправо", "previous"),
    DoubleTap("gestures.cover.double_tap", "Двойной тап", "off"),
    TripleTap("gestures.cover.triple_tap", "Тройной тап", "off");

    @Composable fun selected(): String {
        val base = observe(key) { it.getString(key, fallback) }
        val layer by LocalSettings.values.collectAsState()
        return (layer[key] as? String ?: base)?.takeIf { it in swipeValues } ?: fallback
    }
}

@Composable
internal fun coverSwipeAction(left: Boolean) = (if (left) PlayerGesture.Left else PlayerGesture.Right).selected()

private val swipeValues = listOf("off", "next", "previous", "like")
private val swipeLabels = listOf("Выключено", "Следующий трек", "Предыдущий трек", "Нравится")

@Composable internal fun CoverSwipeOptions() = GestureRows("Плеер", PlayerGesture.Left, PlayerGesture.Right)
@Composable internal fun MiniSwipeOptions() = GestureRows("Мини-плеер", PlayerGesture.MiniLeft, PlayerGesture.MiniRight)
@Composable internal fun CoverMultiTapOptions() = GestureRows("Обложка плеера", PlayerGesture.DoubleTap, PlayerGesture.TripleTap)

@Composable
private fun GestureRows(title: String, first: PlayerGesture, second: PlayerGesture) {
    val ctx = LocalContext.current
    var which by remember { mutableStateOf<PlayerGesture?>(null) }
    SettingsSection(t(title)) {
        for (gesture in listOf(first, second)) {
            if (gesture == second) RowDivider()
            LinkRow(R.drawable.ic_finger_tap, t(gesture.label),
                t(swipeLabels[swipeValues.indexOf(gesture.selected())]), { which = gesture })
        }
    }
    which?.let { gesture ->
        MobileChoiceSheet(t(gesture.label), swipeValues.zip(swipeLabels.map { t(it) }),
            gesture.selected(), { which = null }) { value ->
            LocalSettings.drop(gesture.key)
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(gesture.key, value).apply()
            which = null
        }
    }
}

internal fun followRows(context: Context): Boolean = LocalSettings[MobileOption.FOLLOW] as? Boolean
    ?: context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(MobileOption.FOLLOW, true)
