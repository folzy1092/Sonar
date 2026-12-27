package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.HttpStatus
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.cancellation.CancellationException

/** В истории загрузок остаются только этап и числовой код. Адреса и ответы сервиса сюда не попадают. */
internal enum class DownloadPhase {
    Source, Manifest, Segment, File, Write, Index;

    fun title() = when (this) {
        Source -> t("Не удалось получить адрес трека")
        Manifest -> t("Не удалось загрузить список фрагментов")
        Segment -> t("Не удалось загрузить фрагмент")
        File -> t("Не удалось скачать файл")
        Write -> t("Не удалось сохранить файл")
        Index -> t("Не удалось обновить список загрузок")
    }
}

internal class DownloadIssue(val phase: DownloadPhase, cause: Exception) : IOException(phase.name, cause)

internal inline fun <T> during(phase: DownloadPhase, action: () -> T): T = try {
    action()
} catch (error: CancellationException) {
    throw error
} catch (error: DownloadIssue) {
    throw error
} catch (error: Exception) {
    throw DownloadIssue(phase, error)
}

internal fun Exception.mayRefreshDownload(): Boolean {
    val problem = if (this is DownloadIssue) cause else this
    return problem is SocketTimeoutException || problem is HttpStatus && when (problem.code) {
        408, 500, 502, 503, 504 -> true
        else -> false
    }
}

internal fun Exception.downloadReason(): String {
    val error = this as? DownloadIssue ?: return DownloadPhase.Write.title()
    val status = (error.cause as? HttpStatus)?.code
    val title = error.phase.title()
    return if (status == null) title else "$title · HTTP $status"
}
