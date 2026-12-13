import Foundation

/// Что делает тап по вложению в сообщении (NOT_AI №28: что выглядит кликабельным — кликается; что не кликается —
/// без вида кнопки). Чистое решение без плеера и экранов — исполняет его `AttachmentCard`.
/// Зеркало ПК и Android: `windows/src/lib/attachment-action.ts`, `AttachmentAction.kt` (менять везде сразу).
enum AttachmentAction: Equatable, Sendable {
    /// Трек играет по ref (долгое нажатие — лист трека).
    case playTrack(ref: String)
    /// Плейлист по коду из `sonar://playlist/<код>` — страница `SharedListScreen`.
    case openShared(code: String)
    /// Приглашение в комнату — экран комнат (комнату выбирает владелец экрана: приглашение — карточка «зовёт тебя в комнату» вверху экрана).
    case openRoom
    /// Клика нет: пустой ref или код плейлиста.
    case none

    nonisolated static func of(_ attachment: DMAttachment) -> AttachmentAction {
        switch attachment {
        case let .track(ref, _, _, _):
            return ref.isEmpty ? .none : .playTrack(ref: ref)
        case let .playlist(id, _, _, _):
            return id.isEmpty ? .none : .openShared(code: id)
        case .room:
            return .openRoom
        }
    }

    nonisolated var isClickable: Bool { self != .none }
}
