package com.folzy.sonar.core.onboarding

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

// Ядро первого запуска (docs/ONBOARDING.md §2–4): кому что показывать, порядок подсказок, ключи настроек.
// Чистая логика, без Android и стора. Правила менять в обоих местах (+ onboarding.fixture.json): ПК —
// `windows/src/lib/onboarding-core.ts`, iPhone — `ios/Sonar/Core/Onboarding/OnboardingCore.swift`; все три теста гоняют один и
// тот же `windows/src/lib/onboarding.fixture.json`.
// Тексты подсказок здесь не хранятся — только id и порядок (тексты — `windows/src/i18n/*/onboarding.ts`).
object OnboardingCore {
    /** Поток пройден или пропущен на этом устройстве. Локальный ключ, не синкается (`SyncPolicy.localPrefixes`). */
    const val DONE_KEY = "onboarding.done"

    /** Какие подсказки уже показаны (JSON-список id). Локальный ключ, не синкается. */
    const val TIPS_KEY = "onboarding.tips"

    /** Подсказки шага 3 в фиксированном порядке (≤ 6). */
    val tipIds: List<String> = listOf("search", "mix", "library", "player", "settings", "sync")

    enum class Step(val raw: String) {
        Account("account"),
        Service("service"),
        TipsOffer("tipsOffer"),
        Tips("tips"),

        /** Ничего не показывать. В фикстуре — `"none"`. */
        Hidden("none"),
        ;

        companion object {
            fun fromRaw(raw: String): Step? = entries.firstOrNull { it.raw == raw }
        }
    }

    data class StartInput(
        /** Человек вошёл в аккаунт Sonar. */
        val signedIn: Boolean,
        /** Сервер ответил на запуске. Нет — поток начнётся при следующем запуске. */
        val serverReachable: Boolean,
        /** Аккаунт только что зарегистрирован в этом потоке. */
        val isNewAccount: Boolean,
        /** Сколько сервисов подключено: локально или по `GET /services/credentials`. */
        val connectedServices: Int,
        /** Значение `onboarding.done`. */
        val done: Boolean,
        /** Включён офлайн-режим: вход и подключение сервисов недоступны, поток начнётся после выхода из него. */
        val offline: Boolean,
    )

    /** С какого шага начинать (§3). [Step.Hidden] — ничего не показывать. */
    fun startStep(input: StartInput): Step {
        if (input.offline) return Step.Hidden
        if (!input.signedIn) return if (input.serverReachable) Step.Account else Step.Hidden
        // пройдено на устройстве — только для старого аккаунта; новый аккаунт получает весь поток (§3)
        if (input.done && !input.isNewAccount) return Step.Hidden
        if (input.connectedServices < 1) return Step.Service
        return if (input.isNewAccount) Step.Tips else Step.TipsOffer
    }

    /** Шаг 2: «Дальше» появляется, когда подключён хотя бы один сервис. */
    fun canContinueFromService(connected: Int): Boolean = connected >= 1

    /** Следующая не показанная подсказка, чей элемент сейчас на экране. Невидимые пропускаются; нет — `null`. */
    fun nextTip(seen: List<String>, visible: (String) -> Boolean): String? {
        val shown = seen.toSet()
        return tipIds.firstOrNull { it !in shown && visible(it) }
    }

    /** Новый список показанных подсказок: без дублей, исходный не меняется. */
    fun markSeen(seen: List<String>, id: String): List<String> = if (id in seen) seen else seen + id

    /** «Пропустить»: значение для [DONE_KEY]. */
    fun skipAll(): Boolean = true

    /** Разбор сохранённого `onboarding.tips`: мусор — пустой список, неизвестные id и дубли отбрасываются. */
    fun parseSeenTips(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptyList()
        val result = mutableListOf<String>()
        for (item in parsed) {
            val primitive = item as? JsonPrimitive ?: continue
            if (!primitive.isString) continue
            val id = primitive.content
            if (id in tipIds && id !in result) result += id
        }
        return result
    }

    /** Список показанных подсказок для записи в [TIPS_KEY]: JSON-массив строк. */
    fun encodeSeenTips(seen: List<String>): String =
        JsonArray(seen.map { JsonPrimitive(it) }).toString()
}
