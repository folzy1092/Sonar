package com.folzy.sonar.features.menus

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ConvertResult
import com.folzy.sonar.ui.format.tracksCount

// Что решает лист «Конвертировать» без Compose — под JVM-тест. Порт логики `ConvertSheet` iPhone
// (`Features/Menus/ConvertSheet.swift`): сколько нашлось и какие найденные ещё не в Любимых.
// **Менять в обоих местах: iOS, Android.**

object ConvertLogic {
    /** «Нашлось 3 из 5». */
    fun summary(result: ConvertResult, total: Int): String =
        t("Нашлось {found} из {total}", mapOf("found" to result.found.size.toString(), "total" to total.toString()))

    /** Найденные, которых ещё нет в Любимых, — в порядке исходного списка. */
    fun newLikes(found: List<Track>, isLiked: (Track) -> Boolean): List<Track> = found.filter { !isLiked(it) }

    /** Тост после «Добавить найденное в Любимые». */
    fun likedToast(added: Int): String = t("В Любимые: {count}", mapOf("count" to tracksCount(added)))

    /** Подпись кнопки поиска: идёт поиск или выбран сервис. */
    fun searchTitle(running: Boolean, serviceName: String): String =
        if (running) t("Ищу пары…") else t("Найти на {service}", mapOf("service" to serviceName))
}
