package com.folzy.sonar.core.account

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import java.io.File
import kotlin.test.assertTrue
import org.junit.Test

/** Строки экрана «Подписка» и «Набора в дорогу» обязаны быть в словарях всех языков (ключ — русский текст). */
class DeepStringsTranslatedTest {
    private val keys = listOf(
        "Подписка", "Тариф", "Срок", "Подписка на {period}", "Итого", "Перейти к оплате", "1 год",
        "{n} месяц|{n} месяца|{n} месяцев",
        "без срока", "Ты разработчик Sonar: всё Sonar Deep открыто, лимитов нет. Тарифы ниже — для остальных.",
        "Музыка, лайки, плейлисты, синхронизация и скачивание треков: бесплатно.",
        "Оплата откроется на сайте Sonar. Подписка придёт на аккаунт, с которого ты её оформил.",
        "Место в подписке @{u}", "до {date}", "продлишь раньше, дни прибавятся", "Уйти с места", "Ты ушёл с места",
        "Места: занято {n} из {total}", "не действует: мест в тарифе меньше", "Забрать место у @{u}", "Место освобождено",
        "Пригласить в подписку", "Места можно отдать только друзьям. Добавь друзей в «Сообществе»",
        "У всех друзей уже есть Sonar Deep", "Здесь появятся друзья без Sonar Deep", "Отдать место", "Место отдано @{u}",
        "Deep только для тебя", "Deep для тебя и ещё одного друга, у которого есть аккаунт Sonar",
        "Deep для тебя и ещё двух друзей, у которых есть аккаунт Sonar",
        "Deep для тебя и ещё трёх друзей, у которых есть аккаунт Sonar",
        "Набор в дорогу", "Скачать заранее музыку на поездку: половина из Sonar Mix, половина из Любимых", "{n} ч",
        "Собрать нечего: Sonar Mix не ответил, Любимых нет", "Всё подходящее уже скачано", "Качаю {n}, примерно {h} ч музыки",
        DeepSeatsStore.SIGNED_OUT, DeepSeatsStore.OFFLINE,
    ) + SonarDeep.perks

    @Test
    fun everyStringIsInAllDictionaries() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        for (lang in Lang.translated) {
            val dictionary = I18n.parseDictionary(File(dir, "${lang.code}.json").inputStream())
            val missing = keys.filter { dictionary[it].isNullOrBlank() }
            assertTrue(missing.isEmpty(), "${lang.code}: нет перевода — $missing")
        }
    }
}
