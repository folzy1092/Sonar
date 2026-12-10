package com.folzy.sonar.core.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.SonarApp

// Ответ системного установщика на сессию из `PackageSessionInstaller` (не exported, вызывается только PendingIntent'ом
// нашей сессии). Нужно подтверждение — `ApkInstaller.confirmationPlan` решает: на экране и в фоне Android 8–9 окно
// открываем сразу; из фона Android 10+ его глушит, поэтому окно только запоминается в стадии `AwaitingUser`, а экран
// «Обновление» откроет его, когда пользователь вернётся в приложение.
// Остальное — в стадию экрана «Обновление». Зеркала нет: iPhone ставит через InstallServer.

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val installer = (context.applicationContext as? SonarApp)?.apkInstaller ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val outcome = InstallOutcome.from(status)
        val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        if (outcome != InstallOutcome.PendingUserAction || confirm == null) {
            installer.onOutcome(outcome)
            return
        }
        val window = ConfirmWindow { host -> host.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        val visible = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        // `true` — открыть сейчас; первое окно в работе, окно в ожидании или фон Android 10+ — `false`
        if (installer.onConfirmationNeeded(window, appVisible = visible, sdk = Build.VERSION.SDK_INT)) runCatching { window.open(context) }
    }
}
