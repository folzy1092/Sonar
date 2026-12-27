package com.folzy.sonar.features.settings

import java.util.Locale

/** Directory order is shared with ProfileView on iPhone. The enum names are stable navigation IDs. */
enum class SettingsEntry(val group: String, val title: String, vararg val terms: String) {
    Stats("Аккаунт", "Статистика"),
    Security("Аккаунт", "Безопасность", "Пароль", "Устройства", "Telegram"),
    Privacy("Аккаунт", "Приватность"),
    Subscription("Аккаунт", "Подписка", "Sonar Deep"),
    Look("Интерфейс", "Вид", "Плотность списка", "Крупный шрифт и плотная сетка", "Значок приложения", "Стекло", "Прозрачность", "Непрозрачность", "Тип стекла", "Без размытия"),
    Tabs("Интерфейс", "Вкладки", "Сворачивать при прокрутке"),
    Audio("Плеер", "Аудио", "Звук", "Эквалайзер", "Наушники", "AutoEQ", "Качество звука", "Качество YouTube Music", "Переход между треками", "Сведение", "Кроссфейд", "EQ", "Blend"),
    PlayerView("Плеер", "Вид плеера", "Матовый", "Стекло", "Непрозрачность", "Волна на полосе перемотки", "Таймер сна в плеере"),
    Queue("Плеер", "Очередь", "При запуске", "Волна без сети", "Предпросмотр следующего", "Почему этот трек", "Вид очереди", "Добавлять следующие"),
    Taste("Плеер", "Вкус"),
    Mini("Плеер", "Мини-плеер", "Линия внизу"),
    Gestures("Плеер", "Жесты", "Обложка", "Свайп влево", "Свайп вправо"),
    SoundCloud("Сервисы", "SoundCloud"),
    Yandex("Сервисы", "Яндекс Музыка", "Yandex"),
    Youtube("Сервисы", "YouTube Music"),
    Spotify("Сервисы", "Spotify"),
    ApiKey("Интеграции", "Ключ API"),
    Community("Сообщество", "Сообщество", "Эквалайзер сообщества", "Пресеты"),
    General("Система", "Общее", "Язык интерфейса", "Тактильный отклик", "Синхронизация", "Офлайн-режим", "Уведомления", "Профиль настроек", "Отправить журнал"),
    Updates("Система", "Обновления"),
    Storage("Система", "Хранилище", "Скачанные");

    companion object {
        val groups = entries.groupBy { it.group }
        private fun normalized(s: String) = s.lowercase(Locale.ROOT).replace('ё', 'е')
        /** Search translated and original words, restricted to controls that actually exist. */
        fun matchTitle(pane: SettingsEntry, query: String, translate: (String) -> String): String {
            val term = normalized(query.trim())
            return (listOf(pane.title) + pane.terms).firstOrNull {
                term in normalized(it) || term in normalized(translate(it))
            } ?: pane.title
        }
        fun find(query: String, translate: (String) -> String): List<SettingsEntry> {
            val words = normalized(query).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return emptyList()
            return entries.mapNotNull { pane ->
                val labels = listOf(pane.title, pane.group) + pane.terms
                val haystack = normalized(labels.joinToString(" ") { it + " " + translate(it) })
                if (!words.all { it in haystack }) return@mapNotNull null
                val title = normalized(translate(pane.title))
                pane to words.count { it in title }
            }.sortedByDescending { it.second }.map { it.first }
        }
    }
}
