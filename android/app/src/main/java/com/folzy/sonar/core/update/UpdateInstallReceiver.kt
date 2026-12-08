package com.folzy.sonar.core.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.SonarApp

// Ответ системного установщика на сессию из `PackageSessionInstaller` (не exported, вызывается только PendingIntent'ом
// нашей сессии). Нужно подтверждение — пробуем открыть системное окно; из фона Android 10+ его глушит, поэтому окно ещё
// и запоминается в стадии `AwaitingUser`: экран «Обновление» откроет его, когда пользователь вернётся в приложение.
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
        runCatching { window.open(context) }
        val visible = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        installer.onConfirmationNeeded(window, appVisible = visible)
    }
}
