package com.folzy.sonar.features.settings

import java.util.Locale

/** Directory order is shared with ProfileView on iPhone. The enum names are stable navigation IDs. */
enum class SettingsEntry(val group: String, val title: String, vararg val terms: String) {
    Stats("Аккаунт", "Статистика"),
    Security("Аккаунт", "Безопасность", "Пароль", "Устройства", "Telegram"),
    Privacy("Аккаунт", "Приватность", "Скрывать прослушивание", "Кто может добавить в друзья", "В сети", "Устройство", "Кто может кинуть трек в очередь", "Друзья", "Плейлисты", "Любимые", "Что играет сейчас", "Статистика", "Кто может писать мне", "Кто может звать в комнату", "Кто видит мою комнату", "Помогать улучшать Sonar Mix и сведение", "Статистика запусков и сбоев"),
    Subscription("Аккаунт", "Подписка"),
    Look("Интерфейс", "Вид", "Тема", "Цвет", "Сила темы под обложку", "Подкраска", "Стиль", "Фон", "Затемнение", "Размытие", "Скругление", "Анимации", "Плотность списка", "Крупный шрифт и плотная сетка", "Значок приложения", "Стекло", "Прозрачность", "Непрозрачность", "Тип стекла", "Без размытия"),
    Tabs("Интерфейс", "Вкладки", "Стиль вкладок", "Подстраивать вкладки", "Сворачивать при прокрутке"),
    Audio("Плеер", "Аудио", "Звук", "Эквалайзер", "Наушники", "AutoEQ", "Качество звука", "Качество YouTube Music", "Модель наушников", "Резервный сервис", "Порядок резервных сервисов", "SoundCloud в качестве Яндекса", "Переход между треками", "Сведение", "Кроссфейд", "Бесшовное воспроизведение", "При прерывании"),
    PlayerView("Плеер", "Вид плеера", "Стиль плеера", "Фон плеера", "Выравнивание названия", "Ползунок", "Кнопка «играть»", "Аватарки артистов", "Настоящий артист у перезаливов", "Матовый", "Стекло", "Непрозрачность", "Волна на полосе перемотки", "Таймер сна в плеере"),
    Queue("Плеер", "Очередь", "При запуске", "Волна без сети", "Предпросмотр следующего", "Почему этот трек", "Вид очереди", "Добавлять следующие", "Авто похожие"),
    Taste("Плеер", "Вкус"),
    Mini("Плеер", "Мини-плеер", "Индикаторы прогресса", "Фон", "Форма обложки", "Скругление границ", "Линия внизу", "Заливка фона", "Кольцо на обложке", "Тихий", "Капсула", "Лента", "Обложка"),
    Gestures("Плеер", "Жесты", "Обложка плеера", "Играть или приостановить нажатием на обложку", "Двойной тап", "Тройной тап", "Мини-плеер", "Свайп влево", "Свайп вправо"),
    SoundCloud("Сервисы", "SoundCloud"),
    Yandex("Сервисы", "Яндекс Музыка"),
    Youtube("Сервисы", "YouTube Music"),
    Spotify("Сервисы", "Spotify"),
    ApiKey("Интеграции", "Ключ API"),
    Community("Сообщество", "Сообщество", "Эквалайзер сообщества"),
    General("Система", "Общее", "Платформа", "Добавление", "Язык интерфейса", "Тактильный отклик", "Синхронизация", "Офлайн-режим", "Предлагать офлайн-режим", "Проверить подключение", "Новинки исполнителей", "Уведомления", "Сообщения в Telegram, когда Sonar закрыт", "Реакции друзей на твой трек", "Профиль настроек", "Отправить журнал"),
    Updates("Система", "Обновления", "Проверять автоматически", "Получать проверенные бета-версии", "Что нового"),
    Storage("Система", "Хранилище", "Скачанные треки", "Только по Wi‑Fi", "Скачивать Любимые", "Лимит для Любимых", "Удалить все скачанные", "Временный кэш", "Обложки", "Размер кэша обложек", "Кеширование треков", "Размер кэша треков", "Очистка кеша");

    companion object {
        val groups = entries.groupBy { it.group }
        fun matchTitle(pane: SettingsEntry, query: String, translate: (String) -> String) =
            search(query, translate, Int.MAX_VALUE).firstOrNull { it.pane == pane }?.label ?: pane.title

        fun find(query: String, translate: (String) -> String) =
            search(query, translate, Int.MAX_VALUE).map { it.pane }.distinct()

        internal fun search(query: String, translate: (String) -> String, limit: Int = 12): List<SettingHit> {
            val tokens = searchWords(query)
            if (tokens.isEmpty()) return emptyList()
            return entries.flatMap { pane ->
                val base = listOf(pane.title) + pane.terms
                val rows = base.map { it to "" } + base.flatMap { parent ->
                    options[parent].orEmpty().map { it to parent }
                } + when (pane) {
                    Gestures -> listOf("Мини-плеер", "Медиатека", "Очередь").flatMap { context ->
                        listOf("Свайп влево" to context, "Свайп вправо" to context)
                    }
                    Security -> listOf("Изменить профиль", "Аватар", "Отображаемое имя", "Имя пользователя",
                        "Цвет профиля", "Копировать ссылку на профиль", "Выйти из аккаунта").map { it to "Профиль" }
                    else -> emptyList()
                }
                rows.mapNotNull { (label, context) ->
                    val title = normalized(translate(label))
                    val original = normalized(label)
                    val aliases = synonyms[label].orEmpty()
                    val path = normalized(listOf(pane.group, if (context == "Профиль") "" else pane.title, context)
                        .joinToString(" ") { it + " " + translate(it) })
                    var score = if (title == normalized(query.trim())) 8 else 0
                    for (word in tokens) {
                        score += when {
                            title.startsWith(word) || " $word" in title -> 6
                            word in title || word in title.replace(" ", "") -> 4
                            word in original || word in original.replace(" ", "") -> 3
                            word in aliases -> 2
                            word in path -> 1
                            else -> return@mapNotNull null
                        }
                    }
                    if (score == tokens.size) null else SettingHit(pane, label, score, context)
                }
            }.sortedByDescending { it.score }.take(limit)
        }
    }
}

// Названия вариантов проходят через тот же перевод, что и подписи на экране.
private val options = mapOf(
    "Тема" to listOf("Тёмная", "Светлая", "Как в системе"),
    "Цвет" to listOf("Под трек", "Neutral", "AMOLED"),
    "Стиль" to listOf("Классика", "Sonar", "Эхо", "Сигнал", "Грань", "Тактиль", "Монолит", "Сохранить как свой стиль"),
    "Подкраска" to listOf("Спокойно", "Весь интерфейс", "Два цвета"),
    "Сила темы под обложку" to listOf("Слабо", "Средне", "Сильно"),
    "Тип стекла" to listOf("Баланс", "Ультра"),
    "Скругление" to listOf("Без скругления", "Мягкое", "Среднее", "Круглое"),
    "Стиль вкладок" to listOf("Стандартный", "Скруглённый", "Плавающий", "Компактный"),
    "Стиль плеера" to listOf("Обычный", "Пластинка", "Большой"),
    "Фон плеера" to listOf("Без фона", "Размытая обложка", "Цвет обложки"),
    "Ползунок" to listOf("Обычный", "Тонкий", "Плавный", "Волнистый", "Волновой"),
    "Выравнивание названия" to listOf("Слева", "По центру", "Справа"),
    "Кнопка «играть»" to listOf("Круг", "Квадрат", "Без фона"),
    "Форма обложки" to listOf("Круг", "Скруглённый", "Скрыть"),
    "При прерывании" to listOf("Вернуть плавно", "Оставить на паузе", "Вернуть сразу"),
    "Платформа" to listOf("Любой сервис", "SoundCloud", "Яндекс"),
    "Добавление" to listOf("В начало", "В конец"),
)

private val synonyms = mapOf(
    "Отображаемое имя" to "имя name", "Имя пользователя" to "username ник логин @",
    "Изменить профиль" to "профиль profile", "Выйти из аккаунта" to "выход logout",
    "Резервный сервис" to "замена недоступен отрывок fallback", "Добавление" to "плейлист в начало конец",
    "Профиль настроек" to "импорт экспорт файл перенос настроек import export",
    "Подписка" to "sonar deep premium тариф оплата", "Аудио" to "звук sound audio",
    "Тема" to "темная светлая системная dark light", "Цвет" to "акцент amoled neutral crimson nord sky mint violet blossom sakura terminal aqua sunset slate под трек",
    "Стиль" to "классика эхо сигнал грань тактиль монолит sonar", "Фон" to "фон картинка обои фото background",
    "Анимации" to "движение motion animation", "Значок приложения" to "иконка icon",
    "Эквалайзер" to "eq басы частоты", "Сведение" to "blend переход dj", "Кроссфейд" to "затухание crossfade",
    "Качество звука" to "яндекс flac 320 битрейт", "Вкус" to "артисты чаще реже",
    "Эквалайзер сообщества" to "пресеты", "Яндекс Музыка" to "yandex",
    "Только по Wi‑Fi" to "wifi сотовая сеть", "Язык интерфейса" to "language",
    "Тактильный отклик" to "вибрация haptic", "Что нового" to "история версий changelog",
    "Двойной тап" to "двойное нажатие лайк", "Тройной тап" to "тройное нажатие лайк",
    "Фон плеера" to "размытая обложка без фона цвет обложки", "Ползунок" to "тонкий плавный волнистый волновой",
    "Кнопка «играть»" to "круг квадрат без фона play", "Стиль плеера" to "пластинка обычный большой vinyl", "Выравнивание названия" to "слева по центру справа",
)

private fun normalized(s: String) = s.lowercase(Locale.ROOT).replace('ё', 'е')
    .map { if (it.isWhitespace() || it in "-‐‑‒–—−") ' ' else it }.joinToString("")

internal fun searchWords(s: String) = normalized(s).split(' ').filter(String::isNotBlank).distinct()

internal fun highlightRanges(label: String, query: String): List<IntRange> {
    val title = normalized(label)
    return searchWords(query).flatMap { word ->
        generateSequence(title.indexOf(word)) { title.indexOf(word, it + word.length) }
            .takeWhile { it >= 0 }.map { it until it + word.length }.toList()
    }
}

internal data class SettingHit(val pane: SettingsEntry, val label: String, val score: Int, val context: String = "") {
    // Индекс только у стабильных секций SettingsDetail, внешние страницы управляют прокруткой сами.
    val profile get() = context == "Профиль"
    val needsAccount get() = profile || label == "Синхронизация" ||
        label == "Сообщения в Telegram, когда Sonar закрыт" || label == "Реакции друзей на твой трек"
    private val target get() = context.ifEmpty { label }
    val section: Int get() = when (pane) {
        SettingsEntry.Look -> when (target) {
            "Цвет", "Сила темы под обложку", "Подкраска" -> 1
            "Стиль" -> 2
            "Фон", "Затемнение", "Размытие" -> 3
            "Прозрачность", "Тип стекла", "Стекло", "Непрозрачность", "Без размытия" -> 4
            "Плотность списка", "Скругление" -> 5
            "Анимации", "Крупный шрифт и плотная сетка" -> 6
            else -> 0
        }
        SettingsEntry.PlayerView -> when (target) {
            "Стиль плеера", "Фон плеера" -> 1
            "Матовый", "Стекло", "Непрозрачность" -> 2
            "Выравнивание названия" -> 3
            "Ползунок", "Волна на полосе перемотки" -> 4
            "Кнопка «играть»" -> 5
            "Аватарки артистов", "Настоящий артист у перезаливов", "Таймер сна в плеере" -> 6
            else -> 0
        }
        SettingsEntry.Audio -> when (target) {
            "Бесшовное воспроизведение", "При прерывании" -> 4
            "Резервный сервис", "Порядок резервных сервисов", "SoundCloud в качестве Яндекса" -> 1
            "Переход между треками", "Сведение", "Кроссфейд" -> 2
            "Эквалайзер", "Наушники", "Модель наушников", "AutoEQ", "Звук" -> 3
            else -> 0
        }
        SettingsEntry.General -> when (target) {
            "Язык интерфейса" -> 1
            "Платформа" -> 2
            "Добавление" -> 3
            "Тактильный отклик" -> 4
            "Новинки исполнителей", "Уведомления", "Сообщения в Telegram, когда Sonar закрыт", "Реакции друзей на твой трек" -> 5
            "Профиль настроек" -> 6
            "Синхронизация" -> 7
            "Отправить журнал" -> 8
            else -> 0
        }
        SettingsEntry.Tabs -> if (label == "Сворачивать при прокрутке") 1 else 0
        SettingsEntry.Queue -> when (label) {
            "Вид очереди" -> 1
            "Предпросмотр следующего" -> 2
            "Добавлять следующие" -> 3
            "Волна без сети" -> 4
            "Почему этот трек" -> 5
            "Авто похожие" -> 6
            else -> 0
        }
        SettingsEntry.Privacy -> when (label) {
            "Кто может добавить в друзья", "В сети", "Устройство", "Кто может кинуть трек в очередь" -> 1
            "Плейлисты", "Любимые", "Статистика", "Что играет сейчас", "Друзья" -> 2
            "Кто может писать мне", "Кто может звать в комнату", "Кто видит мою комнату" -> 3
            "Помогать улучшать Sonar Mix и сведение", "Статистика запусков и сбоев" -> 4
            else -> 0
        }
        SettingsEntry.Storage -> when (label) {
            pane.title, "Временный кэш" -> 0
            "Обложки", "Размер кэша обложек" -> 2
            "Кеширование треков", "Размер кэша треков", "Очистка кеша" -> 3
            else -> 1
        }
        SettingsEntry.Updates -> when (label) {
            "Проверять автоматически" -> 2
            "Получать проверенные бета-версии" -> 3
            "Что нового" -> 4
            else -> 0
        }
        SettingsEntry.Gestures -> when (context.ifEmpty { label }) {
            "Играть или приостановить нажатием на обложку" -> 3
            "Медиатека" -> 4
            "Очередь" -> 5
            "Мини-плеер" -> 1
            "Двойной тап", "Тройной тап", "Обложка плеера" -> 2
            else -> 0
        }
        else -> 0
    }
}
