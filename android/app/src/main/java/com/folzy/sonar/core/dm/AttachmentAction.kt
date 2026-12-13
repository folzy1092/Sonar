package com.folzy.sonar.core.dm

/**
 * Что делает тап по вложению в сообщении (NOT_AI №28: что выглядит кликабельным — кликается; что не кликается —
 * без вида кнопки). Чистое решение без плеера и экранов — исполняет его карточка вложения.
 * Зеркала: iPhone `ios/Sonar/Core/DM/AttachmentAction.swift`, ПК `windows/src/lib/attachment-action.ts` (менять в обоих местах).
 */
sealed interface AttachmentAction {
    /** Трек играет по ref (долгое нажатие — лист трека). */
    data class PlayTrack(val ref: String) : AttachmentAction

    /** Плейлист по коду из `sonar://playlist/<код>` — экран общего списка. */
    data class OpenShared(val code: String) : AttachmentAction

    /** Приглашение в комнату — экран комнат (комнату выбирает владелец экрана, как вкладка «Комната» на ПК). */
    data object OpenRoom : AttachmentAction

    /** Клика нет: пустой ref или код плейлиста. */
    data object None : AttachmentAction

    val isClickable: Boolean get() = this != None

    companion object {
        fun of(attachment: DMAttachment): AttachmentAction = when (attachment) {
            is DMAttachment.Track -> if (attachment.ref.isEmpty()) None else PlayTrack(attachment.ref)
            is DMAttachment.Playlist -> if (attachment.id.isEmpty()) None else OpenShared(attachment.id)
            is DMAttachment.Room -> OpenRoom
        }
    }
}
