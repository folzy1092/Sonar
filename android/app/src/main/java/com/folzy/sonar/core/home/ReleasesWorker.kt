package com.folzy.sonar.core.home

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.folzy.sonar.core.i18n.I18n

/**
 * Фоновая проверка «Новинок исполнителей» (`ReleaseNotifier.schedule`): раз в 3 часа, когда есть сеть. На iPhone это
 * `BGAppRefreshTask` (`SonarApp` `.backgroundTask`). Выключатель и офлайн-режим проверяет сам `ReleaseNotifier`.
 */
class ReleasesWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // холодный процесс: язык ставит окно, а его нет — свои словари, иначе тексты уведомления выйдут по-русски (как `SonarWidget`)
        I18n.ensureInstalled(applicationContext.assets)
        ReleaseNotifier.attach(applicationContext)
        ReleaseNotifier.runInBackground()
        // сеть не ответила — следующая попытка всё равно через период, повтор с задержкой не нужен
        return Result.success()
    }
}
