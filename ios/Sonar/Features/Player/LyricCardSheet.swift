import SwiftUI
import UIKit

/// Что выбрали для карточки строк: строки текста и трек (для обложки, подписи и короткой ссылки).
struct LyricCardRequest: Identifiable {
    let id = UUID()
    let lines: [String]
    let track: Track
}

/// Лист карточки строк «как Genius» (docs/PACK_2.md §5): «Лента / Сторис», превью, «Поделиться», «Копировать»,
/// «Сохранить» в «Фото». Как ПК `windows/src/lyrics/LyricCardDialog.svelte`; картинку рисует `LyricCardArt`.
struct LyricCardSheet: View {
    let request: LyricCardRequest

    @State private var format: LyricCardLayout.Format = .feed
    @State private var cover: UIImage?
    @State private var link: String?
    /// Обложка и ссылка дождались ответа — без этого первая картинка рисовалась бы дважды.
    @State private var ready = false
    @State private var shot: LyricCardShot?
    @State private var failed = false
    @State private var toast: String?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let toastTime: Duration = .seconds(2)

    var body: some View {
        VStack(spacing: Sp.s4) {
            Text(t("Карточка со строками"))
                .font(.system(size: 20, weight: .bold))
                .foregroundStyle(Theme.text)
            formatSwitch
            preview
                .frame(maxHeight: .infinity)
            actions
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.top, 28)
        .padding(.bottom, Sp.s4)
        .overlay(alignment: .top) {
            if let toast {
                Text(toast)
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(Theme.accentInk)
                    .padding(.horizontal, 18)
                    .frame(height: 42)
                    .background(Theme.text, in: Capsule())
                    .padding(.top, 12)
                    .transition(reduceMotion ? .opacity : .opacity.combined(with: .move(edge: .top)))
            }
        }
        .animation(Motion.spring, value: toast)
        .animation(Motion.spring, value: format)
        .task {
            // ссылка — только в сети и если вошли; нет — карточка без неё, как на ПК
            let track = request.track
            let online = !OfflineFlag.isOn
            async let image = LyricCardRender.cover(track.coverURL)
            async let short: String? = online ? await LyricCardRender.link(track) : nil
            cover = await image
            link = await short
            ready = true
        }
        .task(id: RenderKey(format: format, ready: ready)) {
            guard ready else { return }
            let next = LyricCardRender.render(art(format), name: LyricCardRender.name(artist: request.track.artist,
                                                                                    title: request.track.title))
            shot = next
            failed = next == nil
        }
        .task(id: toast) {
            guard toast != nil else { return }
            try? await Task.sleep(for: Self.toastTime)
            guard !Task.isCancelled else { return }
            toast = nil
        }
    }

    private func art(_ format: LyricCardLayout.Format) -> LyricCardArt {
        LyricCardArt(lines: request.lines, title: request.track.title, artist: request.track.artist,
                     cover: cover, link: link, format: format)
    }

    private var formatSwitch: some View {
        HStack(spacing: 2) {
            segment(.feed, t("Лента"))
            segment(.story, t("Сторис"))
        }
        .padding(3)
        .background(Theme.raised, in: Capsule())
    }

    private func segment(_ value: LyricCardLayout.Format, _ title: String) -> some View {
        let on = format == value
        return Button {
            Haptics.select()
            format = value
        } label: {
            Text(title)
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(on ? Theme.accentInk : Theme.textSecondary)
                .padding(.horizontal, Sp.s4)
                .frame(height: 36)
                .background(on ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Color.clear), in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// Превью — по размеру листа, лента 4:5, сторис 9:16.
    private var preview: some View {
        let spec = format.spec
        return ZStack {
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .fill(Theme.raised)
            if let shot {
                Image(uiImage: shot.image)
                    .resizable()
                    .scaledToFit()
                    .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                    .id(shot.url)
                    .transition(.opacity)
                    .accessibilityLabel(request.lines.joined(separator: " / "))
            } else if failed {
                Text(t("Не получилось нарисовать карточку"))
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(Theme.textSecondary)
                    .multilineTextAlignment(.center)
                    .padding(Sp.s4)
            } else {
                ProgressView().tint(Theme.text)
            }
        }
        .aspectRatio(spec.width / spec.height, contentMode: .fit)
        .animation(.easeOut(duration: 0.18), value: shot)
    }

    private var actions: some View {
        HStack(spacing: Sp.s2) {
            if let shot {
                ShareLink(item: shot.url) {
                    actionLabel(.share, t("Поделиться"), main: true)
                }
                .buttonStyle(PressableStyle(scale: 0.96))
            } else {
                actionLabel(.share, t("Поделиться"), main: true)
                    .opacity(0.5)
            }
            Button(action: copy) { actionLabel(.copy, t("Копировать"), main: false) }
                .buttonStyle(PressableStyle(scale: 0.96))
                .disabled(shot == nil)
                .opacity(shot == nil ? 0.5 : 1)
            Button(action: save) { actionLabel(.download, t("Сохранить"), main: false) }
                .buttonStyle(PressableStyle(scale: 0.96))
                .disabled(shot == nil)
                .opacity(shot == nil ? 0.5 : 1)
        }
    }

    private func actionLabel(_ icon: IconName, _ title: String, main: Bool) -> some View {
        VStack(spacing: 6) {
            SonarIcon(icon, size: 20)
            Text(title)
                .font(.system(size: 13, weight: .semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.8)
        }
        .foregroundStyle(main ? Theme.accentInk : Theme.text)
        .frame(maxWidth: .infinity)
        .frame(height: 64)
        .background(main ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Theme.raised),
                    in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    private func copy() {
        guard let shot else { return }
        UIPasteboard.general.image = shot.image
        Haptics.select()
        toast = t("Картинка скопирована")
    }

    private func save() {
        guard let png = shot?.png else { return }
        Task {
            let outcome = await CoverSave.addToPhotos(png)
            toast = CoverSaveAction.message(outcome)
        }
    }
}

/// Что меняет картинку карточки.
private struct RenderKey: Equatable {
    var format: LyricCardLayout.Format
    var ready: Bool
}
