package com.folzy.sonar.core.importer

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import com.folzy.sonar.core.account.AccountAPI
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.widget.SonarWidget
import com.folzy.sonar.features.widget.SonarWidgetReceiver
import com.folzy.sonar.features.widget.WidgetLaunch
import com.folzy.sonar.features.widget.WidgetView
import com.folzy.sonar.features.widget.ToggleAction
import com.folzy.sonar.features.widget.widgetActionKey
import com.folzy.sonar.features.widget.widgetGenerationKey
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Только офлайн-гость Studio. Виджет привязывается к временному хосту, не к домашнему экрану.
 * Перед запуском на изолированном AVD дать пакету право appwidget grantbind и затем отозвать. */
internal suspend fun checkWidgetHost(activity: Activity): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    suspend fun until(test: () -> Boolean) = withTimeout(20_000) {
        while (!test()) delay(100)
    }
    until { state.value.fromSnapshot && state.value.current != null }
    val before = state.value
    check(SonarApp.offline.isOn && SonarApp.account.user == null && !before.isPlaying)
    check(before.queue.isNotEmpty() && before.queue.all { it.ref.matches(Regex("sc:(studio|set)[0-9]+")) })
    val title = checkNotNull(before.current).title
    val manager = AppWidgetManager.getInstance(activity)
    val host = AppWidgetHost(activity, 0x53544F)
    val provider = ComponentName(activity, SonarWidgetReceiver::class.java)
    val id = host.allocateAppWidgetId()
    val options = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 328)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 328)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 160)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 160)
        putInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY, 1)
    }
    try {
        check(manager.bindAppWidgetIdIfAllowed(id, provider, options))
        host.startListening()
        val root = host.createView(activity, id, checkNotNull(manager.getAppWidgetInfo(id)))
        activity.addContentView(root, FrameLayout.LayoutParams(-1, (160 * activity.resources.displayMetrics.density).toInt()))
        fun find(node: View, label: String): View? {
            if (node.visibility != View.VISIBLE) return null
            if ((node as? TextView)?.text?.toString() == label || node.contentDescription?.toString() == label) return node
            if (node is ViewGroup) for (i in 0 until node.childCount) find(node.getChildAt(i), label)?.let { return it }
            return null
        }
        fun click(label: String) {
            val node = checkNotNull(find(root, label))
            val button = generateSequence(node) { it.parent as? View }.first { it.isClickable }
            check(button.performClick())
        }
        SonarWidget().updateAll(activity)
        until { find(root, title) != null && find(root, t("Продолжить")) != null }
        until {
            WidgetView.launchButtons.all { target ->
                val label = find(root, t(target.titleKey))
                label != null && label.getGlobalVisibleRect(Rect())
            }
        }
        click(t("Продолжить"))
        until { state.value.isPlaying && find(root, t("Пауза")) != null }
        delay(900)
        val route = SoundPrefs.of(activity).profiles.state.value.output != null
        click(t("Пауза"))
        until { !state.value.isPlaying && find(root, t("Продолжить")) != null }
        // Синтетическая сессия с реальным событием выхода. Не трогаем аккаунт приложения.
        // Очередь специально оставляем старой: команда должна перестать действовать ещё до её очистки.
        val old = WidgetLaunch.generation(activity).value
        val action = WidgetView.from(state.value).actionKey
        val stale = actionParametersOf(widgetGenerationKey to old, widgetActionKey to action)
        val glanceId = GlanceAppWidgetManager(activity).getGlanceIdBy(id)
        val vault = SessionVault(InMemorySecretStore())
        val user = AccountUser("studio", "studio", "studio", "Studio")
        vault.save("studio-fixture", user, AccountUser.serializer())
        val account = AccountStore(vault, AccountAPI(ApiClient(vault, baseUrl = { null })),
            device = { error("сеть отключена") }, enabled = { false },
            onSessionBoundary = { WidgetLaunch.invalidate(activity) })
        check(account.user?.id == user.id)
        val epoch = account.ownerGeneration.value
        account.signedOut()
        check(account.user == null && account.ownerGeneration.value != epoch)
        check(old != WidgetLaunch.generation(activity).value)
        check(WidgetView.from(state.value).actionKey == action)
        ToggleAction().onAction(activity, glanceId, stale)
        delay(700)
        check(!state.value.isPlaying && state.value.current == before.current)
        until { find(root, title) == null && find(root, "Sonar") != null }
        check(find(root, t("Продолжить")) == null && state.value.current == before.current)
        "widget bound three-actions local-play pause synthetic-sign-out stale-ignored cleared route=$route"
    } finally {
        if (state.value.isPlaying) PlaybackCommands.toggle()
        host.stopListening()
        host.deleteAppWidgetId(id)
        host.deleteHost()
    }
}
