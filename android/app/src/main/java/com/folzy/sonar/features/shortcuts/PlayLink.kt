package com.folzy.sonar.features.shortcuts

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Ссылки `sonar://play/<цель>` (`App/DeepLink.swift` + `Core/Shortcuts/PlayTarget.swift` iPhone): кнопки виджета «Домой» и
// ярлыки приложения (долгое нажатие на значок) открывают Sonar этой ссылкой, и он включает Sonar Mix, Любимые или капсулу дня.
// Отличие от iPhone: «Быстрого плейлиста» (`quick`) на Android пока нет — его выбирают в настройках iPhone, здесь такой
// настройки ещё нет; ссылка `sonar://play/quick` не разбирается.

/** Что включает `sonar://play/<id>`. */
enum class PlayTarget(val id: String) {
    /** Любимые — свои лайки Sonar. */
    Liked("liked"),

    /** Sonar Mix. */
    Wave("wave"),

    /** «Капсула дня» — до 15 треков на сегодня. */
    Capsule("capsule"),
    ;

    /** `sonar://play/liked` и т. п. */
    val uri: String get() = "$SCHEME://$HOST/$id"

    /** Подпись на кнопке и в ярлыке — ключ словаря `t()` (те же строки, что у iPhone). */
    val titleKey: String
        get() = when (this) {
            Liked -> "Любимые"
            Wave -> "Sonar Mix"
            Capsule -> "Капсула дня"
        }

    companion object {
        const val SCHEME = "sonar"
        const val HOST = "play"

        /**
         * `sonar://play/liked|wave|capsule` → цель. Регистр и хвостовой слэш не важны (как `DeepLink.init` iPhone); другая
         * схема, другой раздел, пустой или чужой хвост — null. Разбор по частям Uri (`scheme`, `host`, `path`): без Android в тестах.
         */
        fun fromLink(scheme: String?, host: String?, path: String?): PlayTarget? {
            if (!SCHEME.equals(scheme, ignoreCase = true) || !HOST.equals(host, ignoreCase = true)) return null
            val value = path.orEmpty().trim('/', ' ').lowercase()
            return entries.firstOrNull { it.id == value }
        }
    }
}

/** Когда ссылке `sonar://play/…` можно включать музыку. */
object PlayLinkGate {
    /**
     * Не раньше, чем закрыт поток первого запуска ([flowOpen]: `OnboardingFlowLogic.isOpen`) и пройдены ворота входа
     * ([gateRequired]); до тех пор ссылка ждёт в `PlayLinkInbox`, как плейлист по ссылке в `SharedListInbox`.
     */
    fun canPlay(flowOpen: Boolean, gateRequired: Boolean): Boolean = !flowOpen && !gateRequired
}

/**
 * Цель из ссылки ждёт здесь, пока окно не покажет приложение: пока не вошли, видны ворота входа, и музыку включать рано
 * (как `SharedListInbox` для плейлиста). Забирает `PlayLinkHost`, его ставит `RootScreen`.
 */
internal class PlayRequest(val target: PlayTarget, val widget: String? = null) {
    fun accepts(ticket: String): Boolean = widget == null || widget == ticket
}

internal object PlayLinkInbox {
    private val waiting = MutableStateFlow<PlayRequest?>(null)

    val pending: StateFlow<PlayRequest?> = waiting.asStateFlow()

    fun offer(target: PlayTarget, widget: String? = null) {
        waiting.value = PlayRequest(target, widget)
    }

    /** Поздний ответ не стирает новый запрос даже при повторном нажатии той же кнопки. */
    fun take(request: PlayRequest): Boolean = waiting.compareAndSet(request, null)
}
