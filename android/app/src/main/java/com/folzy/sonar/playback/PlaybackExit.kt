package com.folzy.sonar.playback

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock

/** Причина предыдущего завершения относится только к этому снимку и не даёт права на автозапуск. */
enum class PlaybackExit {
    LowMemory, UserRequested, UserOrUpdate, Other, Unknown;

    companion object {
        internal fun classify(api: Int, reason: Int, exitedAt: Long, savedAt: Long, startedAt: Long): PlaybackExit {
            if (api < 30 || savedAt <= 0L || exitedAt < savedAt || exitedAt >= startedAt) return Unknown
            return when (reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> LowMemory
                // До API 34 этим кодом также отмечали замену пакета. Не выдаём обновление за действие человека.
                ApplicationExitInfo.REASON_USER_REQUESTED -> if (api >= 34) UserRequested else UserOrUpdate
                // В том числе SIGKILL без подтверждения нехватки памяти и остановка профиля Android.
                else -> Other
            }
        }

        /** Вызывается на потоке чтения снимка. Не запрашиваем данные других приложений и содержимое трассировок. */
        internal fun previous(context: Context, savedAt: Long): PlaybackExit {
            if (Build.VERSION.SDK_INT < 30) return Unknown
            val startedAt = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
            if (savedAt >= startedAt) return Unknown
            val manager = context.getSystemService(ActivityManager::class.java) ?: return Unknown
            val last = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .firstOrNull { it.processName == context.applicationInfo.processName } ?: return Unknown
            return classify(Build.VERSION.SDK_INT, last.reason, last.timestamp, savedAt, startedAt)
        }
    }
}
