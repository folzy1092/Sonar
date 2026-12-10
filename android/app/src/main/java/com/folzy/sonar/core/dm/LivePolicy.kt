package com.folzy.sonar.core.dm

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Когда держать сокет `/api/live`, а когда опрашивать — чистые правила без сети и времени, чтобы их проверять тестами.
// Порт `DMStore.tick` с iPhone (`ios/Sonar/Core/DM/DMLive.swift`) плюс пауза переподключения из docs/API.md «Живые события»
// (4401 — с той же сессией не переподключаться; 4429, 1008, 1003 и обрывы — пауза растёт 2…60 с). **Менять в обоих местах.**

enum class LiveStep {
    /** Нельзя (офлайн, нет сессии): закрыть сокет и не опрашивать — «ни байта». */
    DISCONNECT,

    /** Сокет открыт — ничего не делать: мёртвое соединение ловит пинг сокета. */
    KEEP,

    /** Сокета нет, а пауза или отказ сессии не пускают открыть новый — только опрос. */
    POLL,

    /** Сокета нет: перечитать (опрос) и открыть сокет. */
    POLL_AND_CONNECT,
}

object LivePolicy {
    /** Опрос без сокета — раз в 15 с (как iPhone и ПК). */
    const val POLL_MS = 15_000L

    /** Сервер закрыл сокет: сессию отозвали или аккаунт заблокирован. */
    const val CLOSE_UNAUTHORIZED = 4401

    private const val BACKOFF_FIRST_MS = 2_000L
    private const val BACKOFF_MAX_MS = 60_000L
    private const val BACKOFF_MAX_SHIFT = 5

    fun step(
        shouldConnect: Boolean,
        socketOpen: Boolean,
        nowMs: Long,
        retryAtMs: Long,
        sessionRejected: Boolean,
    ): LiveStep = when {
        !shouldConnect -> LiveStep.DISCONNECT
        socketOpen -> LiveStep.KEEP
        sessionRejected || nowMs < retryAtMs -> LiveStep.POLL
        else -> LiveStep.POLL_AND_CONNECT
    }

    /** Пауза перед следующей попыткой после `failures` подряд неудач: 2, 4, 8, … до 60 с; ни одной — без паузы. */
    fun backoffMs(failures: Int): Long {
        if (failures <= 0) return 0
        val shift = minOf(failures - 1, BACKOFF_MAX_SHIFT)
        return minOf(BACKOFF_FIRST_MS shl shift, BACKOFF_MAX_MS)
    }

    /** Адрес сокета из базы API (`https://host/api` → `wss://host/api/live`); не http(s) или без хоста — `null`. */
    fun endpoint(base: String): String? {
        val url = base.toHttpUrlOrNull() ?: return null
        val live = url.newBuilder().addPathSegment("live").build().toString()
        return if (url.isHttps) "wss" + live.removePrefix("https") else "ws" + live.removePrefix("http")
    }
}
