package com.folzy.sonar.features.menus

import android.content.Context
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.share.CoverSave
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// «Скачать обложку» из меню трека (`docs/COVER_SAVE.md`) — порт `Features/Menus/CoverSaveAction.swift`: картинка — в
// галерею («Pictures/Sonar»), итог — тостом. Аватаров исполнителей на Android пока нет. **Менять в обоих местах: iOS, Android.**

object CoverSaveAction {
    // уже качаем — второй тап не кладёт вторую копию в галерею; всё на главном потоке, как `@MainActor` на iPhone
    private var busy = false

    /** Скачать и сохранить [url]; [say] — тост («Качаю картинку…», потом итог). */
    fun run(scope: CoroutineScope, context: Context, url: String?, say: (String) -> Unit) {
        if (busy) return
        busy = true
        say(t("Качаю картинку…"))
        scope.launch {
            try {
                say(message(CoverSave.saveToGallery(context, url)))
            } finally {
                busy = false
            }
        }
    }

    fun message(outcome: CoverSave.Outcome): String = when (outcome) {
        CoverSave.Outcome.Saved -> t("Сохранено в галерею")
        CoverSave.Outcome.NoPicture -> t("У этого нет картинки")
        CoverSave.Outcome.Failed -> t("Не удалось скачать картинку")
        CoverSave.Outcome.Denied -> t("Разреши Sonar сохранять картинки в Настройках")
    }

    /** Есть ли что скачивать (и есть ли сеть). */
    fun available(url: String?): Boolean = !OfflineFlag.isOn && CoverSave.candidates(url).isNotEmpty()
}
