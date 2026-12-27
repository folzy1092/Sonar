import SwiftUI

/// Дочерняя страница той же шторки. Назад и Escape возвращают
/// к очереди. Чтение отменяется при уходе, не меняя текущую деку.
struct QueueShelfScreen: View {
    @Environment(PlaybackEngine.self) private var engine
    let scope: QueueShelf.Scope
    @Binding var name: String
    @Binding var editingName: Bool
    let close: (Bool) -> Void
    @State private var session = ListeningSession.current
    @State private var labels: [QueueShelf.Label] = []
    @State private var error: String?
    @State private var selection: QueueShelf.Label?
    @FocusState private var editing: Bool
    @AccessibilityFocusState private var focused: UUID?
    @State private var action: Action? = .list
    private enum Action: Equatable {
        case list, save(String), open(QueueShelf.Label), delete(QueueShelf.Label)
    }
    private var current: Bool { session == .current && engine.queueShelf == scope }
    private var clean: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: Sp.s3) {
                Text(t("Очереди хранятся на этом устройстве и открываются на паузе."))
                    .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                HStack {
                    TextField(t("Название очереди"), text: $name)
                        .focused($editing).sonarFont(.body)
                        .padding(12).background(Theme.raised, in: RoundedRectangle(cornerRadius: 12))
                        .submitLabel(.done)
                        .onSubmit(save)
                    CircleButton(icon: .check, label: t("Сохранить"), action: save)
                        .disabled(clean.isEmpty).opacity(clean.isEmpty ? 0.5 : 1)
                }
                if let error { Text(verbatim: error).sonarFont(.small).foregroundStyle(Theme.textSecondary) }
                if action != nil { ProgressView().frame(maxWidth: .infinity) }
                if current {
                    ForEach(labels) { entry in
                        HStack(spacing: Sp.s3) {
                            Button { editing = false; action = .open(entry) } label: {
                                VStack(alignment: .leading, spacing: Sp.s1) {
                                    Text(verbatim: entry.name).sonarFont(.body, weight: .semibold)
                                    HStack {
                                        if entry.shuffle { SonarIcon(.shuffle, size: 14).accessibilityLabel(t("Перемешивание")) }
                                        Text(verbatim: entry.title + " · " + FullPlayerView.time(entry.position))
                                    }.sonarFont(.small).foregroundStyle(Theme.textSecondary)
                                }
                                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityFocused($focused, equals: entry.id)
                            CircleButton(icon: .trash, iconSize: 18, label: t("Удалить") + " · " + entry.name) {
                                editing = false
                                selection = entry
                            }
                        }
                        .padding(Sp.s3).background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius))
                    }
                }
            }.padding(Theme.gutter)
        }
        .disabled(action != nil || !current)
        .onChange(of: editing) { _, active in editingName = active }
        .foregroundStyle(Theme.text)
        .navigationTitle(t("Мои очереди"))
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: current) { _, valid in if !valid { close(false) } }
        .onKeyPress(.escape) { if editing { editing = false } else { close(false) }; return .handled }
        .alert(item: $selection) { entry in
            Alert(title: Text(t("Удалить очередь «{name}»?", ["name": entry.name])),
                  primaryButton: .destructive(Text(t("Удалить"))) { action = .delete(entry) },
                  secondaryButton: .cancel(Text(t("Отмена"))) { focused = entry.id })
        }
        .task(id: action) {
            guard let request = action, current else { return }
            defer { if !Task.isCancelled { action = nil } }
            error = nil
            var target: UUID?
            do {
                switch request {
                case .list: break
                case let .save(value):
                    let saved = try await engine.rememberQueue(value, in: scope)
                    target = saved.id
                    name = ""
                case let .delete(entry):
                    try await QueueShelf.shared.forget(entry, in: scope)
                    if let index = labels.firstIndex(of: entry), labels.count > 1 {
                        target = labels[index + 1 < labels.count ? index + 1 : index - 1].id
                    }
                case let .open(entry):
                    try await engine.recallQueue(entry, in: scope)
                    close(true)
                    return
                }
                let next = try await QueueShelf.shared.labels(scope)
                guard !Task.isCancelled, current else { return }
                labels = next
                focused = target
                if request == .list, editingName { editing = true }
            } catch {
                guard !Task.isCancelled, current else { return }
                switch request {
                case .list, .open: self.error = t("Не удалось открыть очередь")
                case .delete, .save: self.error = t("Не удалось сохранить")
                }
            }
        }
    }

    private func save() {
        guard action == nil, !clean.isEmpty else { return }
        editing = false
        action = .save(PlaylistCopy.freeName(clean, taken: labels.map(\.name), max: 80))
    }
}
