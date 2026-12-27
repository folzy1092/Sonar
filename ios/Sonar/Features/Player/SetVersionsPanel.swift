import SwiftUI

/// История раскрывается внутри редактора. Только в открытой секции читаем локальный архив.
struct SetVersionsPanel: View {
    let session: BlendSetStore.Session
    let currentSource: @MainActor () -> SetVersion.Source
    let dragging: Bool
    @State private var expanded = false
    @State private var showPoints = false
    @State private var loaded = false
    @State private var versions: [SetVersion] = []
    @State private var selected: UUID?
    @State private var confirmation: SetVersion?
    @State private var status: String?
    @State private var saving: Task<Void, Never>?
    private var store: BlendSetStore { .shared }

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            Button { expanded.toggle() } label: {
                HStack {
                    SonarIcon(.history, size: 20)
                    Text(t("Версии сета")).sonarFont(.small, weight: .semibold)
                    Spacer()
                    SonarIcon(.chevronDown, size: 18).rotationEffect(.degrees(expanded ? 180 : 0))
                }
                .foregroundStyle(Theme.text)
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            .disabled(saving != nil)
            if expanded {
                let source = currentSource()
                let ready = loaded && !dragging && saving == nil && !store.checking && store.result?.rows.isEmpty == false
                if !loaded || saving != nil { ProgressView().tint(Theme.accent) }
                if source != session.source {
                    Text(t("Источник изменился"))
                } else if ready {
                    SecondaryButton(title: t("Сохранить версию")) { save() }
                }
                if let status { Text(status).foregroundStyle(Theme.textSecondary) }
                if let version = versions.first(where: { $0.id == selected }) ?? versions.first {
                    select(version)
                    preview(version, source: source, ready: ready)
                } else if loaded && status == nil {
                    Text(t("Сохранённых версий пока нет.")).foregroundStyle(Theme.textSecondary)
                }
            }
        }
        .foregroundStyle(Theme.text)
        .sonarFont(.small)
        .fixedSize(horizontal: false, vertical: true)
        .task(id: expanded) {
            guard expanded, !loaded, let archive = session.archive else { return }
            let task = Task.detached(priority: .utility) { try archive.history() }
            do {
                let records = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
                guard !Task.isCancelled, store.isCurrent(session) else { return }
                versions = records
                loaded = true
            } catch {
                guard !Task.isCancelled, store.isCurrent(session) else { return }
                status = t("Не удалось восстановить версию")
                loaded = true
            }
        }
        .onDisappear { saving?.cancel(); saving = nil }
        .alert(t("Восстановить версию?"), isPresented: Binding(
            get: { confirmation != nil }, set: { if !$0 { confirmation = nil } }
        ), presenting: confirmation) { version in
            Button(t("Отмена"), role: .cancel) {}
            Button(t("Восстановить версию"), role: .destructive) { save(restoring: version) }
        } message: { version in
            Text(verbatim: title(version) + "\n" + t("Текущая версия останется на этом устройстве.") +
                 "\n" + t("Настройки звука останутся текущими."))
        }
    }

    private func save(restoring target: SetVersion? = nil) {
        guard saving == nil, !dragging, store.isCurrent(session) else { return }
        status = nil
        saving = Task { @MainActor in
            defer { if !Task.isCancelled { saving = nil } }
            do {
                let copy = try await store.saveVersion(session, restoring: target, current: currentSource)
                guard !Task.isCancelled, store.isCurrent(session) else { return }
                versions.insert(copy, at: 0)
                selected = target?.id ?? copy.id
                status = target == nil ? t("Версия сохранена") : t("Версия восстановлена")
            } catch {
                guard !Task.isCancelled, store.isCurrent(session) else { return }
                if error as? BlendSetStore.VersionFailure == .changed { status = t("Источник изменился") }
                else { status = target == nil ? t("Не удалось сохранить версию") : t("Не удалось восстановить версию") }
            }
        }
    }

    private func title(_ version: SetVersion) -> String {
        let date = Date(timeIntervalSince1970: Double(version.createdMs) / 1000)
        let name = version.beforeRestore ? t("До восстановления") : t("Сохранённая версия")
        return name + " · " + date.formatted(date: .abbreviated, time: .standard)
    }

    @ViewBuilder private func select(_ active: SetVersion) -> some View {
        if versions.count > 1 {
            Menu {
                Picker(t("Версии сета"), selection: Binding(get: { active.id }, set: { selected = $0; status = nil })) {
                    ForEach(versions) { version in
                        Text(verbatim: title(version) + " · " + tracksCount(version.order.count)).tag(version.id)
                    }
                }
            } label: {
                HStack {
                    Text(title(active)).multilineTextAlignment(.leading)
                    Spacer()
                    SonarIcon(.chevronDown, size: 18)
                }
                .foregroundStyle(Theme.accent)
                .frame(minHeight: 44)
            }
            .disabled(saving != nil)
        } else {
            Text(title(active)).foregroundStyle(Theme.textSecondary)
        }
    }

    @ViewBuilder private func preview(_ version: SetVersion, source: SetVersion.Source, ready: Bool) -> some View {
        let length = version.minutes == 0 ? t("Весь список") : t("{m} мин", ["m": "\(version.minutes)"])
        let curve = version.energy?.map { "\($0)%" }.joined(separator: " → ") ?? t(SetCurve(rawValue: version.curve)?.title ?? "Волна")
        let pins = t("Закреплено {n}", ["n": "\(version.pins.count)"])
        Text(verbatim: [length, tracksCount(version.order.count), curve, pins].joined(separator: " · "))
        if !version.matches(source) {
            if source == session.source { Text(t("Источник изменился")).foregroundStyle(Theme.textSecondary) }
        } else if ready && source == session.source {
            SecondaryButton(title: t("Восстановить версию")) { confirmation = version }
        }
        if version.transitions.isEmpty {
            Text(t("Без точек перехода")).foregroundStyle(Theme.textSecondary)
        } else {
            SecondaryButton(title: t("Точки переходов")) { showPoints.toggle() }
            if showPoints {
                ForEach(version.transitions, id: \.from) { point in
                    VStack(alignment: .leading, spacing: Sp.s1) {
                        Text(verbatim: label(version, point.from) + " → " + label(version, point.to))
                        if let out = point.outMs, let entry = point.inMs {
                            let name = BlendKind(rawValue: point.kind).map { t(BlendView.kindText($0).name) } ?? t("Кроссфейд")
                            Text(verbatim: name + " · " + time(out) + " → " + time(entry))
                                .foregroundStyle(Theme.textSecondary)
                        } else {
                            Text(t("Без точек перехода")).foregroundStyle(Theme.textSecondary)
                        }
                    }
                    .accessibilityElement(children: .combine)
                }
            }
        }
    }

    private func label(_ version: SetVersion, _ slot: Int) -> String {
        let row = version.row(at: slot)
        return "#\(slot + 1) " + [row.artist, row.title].filter { !$0.isEmpty }.joined(separator: " — ")
    }

    private func time(_ ms: Double) -> String {
        let value = Int(ms.rounded())
        return String(format: "%d:%02d.%03d", value / 60_000, value / 1000 % 60, value % 1000)
    }
}
