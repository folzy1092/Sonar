import SwiftUI
import UniformTypeIdentifiers

enum ListeningDestination: Identifiable, Hashable {
    case artists, recap, export, edit(Int)
    var id: Self { self }
}

struct ListeningDetailsSheet: View {
    let target: ListeningDestination
    let log: PlayLog
    let read: PlayLog.Read
    let period: ListeningDetails
    @Environment(\.locale) private var locale
    @Environment(\.dynamicTypeSize) private var size
    @State private var artist: ListeningDetails.Artist?

    var body: some View {
        if log.read == read {
            switch target {
            case .artists:
                connections
            case .recap:
                recap
            case .edit(let index):
                if log.rows.indices.contains(index) {
                    ListeningEditSheet(log: log, read: read, index: index, row: log.originalRows[index], zone: period.zone)
                }
            case .export:
                ListeningExportSheet(period: period, log: log, read: read)
            }
        }
    }

    private func date(_ value: Date) -> String {
        var style = Date.FormatStyle.dateTime.day().month(.abbreviated).year().locale(locale)
        style.timeZone = period.zone
        return value.formatted(style)
    }

    private var interval: String { date(period.first) + " – " + date(period.last) + " · " + period.zone.identifier }

    private var connections: some View {
        SystemScreen(title: t("Музыкальные связи"), wrapTitle: true) {
            Text(interval).sonarFont(.small).foregroundStyle(Theme.textSecondary)
            Text(t("Учитываем только треки, у которых указаны соавторы."))
                .sonarFont(.small).foregroundStyle(Theme.textSecondary)
            LazyVStack(alignment: .leading, spacing: 0) {
                ForEach(period.artists) { node in
                    let count = node.tracks.count
                    let subtitle = "\(count) " + tn(count, "трек", "трека", "треков")
                    SystemButtonRow(title: node.name, subtitle: subtitle, chevron: true) { artist = node }
                    RowDivider()
                }
            }
        }
        .sheet(item: $artist) { focus in
            if log.read == read {
                SystemScreen(title: t("Музыкальные связи"), wrapTitle: true) {
                    Text(verbatim: focus.name).sonarFont(.h2).foregroundStyle(Theme.text)
                    LazyVStack(alignment: .leading, spacing: 18) {
                        ForEach(period.links(focus)) { link in
                            SystemSection(title: link.name) {
                                ForEach(link.tracks, id: \.row.ref) { shared in
                                    SystemRow(title: shared.title.isEmpty ? t("Трек не найден") : shared.title, subtitle: shared.artist)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private var recap: some View {
        SystemScreen(title: t("Ретроспектива"), wrapTitle: true) {
            SystemSection(title: interval) {
                SystemRow(title: t("Длительность"), value: TrackRow.time(period.total))
                RowDivider()
                SystemRow(title: t("Прослушивания"), value: String(period.entries.count))
                RowDivider()
                if size.isAccessibilitySize {
                    SystemRow(title: t("Доля уникальных треков"), subtitle: "\(period.diversity)%")
                } else {
                    SystemRow(title: t("Доля уникальных треков"), value: "\(period.diversity)%")
                }
            }
            if let top = period.top {
                SystemSection(title: t("Чаще всего звучал")) {
                    SystemRow(title: top.entry.title.isEmpty ? t("Трек не найден") : top.entry.title, subtitle: top.entry.artist)
                    SystemRow(title: t("Прослушивания"), value: String(top.count))
                }
            }
            if let busy = period.busiest {
                SystemSection(title: t("Самый активный день")) {
                    SystemRow(title: date(busy.day), value: TrackRow.time(busy.ms))
                }
            }
        }
    }
}

private struct ListeningEditSheet: View {
    let log: PlayLog
    let read: PlayLog.Read
    let index: Int
    let row: PlayRow
    let zone: TimeZone
    @State private var seconds = ""
    @State private var excluded = false
    @State private var failed = false
    @Environment(\.dismiss) private var dismiss
    @Environment(\.locale) private var locale

    private var start: String {
        var style = Date.FormatStyle.dateTime.day().month(.abbreviated).year().hour().minute(.twoDigits).second(.twoDigits).timeZone().locale(locale)
        style.timeZone = zone
        return row.start.formatted(style)
    }

    private func display(_ ms: Int) -> String {
        (Double(ms) / 1000).formatted(.number.grouping(.never).precision(.fractionLength(0...3)).locale(locale))
    }
    private var duration: Int? {
        let text = seconds.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
        guard !text.isEmpty, text.allSatisfy({ $0.isNumber || $0 == "." }),
              let value = Double(text), value.isFinite, value >= 0.001, value < Double(Int.max / 1000) else { return nil }
        let ms = Int((value * 1000).rounded())
        return Double(ms) <= max(Double(row.ms), Date().timeIntervalSince(row.latestAnchor) * 1000) ? ms : nil
    }

    var body: some View {
        SystemScreen(title: t("Изменить прослушивание"), wrapTitle: true) {
            let track = log.tracks[row.ref]
            SystemSection(title: track?.title ?? t("Трек не найден"), footer: t("Поправки действуют только на этом устройстве. Исходная запись сохранится.")) {
                SystemRow(title: track?.artist ?? row.artist, subtitle: start)
                RowDivider()
                SystemRow(title: t("Исходная длительность"), subtitle: display(row.ms) + " " + t("с"))
                RowDivider()
                VStack(alignment: .leading, spacing: 6) {
                    Text(t("Длительность, с")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    TextField(t("Длительность, с"), text: $seconds)
                        .keyboardType(.decimalPad).sonarFont(.body, mono: true).foregroundStyle(Theme.text)
                        .frame(minHeight: 44)
                        .accessibilityLabel(t("Длительность, с"))
                }.padding(.horizontal, 16).padding(.top, 10)
                RowDivider()
                SystemToggle(title: t("Не учитывать в рекомендациях"), isOn: $excluded)
            }
            SystemSection {
                SystemButtonRow(icon: .check, title: t("Сохранить"), enabled: duration != nil) {
                    guard let duration else { return }
                    save(ms: duration, exclude: excluded)
                }.keyboardShortcut(.defaultAction)
                if row.correctedMs != nil || row.excluded == true {
                    RowDivider()
                    SystemButtonRow(icon: .refresh, title: t("Вернуть исходную запись")) { save(ms: nil, exclude: false) }
                }
            }
            if failed { Text(t("Не удалось сохранить")).sonarFont(.small).foregroundStyle(Theme.textSecondary) }
        }
        .onAppear {
            seconds = display(row.correctedMs ?? row.ms)
            excluded = row.excluded == true
        }
    }

    private func save(ms: Int?, exclude: Bool) {
        if log.correct(index: index, expected: read, ms: ms, excluded: exclude) { dismiss() }
        else { failed = true }
    }
}

private struct ListeningDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.json] }
    let bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        bytes = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: bytes)
    }
}

private struct ListeningExportSheet: View {
    let period: ListeningDetails
    let log: PlayLog
    let read: PlayLog.Read
    private struct Preview: Sendable {
        let options: ListeningExport.Options
        let file: ListeningExport
        let data: Data
    }
    @State private var options = ListeningExport.Options(language: currentLang())
    @State private var preview: Preview?
    @State private var picking = false
    @State private var exporting = false
    @State private var verifying = false
    @State private var status = ""

    var body: some View {
        SystemScreen(title: t("Экспорт истории"), wrapTitle: true) {
            SystemSection(footer: t("Даты и длительность входят в файл всегда. Остальные поля выбираешь ты.")) {
                SystemButtonRow(icon: .translate, title: t("Язык файла"), subtitle: options.language.nativeName,
                                chevron: true) { picking = true }
                RowDivider()
                SystemRow(title: t("Часовой пояс"), subtitle: period.zone.identifier)
                RowDivider()
                SystemToggle(title: t("Названия и артисты"), isOn: $options.names)
                RowDivider()
                SystemToggle(title: t("Точное время начала"), isOn: $options.times)
            }.disabled(verifying || exporting)
            if let preview, preview.options == options, log.read == read {
                let file = preview.file
                SystemSection(title: t("Предпросмотр файла")) {
                    SystemRow(title: file.from + " – " + file.through, subtitle: t("Прослушивания") + " · \(file.rows.count)")
                    if let first = file.rows.first {
                        ForEach(["day", "listened_ms", "title", "artist", "started_at"], id: \.self) { key in
                            if let title = file.columns[key] {
                                RowDivider()
                                SystemRow(title: title, subtitle: first.preview(key))
                            }
                        }
                    }
                }
                SystemSection {
                    SystemButtonRow(icon: .download, title: t("Сохранить JSON"), enabled: !verifying) {
                        status = ""
                        exporting = true
                    }
                }
            } else if status.isEmpty { ProgressView() }
            if !status.isEmpty { Text(status).sonarFont(.small).foregroundStyle(Theme.textSecondary) }
        }
        .task(id: options) {
            preview = nil
            status = ""
            let settings = options
            let report = period
            let result = await Task.detached(priority: .userInitiated) { () -> Preview? in
                let file = ListeningExport(report, options: settings)
                guard let bytes = try? file.encoded() else { return nil }
                return Preview(options: settings, file: file, data: bytes)
            }.value
            guard !Task.isCancelled, settings == options, log.read == read else { return }
            preview = result
            if result == nil { status = t("Не удалось сохранить") }
        }
        .sheet(isPresented: $picking) {
            SystemScreen(title: t("Язык файла"), wrapTitle: true) {
                SystemSection {
                    ForEach(Lang.allCases) { lang in
                        SystemButtonRow(icon: lang == options.language ? .check : nil, title: lang.nativeName) {
                            options.language = lang
                            picking = false
                        }
                    }
                }
            }
        }
        .fileExporter(isPresented: $exporting, document: preview.map { ListeningDocument($0.data) },
                      contentType: .json, defaultFilename: "sonar-listening.json") { result in
            guard let preview, preview.options == options, log.read == read else { return }
            guard case let .success(url) = result else { status = t("Не удалось сохранить"); return }
            verifying = true
            Task {
                let success = await Task.detached(priority: .userInitiated) {
                    (try? preview.file.verify(at: url, expected: preview.data)) != nil
                }.value
                verifying = false
                if log.read == read { status = t(success ? "Файл сохранён и проверен" : "Не удалось проверить") }
            }
        }
    }
}

private extension ListeningExport.Row {
    func preview(_ key: String) -> String {
        switch key {
        case "day": day
        case "listened_ms": String(listened_ms)
        case "title": title ?? ""
        case "artist": artist ?? ""
        default: started_at ?? ""
        }
    }
}
