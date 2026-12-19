import SwiftUI
import UIKit

@main
struct SonarProbeApp: App {
    var body: some Scene { WindowGroup { ProbeScreen() } }
}

private struct ReportPreview: Identifiable {
    let id = UUID()
    let url: URL
    let text: String
    let summary: String

    static var directory: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("SonarProbe-Preview", isDirectory: true)
    }

    init(records: [ProbeRecord]) throws {
        text = try ProbeReport.text(records)
        summary = ProbeReport.summary(records)
        try FileManager.default.createDirectory(at: Self.directory, withIntermediateDirectories: true,
                                                attributes: [.protectionKey: FileProtectionType.complete])
        url = Self.directory.appendingPathComponent("Sonar-Probe-\(id.uuidString).txt")
        try Data(text.utf8).write(to: url, options: [.atomic, .completeFileProtection])
    }
    static func discardStale(clearAll: Bool = false) {
        // The private directory contains only temporary representations of user-requested exports.
        let fm = FileManager.default
        guard let files = try? fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey]) else { return }
        let cutoff = Date().addingTimeInterval(-3600)
        for file in files where file.lastPathComponent.hasPrefix("Sonar-Probe-") && file.pathExtension == "txt" {
            if clearAll { try? fm.removeItem(at: file); continue }
            if let date = try? file.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate, date < cutoff {
                try? fm.removeItem(at: file)
            }
        }
    }
}

struct ProbeScreen: View {
    @StateObject private var model = ProbeScreenModel()
    @Environment(\.scenePhase) private var phase
    @State private var mode: ProbeMode = .cellular
    @State private var carrier = ""
    @State private var region = ""
    @State private var clearing = false
    @State private var preview: ReportPreview?
    @State private var exportIssue: String?

    private var selected: [ProbeRecord] { model.runs.filter { model.selected.contains($0.id) } }
    private var labelsValid: Bool {
        [carrier, region].allSatisfy { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || ProbeRecord.cleanLabel($0) != nil }
    }

    var body: some View {
        NavigationStack {
            List {
                Section("Подключение") {
                    if let path = model.network {
                        let kinds = path.interfaces.joined(separator: ", ")
                        LabeledContent("Сейчас", value: path.state == "satisfied" ? (kinds.isEmpty ? "Есть сеть" : kinds) : "Нет готового подключения")
                        LabeledContent("IP", value: [path.ipv4 ? "IPv4" : nil, path.ipv6 ? "IPv6" : nil].compactMap { $0 }.joined(separator: ", "))
                    } else { Text("Определяем тип подключения…") }
                    Picker("Метка запуска", selection: $mode) {
                        ForEach(ProbeMode.allCases) { Text($0.title).tag($0) }
                    }
                    .disabled(model.activeID != nil)
                    DisclosureGroup("Оператор и регион (необязательно)") {
                        TextField("Название оператора", text: $carrier)
                        TextField("Регион", text: $region)
                        Text("Не вводи имя, телефон, адрес или данные входа.").font(.footnote)
                    }
                    .disabled(model.activeID != nil)
                    if !labelsValid { Text("Оставь только короткое название из букв, цифр, пробелов или дефиса.").foregroundStyle(.secondary) }
                }
                Section("Парная проверка") {
                    Text("До 2 минут и 5 МиБ принятых данных. Реальный трафик с учётом сетевых заголовков может быть больше.")
                    Text("Для сравнения проверь Sonar и магазин во время сбоя, затем запусти ещё раз на другой сети. VPN нужно отметить вручную.")
                        .font(.footnote).foregroundStyle(.secondary)
                    if model.activeID != nil, let engine = model.engine {
                        ProbeProgress(engine: engine)
                        Button("Остановить", role: .destructive) { model.stop("cancelled") }
                    } else {
                        Button("Начать проверку") { model.start(mode: mode, carrier: carrier, region: region) }
                            .disabled(!model.canStart || !labelsValid)
                    }
                    if let error = model.storageIssue { Text(error).foregroundStyle(.red) }
                }
                Section {
                    if model.runs.isEmpty { Text("Запусков пока нет").foregroundStyle(.secondary) }
                    ForEach(model.runs) { run in
                        Button {
                            if !model.selected.insert(run.id).inserted { model.selected.remove(run.id) }
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(run.mode.title).foregroundStyle(.primary)
                                    Text(run.startedUTC + " UTC").font(.caption).foregroundStyle(.secondary)
                                    Text("\(ProbeReport.stateTitle(run.state)) · проб: \(run.attempts.count)")
                                        .font(.footnote).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Image(systemName: model.selected.contains(run.id) ? "checkmark.circle.fill" : "circle")
                                    .accessibilityHidden(true)
                            }
                        }
                        .accessibilityAddTraits(model.selected.contains(run.id) ? .isSelected : [])
                    }
                    Button("Посмотреть и отправить отчёт") {
                        do { preview = try .init(records: selected) }
                        catch { exportIssue = "Не удалось создать файл. Проверь свободное место и попробуй снова." }
                    }.disabled(selected.isEmpty || model.activeID != nil)
                    if let exportIssue { Text(exportIssue).foregroundStyle(.red) }
                    if !model.runs.isEmpty || model.storageIssue != nil {
                        Button("Очистить историю", role: .destructive) { clearing = true }
                            .disabled(model.activeID != nil)
                    }
                } header: { Text("История") } footer: {
                    Text("На этом iPhone остаются последние 20 запусков. Отметь один или несколько для сравнения. Отчёт никуда не уходит сам.")
                }
            }
            .navigationTitle("Sonar Probe")
            .confirmationDialog("Удалить все сохранённые запуски?", isPresented: $clearing, titleVisibility: .visible) {
                Button("Удалить историю", role: .destructive) { model.clear(); ReportPreview.discardStale(clearAll: true) }
                Button("Отмена", role: .cancel) {}
            }
            .sheet(item: $preview) { value in
                NavigationStack {
                    VStack(alignment: .leading) {
                        Text("Проверь перед отправкой. В файле есть время, публичные адреса, метки сети и идентификаторы запросов.")
                            .font(.footnote).foregroundStyle(.secondary).padding(.horizontal)
                        ScrollView { Text(verbatim: value.text).font(.system(.caption, design: .monospaced))
                            .frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled).padding() }
                        VStack(alignment: .leading, spacing: 12) {
                            Button("Скопировать только сводку") { UIPasteboard.general.setItems([["public.utf8-plain-text": value.summary]], options: [.localOnly: true]) }
                            ShareLink(item: value.url) { Label("Поделиться TXT или сохранить в Файлы", systemImage: "square.and.arrow.up") }
                        }.padding(.horizontal).padding(.bottom)
                    }
                    .navigationTitle("Отчёт").navigationBarTitleDisplayMode(.inline)
                    .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Готово") { preview = nil } } }
                    // The share extension may read the file after the sheet disappears.
                    // A later foreground session purges old exports; clearing history removes all.
                }
            }
        }
        .onAppear { ReportPreview.discardStale() }
        .onChange(of: phase) { _, value in if value == .background { model.stop("background") } else if value == .active { ReportPreview.discardStale() } }
    }
}

private struct ProbeProgress: View {
    @ObservedObject var engine: ProbeEngine
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ProgressView("Проверяем соединение")
            ForEach(Array(engine.progress.enumerated()), id: \.offset) { _, item in Text(item).font(.footnote) }
        }
    }
}
