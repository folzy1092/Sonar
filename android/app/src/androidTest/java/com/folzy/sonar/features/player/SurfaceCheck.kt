package com.folzy.sonar.features.player

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.app.root.ChromeLayout
import com.folzy.sonar.app.root.MiniPlayer
import com.folzy.sonar.app.root.MiniPlayerState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Theme
import java.util.concurrent.atomic.AtomicInteger

/** Проверка настоящей семантики кнопок в тестовом окне. Ни одна команда не уходит в рабочий транспорт. */
class SurfaceCheck : Instrumentation() {
    private var talkBack = false
    private val automation by lazy { getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES) }
    private val closes = AtomicInteger()
    private val presses = AtomicInteger()
    private val open = AtomicInteger()
    private val like = AtomicInteger()
    private val queue = AtomicInteger()
    private val toggles = AtomicInteger()
    private val swipes = AtomicInteger()
    private val haptics = AtomicInteger()
    private val epoch = mutableLongStateOf(1)
    private val queueEpoch = mutableLongStateOf(1)
    private val available = mutableStateOf(true)
    private val feedback = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { haptics.incrementAndGet() }
    }
    private val next = Track("sc:2", "Second", "Test")
    private val mini = MiniPlayerState("A long studio title", "Northern lights", false, false, { 0.66f })

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        talkBack = arguments?.getString("talkBack") == "true"
        start()
    }

    private fun mount(activity: SonarActivity) {
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    CompositionLocalProvider(LocalHapticFeedback provides feedback) {
                        ProvidePlayerSurfaces(null) {
                            val close = rememberCloseDrag(Float.MAX_VALUE) { closes.incrementAndGet() }
                            PlayerPullSurface(Modifier, close, Modifier, close.modifier) {
                                Column(
                                    Modifier.fillMaxSize().background(Theme.background).padding(horizontal = 16.dp, vertical = 32.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    PlayerCover("sc:1", null, { available.value }, { swipes.incrementAndGet() },
                                        epoch.longValue, true, { _, _ -> presses.incrementAndGet() }, { true },
                                        Modifier.fillMaxWidth().weight(1f), queueEpoch = queueEpoch.longValue)
                                    PlayerQueueFooter(next, { queue.incrementAndGet() })
                                    MiniPlayer(mini, false, { open.incrementAndGet() }, { like.incrementAndGet() },
                                        { toggles.incrementAndGet() }, Modifier.fillMaxWidth().height(ChromeLayout.MINI_HEIGHT.dp))
                                    MiniPlayer(mini.copy(isPlaying = true), true, { open.incrementAndGet() }, { like.incrementAndGet() },
                                        { toggles.incrementAndGet() }, Modifier.width(204.dp).height(ChromeLayout.CIRCLE.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        waitForIdleSync()
        waitForLabel(t("Обложка"))
        SystemClock.sleep(1200)
    }

    private fun visibleNodes(): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser) add(node)
            for (index in 0 until node.childCount) node.getChild(index)?.let(::visit)
        }
        automation.rootInActiveWindow?.takeIf { it.packageName == targetContext.packageName }?.let(::visit)
    }

    private fun waitForLabel(label: String): AccessibilityNodeInfo {
        repeat(60) {
            visibleNodes().firstOrNull { it.contentDescription?.toString()?.startsWith(label) == true }?.let { return it }
            SystemClock.sleep(100)
        }
        error("Missing label $label")
    }

    private fun click(label: String, count: AtomicInteger) {
        var node = waitForLabel(label)
        while (!node.isClickable) node = requireNotNull(node.parent)
        val rect = Rect().also(node::getBoundsInScreen)
        val min = 47 * targetContext.resources.displayMetrics.density
        check(rect.width() >= min && rect.height() >= min) { "Small target $label $rect" }
        if (talkBack) {
            val manager = targetContext.getSystemService(AccessibilityManager::class.java)
            check(manager.isTouchExplorationEnabled && manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_SPOKEN,
            ).any { it.resolveInfo.serviceInfo.packageName == "com.google.android.marvin.talkback" }) {
                "TalkBack disabled"
            }
            check(node.isAccessibilityFocused || node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) {
                "No accessibility focus for $label"
            }
        }
        val before = count.get()
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Inaccessible $label" }
        waitForIdleSync()
        SystemClock.sleep(220)
        check(count.get() == before + 1) { "Wrong action $label" }
    }

    private fun gesture(activity: SonarActivity, cancel: Boolean, vertical: Boolean = false, midway: (() -> Unit)? = null) {
        val rect = Rect().also(waitForLabel(t("Обложка"))::getBoundsInScreen)
        val start = SystemClock.uptimeMillis()
        fun event(type: Int, fraction: Float) {
            runOnMainSync {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), type,
                    if (vertical) rect.exactCenterX() else rect.left + rect.width() * fraction,
                    if (vertical) rect.bottom - rect.height() * fraction else rect.exactCenterY(), 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            SystemClock.sleep(35)
        }
        event(MotionEvent.ACTION_DOWN, 0.91f)
        for (i in 1..6) {
            event(MotionEvent.ACTION_MOVE, 0.91f - i * 0.13f)
            if (i == 4 && midway != null) {
                runOnMainSync { midway() }
                waitForIdleSync()
            }
        }
        event(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, 0.13f)
        SystemClock.sleep(600)
    }

    private fun checkButtons() {
        click(t("Обложка"), presses)
        click(t("В Любимые"), like)
        click(t("Играть"), toggles)
        click(t("Пауза"), toggles)
        click(t("Далее"), queue)
        check(open.get() == 0) { "Nested action opened mini player" }
    }

    override fun onStart() {
        val result = runCatching {
            val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
            mount(activity)
            sendStatus(1, Bundle().apply { putString("stream", "PORTRAIT\n") })
            SystemClock.sleep(4000)
            gesture(activity, true)
            val cancel = swipes.get()
            gesture(activity, false) { epoch.longValue++ }
            gesture(activity, false) { queueEpoch.longValue++ }
            gesture(activity, false) { available.value = false }
            runOnMainSync { available.value = true }
            waitForIdleSync()
            val stale = swipes.get() - cancel
            check(presses.get() == 0 && closes.get() == 0) { "Swipe caused a tap or close" }
            val before = haptics.get()
            gesture(activity, false)
            val accepted = swipes.get() - stale - cancel
            val response = haptics.get() - before
            checkButtons()
            gesture(activity, true, vertical = true)
            val closeCancel = closes.get()
            gesture(activity, false, vertical = true)
            val closed = closes.get() - closeCancel
            val summary = "cancel=$cancel stale=$stale accepted=$accepted haptic=$before+$response close=$closeCancel+$closed"
            sendStatus(1, Bundle().apply { putString("stream", "$summary\n") })
            val monitor = addMonitor(SonarActivity::class.java.name, null, false)
            try {
                runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                val rotated = monitor.waitForActivityWithTimeout(8000) as? SonarActivity ?: activity
                mount(rotated)
                check(rotated.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                sendStatus(1, Bundle().apply { putString("stream", "LANDSCAPE\n") })
                SystemClock.sleep(4000)
                checkButtons()
            } finally {
                removeMonitor(monitor)
            }
            check(closeCancel == 0 && closed == 1 && swipes.get() == 1) { summary }
            check(cancel == 0 && stale == 0 && accepted == 1 && before == 0 && response == 1) { summary }
            "$summary buttons=10 talkBack=$talkBack"
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", result.fold({ "PASS $it" }, { "FAIL ${it.message} ${it.stackTrace.firstOrNull()}" }))
        })
    }
}
