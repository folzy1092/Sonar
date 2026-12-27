import SwiftUI

struct TrackBookmarkSheet: View {
    struct Request: Identifiable {
        let id = UUID()
        let source: PlaybackEngine.BookmarkSource
        let at: Int
        let book: TrackBookmarks
    }

    private typealias Moment = TrackBookmarks.Moment
    let request: Request
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.dismiss) private var dismiss
    @State private var label = ""
    @State private var binding: Moment?
    @State private var removing: Moment?
    @State private var error = false

    private var live: Bool { engine.bookmarkSource == request.source }
    private var book: TrackBookmarks { request.book }
    private var marks: [Moment] {
        book.rows.filter { action($0) != .hidden }.sorted { $0.at < $1.at }
    }

    private func action(_ mark: Moment) -> TrackBookmarks.Action {
        mark.action(request.source.recording, work: request.source.work)
    }

    private func time(_ ms: Int) -> String { String(format: "%d:%02d", ms / 60_000, ms / 1000 % 60) }

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Text(t("Закладки трека")).font(.title2.weight(.semibold))
                Spacer()
                CircleButton(icon: .close, size: 44, iconSize: 20, label: t("Закрыть")) { dismiss() }
            }
            .padding(.top, 14)
            if live {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 12) {
                        caption(t("Закладки видны только тебе на этом устройстве."))
                        if error || !book.ready {
                            Text(t("Не удалось сохранить изменения на этом устройстве")).foregroundStyle(Theme.danger)
                        }
                        if book.ready {
                            add
                            let rows = marks
                            if rows.isEmpty { caption(t("Закладок пока нет")) }
                            ForEach(rows) { row($0) }
                        }
                    }
                }
            }
        }
        .foregroundStyle(Theme.text)
        .padding(.horizontal, Theme.gutter)
        .onChange(of: live, initial: true) { _, value in if !value { dismiss() } }
        .alert(t("Другая версия трека"), isPresented: Binding(get: { binding != nil }, set: { if !$0 { binding = nil } }),
               presenting: binding) { mark in
            Button(t("Привязать")) {
                guard live, action(mark) == .ask else { return }
                guard book.bind(mark, to: request.source.recording, work: request.source.work) else { error = true; return }
                jump(mark.at)
            }
            Button(t("Отмена"), role: .cancel) {}
        } message: { mark in
            Text(time(mark.recording.duration) + " → " + time(request.source.recording.duration) + "\n" +
                 t("Перейти к {time} в этой версии и сохранить привязку?", ["time": time(mark.at)]))
        }
        .confirmationDialog(t("Удалить закладку?"), isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
                            titleVisibility: .visible, presenting: removing) { mark in
            Button(t("Удалить"), role: .destructive) { if live { error = !book.remove(mark) } }
            Button(t("Отмена"), role: .cancel) {}
        } message: { mark in Text(verbatim: time(mark.at) + " " + mark.label) }
    }

    private var add: some View {
        VStack(spacing: 10) {
            TextField(t("Короткая подпись"), text: $label)
                .textInputAutocapitalization(.sentences)
                .autocorrectionDisabled()
                .padding(.horizontal, 14).frame(minHeight: 44)
                .background(Theme.surface, in: Capsule())
                .onChange(of: label) { _, value in label = String(value.unicodeScalars.prefix(80)) }
            PrimaryButton(title: t("Добавить закладку") + " · " + time(request.at),
                          enabled: (0..<request.source.recording.duration).contains(request.at)) {
                guard live else { return }
                error = !book.add(request.source.recording, work: request.source.work, at: request.at, label: label)
                if !error { label = "" }
            }
        }
    }

    private func row(_ mark: Moment) -> some View {
        let move = action(mark)
        return HStack(spacing: 10) {
            Button(time(mark.at)) {
                guard live, book.current(mark) else { error = true; return }
                if move == .ask { binding = mark }
                else if move == .seek { jump(mark.at) }
            }
            .accessibilityLabel(t("Перейти к {time}", ["time": time(mark.at)]))
            .font(.headline.monospacedDigit())
            .foregroundStyle(Theme.accent).frame(minWidth: 44, minHeight: 44)
            .disabled(move == .outside)
            VStack(alignment: .leading, spacing: 4) {
                if !mark.label.isEmpty { Text(verbatim: mark.label) }
                if move == .outside { caption(t("В этой версии нет такого момента")) }
                if move == .ask { caption(t("Другая версия трека")) }
            }
            Spacer()
            CircleButton(icon: .trash, size: 44, iconSize: 18, label: t("Удалить")) { removing = mark }
        }
    }

    private func caption(_ text: String) -> some View {
        Text(text).font(.subheadline).foregroundStyle(Theme.textSecondary)
    }

    private func jump(_ at: Int) {
        if engine.seekBookmark(at: at, source: request.source) { dismiss() }
        else { error = true }
    }
}
