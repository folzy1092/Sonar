package com.folzy.sonar.core.providers

/** Проверяем только форму ввода. Проверку самого аккаунта по-прежнему делает SoundCloud. */
internal object SoundCloudManualInput {
    const val MIN_CLIENT_ID = 20 // существующий порог MusicCore; формат проверит провайдер
    const val MISSING_ID = "Для ручного подключения введи client_id в первое поле."
    const val INVALID_ID = "client_id SoundCloud — строка из 32 символов"
    const val INVALID_TOKEN = "Вставь только значение OAuth-токена без пробелов."

    fun error(clientId: String, token: String): String? {
        val id = clientId.trim()
        return when {
            id.isEmpty() -> MISSING_ID
            id.length < MIN_CLIENT_ID || !printable(id) -> INVALID_ID
            !printable(token.trim()) -> INVALID_TOKEN
            else -> null
        }
    }

    private fun printable(value: String) = value.all { it in '!'..'~' }
}
