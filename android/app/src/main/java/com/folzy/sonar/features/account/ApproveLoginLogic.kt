package com.folzy.sonar.features.account

import com.folzy.sonar.core.account.AuthLinkInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Окно «Авторизация в аккаунт» без Compose — порт состояния `ApproveLoginSheet` iPhone (BOT.md §3, «Окно подтверждения»):
// кто-то открыл быструю ссылку — бот или новое устройство просит доступ. «Разрешить» первые 3 секунды неактивна. Экран —
// `ApproveLoginSheet.kt`. **Правило «3 секунды до «Разрешить»» и текст предупреждения — общие с iPhone
// (`ios/Sonar/Features/Account/ApproveLoginSheet.swift`) и ПК: менять везде сразу.**

/** Что показать в окне подтверждения. [shownAt] — когда пришли сведения о запросе (мс), с него идут 3 секунды. */
data class ApproveView(
    val info: AuthLinkInfo?,
    val shownAt: Long,
    val now: Long,
    val busy: Boolean,
) {
    /** Ссылка истекла по часам сервера; пока сведений нет — нет. */
    val expired: Boolean get() = info != null && info.expiresAt < now

    /** Сколько миллисекунд ещё «Разрешить» неактивна. */
    val waitMs: Long get() = maxOf(0L, ApproveLoginLogic.DELAY_MS - (now - shownAt))

    /** «Разрешить» нажимается: сведения есть, 3 секунды прошли, ссылка жива, ответ не отправляется. */
    val canAllow: Boolean get() = info != null && waitMs == 0L && !expired && !busy

    /** «Отклонить» доступна всегда, кроме отправки: без сведений или с истёкшей ссылкой она просто закрывает окно (без запроса). */
    val canReject: Boolean get() = !busy

    /** «Отклонить» закрывает окно без запроса к серверу: сведений нет (ошибка загрузки) или ссылка уже истекла. */
    val rejectJustCloses: Boolean get() = info == null || expired

    /** Идёт отсчёт — на кнопке цифра. */
    val counting: Boolean get() = info != null && !expired && waitMs > 0L

    /** Сколько секунд показать на кнопке (вверх: 3 → 2 → 1). */
    val secondsLeft: Int get() = ((waitMs + MS_PER_SECOND - 1) / MS_PER_SECOND).toInt()

    private companion object {
        const val MS_PER_SECOND = 1_000L
    }
}

object ApproveLoginLogic {
    /** Сколько секунд «Разрешить» неактивна (`ApproveLoginSheet.delay` на iPhone), в миллисекундах. */
    const val DELAY_MS = 3_000L

    /** Код быстрой ссылки (`secrets.token_urlsafe` сервера): буквы, цифры, `_` и `-` — иначе в адрес запроса его не кладём. */
    private val CODE = Regex("[A-Za-z0-9_-]{1,128}")

    /**
     * `sonar://auth/<code>` → код. Другая схема, другой раздел или кривой код — null (как `DeepLink.init` iPhone, плюс
     * проверка кода: он идёт в путь запроса `auth/link/<code>`). Хвост пути обрезается по краям, как `handleAuthLink`.
     */
    fun codeFromLink(scheme: String?, host: String?, path: String?): String? {
        if (!"sonar".equals(scheme, ignoreCase = true) || !"auth".equals(host, ignoreCase = true)) return null
        val code = path.orEmpty().trim('/', ' ')
        return code.takeIf { CODE.matches(it) }
    }

    /** «13:15» — время запроса на языке интерфейса. */
    fun clock(ms: Long, locale: Locale): String = SimpleDateFormat("HH:mm", locale).format(Date(ms))

    /** Подпись под именем: «Ссылка истекла» либо «Запрос в 13:15 · ещё 4:12». Ключи словаря и параметры — для `t`. */
    fun statusLine(view: ApproveView, locale: Locale, translate: Translate): String {
        val info = view.info ?: return ""
        if (view.expired) return translate("Ссылка истекла", emptyMap())
        return translate(
            "Запрос в {time} · ещё {left}",
            mapOf("time" to clock(info.createdAt, locale), "left" to AuthGateText.remaining(info.expiresAt, view.now)),
        )
    }

    /** Надпись на «Разрешить»: во время отсчёта — «Разрешить · 3». */
    fun allowTitle(view: ApproveView, translate: Translate): String =
        if (view.counting) translate("Разрешить · {n}", mapOf("n" to "${view.secondsLeft}")) else translate("Разрешить", emptyMap())
}
