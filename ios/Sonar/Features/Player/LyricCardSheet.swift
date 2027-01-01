import SwiftUI
import UIKit

/// Что выбрали для карточки строк: строки текста и трек (для обложки, подписи и короткой ссылки).
struct LyricCardRequest: Identifiable, Sendable {
    let id = UUID()
    let lines: [String]
    let track: Track
    let owner: ListeningSession
    let generation: Int
    let lyrics: Lyrics

    @MainActor
    func current(in engine: PlaybackEngine) -> Bool {
        let store = LyricsStore.shared
        return ListeningSession.current == owner && engine.current?.ref == track.ref &&
               engine.timelineGeneration == generation && store.trackRef == track.ref && store.lyrics == lyrics
    }
}

/// Лист карточки строк (docs/PACK_2.md §5): «Лента / Сторис», превью, «Поделиться», «Копировать»,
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
    @Environment(\.dismiss) private var dismiss
    @Environment(PlaybackEngine.self) private var engine
    @State private var shareItem: CardShareItem?
    @State private var saveTask: Task<Void, Never>?

    private var live: Bool { request.current(in: engine) }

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
        .onChange(of: live) { _, isLive in
            if !isLive {
                saveTask?.cancel()
                shareItem = nil
                shot = nil
                dismiss()
            }
        }
        .onDisappear { saveTask?.cancel() }
        .sheet(item: $shareItem) { item in
            if live { ActivitySheet(items: [item.url]) { _ in } }
        }
        .task {
            guard live else { dismiss(); return }
            // ссылка — только в сети и если вошли; нет — карточка без неё, как на ПК
            let track = request.track
            let online = !OfflineFlag.isOn
            async let image = LyricCardRender.cover(track.coverURL)
            async let short: String? = online ? await LyricCardRender.link(track) : nil
            let loadedCover = await image
            let loadedLink = await short
            guard !Task.isCancelled, live else { return }
            cover = loadedCover
            link = loadedLink
            ready = true
        }
        .task(id: RenderKey(format: format, ready: ready)) {
            guard ready, live else { return }
            let requestedFormat = format
            let next = LyricCardRender.render(art(requestedFormat), name: LyricCardRender.name(artist: request.track.artist,
                                                                                    title: request.track.title))
            guard !Task.isCancelled, format == requestedFormat, live else { return }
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
            guard format != value else { return }
            Haptics.select()
            shot = nil
            failed = false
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
            Button {
                guard live, let shot else { return }
                shareItem = CardShareItem(url: shot.url)
            } label: {
                actionLabel(.share, t("Поделиться"), main: true)
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            .disabled(shot == nil || !live)
            .opacity(shot == nil || !live ? 0.5 : 1)
            Button(action: copy) { actionLabel(.copy, t("Копировать"), main: false) }
                .buttonStyle(PressableStyle(scale: 0.96))
                .disabled(shot == nil || !live)
                .opacity(shot == nil ? 0.5 : 1)
            Button(action: save) { actionLabel(.download, t("Сохранить"), main: false) }
                .buttonStyle(PressableStyle(scale: 0.96))
                .disabled(shot == nil || !live || saveTask != nil)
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
        guard let shot, live else { return }
        UIPasteboard.general.image = shot.image
        Haptics.select()
        toast = t("Картинка скопирована")
    }

    private func save() {
        guard let png = shot?.png, live, saveTask == nil else { return }
        let request = request, engine = engine
        saveTask = Task { @MainActor in
            let outcome = await CoverSave.addToPhotos(png, current: {
                request.current(in: engine)
            })
            defer { saveTask = nil }
            guard !Task.isCancelled, live else { return }
            toast = CoverSaveAction.message(outcome)
        }
    }
}

/// Что меняет картинку карточки.
private struct CardShareItem: Identifiable {
    let url: URL
    var id: URL { url }
}

private struct RenderKey: Equatable {
    var format: LyricCardLayout.Format
    var ready: Bool
}
