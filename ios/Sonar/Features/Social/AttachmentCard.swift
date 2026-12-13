import SwiftUI

/// Вложение в сообщении — одна карточка для ЛС и групповых чатов (`MessagesScreens`, `GroupChatScreen`).
/// Трек: тап — играет, долгое нажатие — «Меню трека». Плейлист: тап — общий плейлист по коду. Комната: тап — экран
/// комнат (приглашение там же). Решает `AttachmentAction`.
struct AttachmentCard: View {
    let attachment: DMAttachment
    /// Откуда играет трек (контекст очереди).
    let context: String
    /// «Удалить» своё сообщение: контекстное меню карточки заменяет меню пузыря, без этого удалить сообщение
    /// из одного трека было бы нечем.
    var onDelete: (() -> Void)?

    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router

    var body: some View {
        switch attachment {
        case let .track(ref, title, artist, cover):
            let track = Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: 0,
                              coverURL: cover, url: nil, explicit: false, available: true)
            tappable {
                row(cover: cover, title: title, sub: artist) { SonarIcon(.play, size: 16) }
            }
            .accessibilityLabel(t("Играть «{title}»", ["title": title]))
            .contextMenu {
                if AttachmentAction.of(attachment).isClickable {
                    Button(t("Меню трека")) { router.showMenu(track) }
                }
                if let onDelete { Button(t("Удалить"), role: .destructive, action: onDelete) }
            }
        case let .playlist(_, title, count, cover):
            let label = row(cover: cover, title: title, sub: "\(count) \(tn(count, "трек", "трека", "треков"))") {
                SonarIcon(.chevronRight, size: 16)
            }
            Group {
                // Чат открыт обычной ссылкой (`NavigationLink(destination:)`), не путём Router — `router.push`
                // сбросил бы стек, поэтому плейлист открываем такой же ссылкой изнутри карточки.
                if case let .openShared(code) = AttachmentAction.of(attachment) {
                    NavigationLink(destination: SharedListScreen(code: code)) { cardStyle(label) }
                        .buttonStyle(PressableStyle(scale: 0.97))
                        .foregroundStyle(Theme.text)
                } else {
                    tappable { label }
                }
            }
            .accessibilityLabel(t("Открыть плейлист") + ": " + title)
            .contextMenu {
                if let onDelete { Button(t("Удалить"), role: .destructive, action: onDelete) }
            }
        case let .room(_, _, title):
            let label = HStack(spacing: Sp.s3) {
                Text(t("Приглашение в комнату: {title}", ["title": title]))
                    .sonarFont(.small).lineLimit(2)
                SonarIcon(.chevronRight, size: 16)
            }
            Group {
                // экран комнат открываем ссылкой изнутри карточки (как плейлист): `router.push` сбросил бы стек чата
                if case .openRoom = AttachmentAction.of(attachment) {
                    NavigationLink(destination: SocialPreviewView()) { cardStyle(label) }
                        .buttonStyle(PressableStyle(scale: 0.97))
                        .foregroundStyle(Theme.text)
                } else {
                    tappable { label }
                }
            }
            .accessibilityLabel(t("Открыть комнату") + ": " + title)
            .contextMenu {
                if let onDelete { Button(t("Удалить"), role: .destructive, action: onDelete) }
            }
        }
    }

    private func tappable<Label: View>(@ViewBuilder _ label: () -> Label) -> some View {
        Button { run(AttachmentAction.of(attachment)) } label: { cardStyle(label()) }
            .buttonStyle(PressableStyle(scale: 0.97))
            .foregroundStyle(Theme.text)
    }

    private func cardStyle<Label: View>(_ label: Label) -> some View {
        label
            .padding(Sp.s2)
            .frame(maxWidth: 260, alignment: .leading)
            .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s3, style: .continuous))
    }

    private func row<Trailing: View>(cover: String?, title: String, sub: String,
                                     @ViewBuilder trailing: () -> Trailing) -> some View {
        HStack(spacing: Sp.s3) {
            CoverImage(url: cover, cornerRadius: Sp.s2).frame(width: Ctl.l - Sp.s1, height: Ctl.l - Sp.s1)
            VStack(alignment: .leading, spacing: 1) {
                Text(title).sonarFont(.small, weight: .semibold).lineLimit(1)
                Text(sub).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
            }
            trailing()
        }
    }

    private func run(_ action: AttachmentAction) {
        switch action {
        case .playTrack:
            guard case let .track(ref, title, artist, cover) = attachment else { return }
            let track = Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: 0,
                              coverURL: cover, url: nil, explicit: false, available: true)
            engine.play([track], at: 0, context: context)
        case .openShared, .openRoom, .none:
            break // плейлист и экран комнат открывает `NavigationLink` в `body`
        }
    }
}
