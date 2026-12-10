package com.folzy.sonar.core.providers

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

// Файлы YouTube Music с `*.googlevideo.com` — порт `ios/Sonar/Core/Providers/GVideo.swift` (на ПК —
// `windows/src-tauri/src/gvideo.rs`). **Менять во всех местах: iOS, Windows, Android.** CDN отдаёт быстро только запросы с
// ограниченным диапазоном (`Range: bytes=a-b`); запрос без конца или без Range режется до ~35 КБ/с и обрывается. Поэтому
// «Скачать» берёт файл кусками по 8 МБ (куски — `spans`, `rangeHeader`; на Android — `HttpDownloadFetcher`).
// Плееру куски не нужны, но ExoPlayer первый запрос шлёт без `Range` (позиция 0, длина неизвестна) — для googlevideo
// `rangeClient` добавляет `Range: bytes=0-` (быстрый ответ 206 проверен живым запросом).

object GVideo {
    /** Размер одного запроса к CDN. */
    const val CHUNK: Long = 8L * 1024 * 1024

    private const val HOST_SUFFIX = ".googlevideo.com"
    private const val RANGE = "Range"

    fun isGVideo(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.host.endsWith(HOST_SUFFIX)
    }

    /** Размер файла из параметра `clen` ссылки; нет или не число — null. */
    fun contentLength(url: String): Long? {
        val raw = url.toHttpUrlOrNull()?.queryParameter("clen") ?: return null
        return raw.toLongOrNull()?.takeIf { it > 0 }
    }

    /** Файл `total` байт кусками не больше `chunk`: `[0…c-1, c…2c-1, …, …total-1]`. */
    fun spans(total: Long, chunk: Long = CHUNK): List<LongRange> {
        if (total <= 0) return emptyList()
        val step = maxOf(chunk, 1L)
        return generateSequence(0L) { it + step }
            .takeWhile { it < total }
            .map { start -> start..minOf(start + step - 1, total - 1) }
            .toList()
    }

    /** Заголовок `Range` для куска. */
    fun rangeHeader(span: LongRange): String = "bytes=${span.first}-${span.last}"

    /** Сколько байт в куске. */
    fun length(span: LongRange): Long = span.last - span.first + 1

    /** Запрос к googlevideo без `Range` получает `Range: bytes=0-`; остальным не мешаем. */
    internal object RangeInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (request.header(RANGE) != null || !isGVideo(request.url.toString())) return chain.proceed(request)
            return chain.proceed(request.newBuilder().header(RANGE, "bytes=0-").build())
        }
    }

    /** Клиент для плеера: общий `Http.client` (сторож офлайна остаётся первым) плюс [RangeInterceptor]. */
    fun rangeClient(base: OkHttpClient): OkHttpClient = base.newBuilder().addInterceptor(RangeInterceptor).build()
}
