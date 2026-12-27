import SwiftUI
import UIKit

/// Что занято на телефоне — для «Хранилища».
struct StorageUsage: Equatable, Sendable {
    var downloadsBytes: Int64 = 0
    var downloads = 0
    var coversBytes: Int64 = 0
    var lyricsBytes: Int64 = 0
    var lyrics = 0
    var historyBytes: Int64 = 0
    /// Кэш прослушанных треков (`TrackCache`) — отдельно от «Скачанных».
    var trackCache = 0
    var trackCacheBytes: Int64 = 0
    var temporaryBytes: Int64 = 0
    var blendBytes: Int64 = 0

    var total: Int64 { downloadsBytes + coversBytes + lyricsBytes + historyBytes + trackCacheBytes + temporaryBytes + blendBytes }

    /// Потолок кэша обложек на диске (`storage.covers_limit_mb`) — AsyncImage берёт обложки через
    /// `URLCache.shared`. Звать при запуске и при смене настройки.
    @MainActor
    static func applyCoverLimit(_ settings: SettingsStore) {
        var mb = 256
        switch settings.value(coverLimitKey) {
        case let .int(value)?: mb = value
        case let .double(value)?: mb = Int(value)
        default: break
        }
        URLCache.shared.diskCapacity = max(64, mb) * 1_048_576
        URLCache.shared.memoryCapacity = 32 * 1_048_576
    }

    static let coverLimitKey = "storage.covers_limit_mb"
    static let coverLimits = [128, 256, 512, 1024]
}

/// Система → «Хранилище» (SETTINGS.md «Кэш / Хранилище», как Windows `Storage.svelte`): сколько занято
/// (полоса по типам), скачанные треки (с подтверждением), кэш обложек (очистка и потолок
/// `storage.covers_limit_mb`), тексты песен (неделя / две у Любимых — `LyricsCache`), история
/// прослушиваний (Недавнее, статистика и вкус волны — с подтверждением), история поиска.
struct StorageSettingsView: View {
    enum Danger: String, Identifiable {
        case downloads, history
        var id: String { rawValue }
    }

    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @State private var downloads = DownloadStore.shared
    @State private var log = PlayLog.shared
    @State private var usage: StorageUsage?
    @State private var confirm: Danger?
    @State private var historyConfirmation: ListeningSession?
    @State private var cachePreview: TrackCache.Cleanup?
    @State private var checkingCache = false
    @State private var likedBatch: DownloadPlan.Batch?
    @State private var packing: Task<Void, Never>?
    @State private var trip: TravelRequest?

    private var lyricsDirectory: URL { LyricsCache().directory }

    private var coverLimit: Binding<Int> {
        Binding(get: {
            switch settings.value(StorageUsage.coverLimitKey) {
            case let .int(value)?: value
            case let .double(value)?: Int(value)
            default: 256
            }
        }, set: {
            settings.set(StorageUsage.coverLimitKey, .int($0))
            StorageUsage.applyCoverLimit(settings)
        })
    }

    /// Кэш прослушанных на диск (`storage.cache_tracks`); выключили — уже лежащее остаётся и играет, пока не очистят.
    private var cacheTracks: Binding<Bool> {
        Binding(get: { settings.bool(TrackCachePlan.enabledKey) }, set: { settings.set(TrackCachePlan.enabledKey, $0) })
    }

    private var cacheLimit: Binding<Int> {
        Binding(get: { TrackCache.limitMB(settings) }, set: {
            settings.set(TrackCachePlan.limitKey, .int($0))
            TrackCache.applyLimit(settings)
            Task { await refresh() }
        })
    }

    private var wifiOnly: Binding<Bool> {
        Binding(get: { settings.bool(DownloadStore.wifiOnlyKey) }, set: {
            settings.set(DownloadStore.wifiOnlyKey, $0)
            downloads.resume()
        })
    }

    /// Включение — с подтверждением, если Любимых не хватает (сколько, ~размер, лимит), как ПК `enableLiked`.
    private var autoLiked: Binding<Bool> {
        Binding(get: { settings.bool(LikedAutoDownload.enabledKey) }, set: { on in
            guard on else { return settings.set(LikedAutoDownload.enabledKey, false) }
            let missing = LikedAutoDownload.missing(LibraryStore.shared.liked)
            guard missing.isEmpty else {
                likedBatch = DownloadPlan.Batch(missing, quality: settings.string("audio.quality"), free: nil)
                return
            }
            enableLiked()
        })
    }

    private var likedLimit: Binding<Int> {
        Binding(get: { LikedAutoDownload.limitGB(settings) }, set: {
            settings.set(LikedAutoDownload.limitKey, .int($0))
            LikedAutoDownload.fill()
        })
    }

    private func enableLiked() {
        settings.set(LikedAutoDownload.enabledKey, true)
        LikedAutoDownload.fill()
    }

    /// «120 треков · ~1.4 ГБ · лимит 5 ГБ».
    private func likedSummary(_ batch: DownloadPlan.Batch) -> String {
        let limit = DownloadPlan.bytesText(Int64(LikedAutoDownload.limitGB(settings)) << 30)
        return [tracksCount(batch.tracks.count), "~" + DownloadPlan.bytesText(batch.bytes), t("лимит {n}", ["n": limit])]
            .joined(separator: " · ")
    }

    var body: some View {
        let owner = RemoteLibraryScope.ownerKey
        let session = ListeningSession.current
        let searchCount = SearchHistory.shared.items(owner: owner).count
        SystemScreen(title: t("Хранилище")) {
            summary
                .cascade(0)

            SystemSection(title: t("Скачанные"), footer: t("Играют без сети. Удалить отдельный трек можно в его меню.")) {
                SystemRow(icon: .download, title: t("Скачанные треки"),
                          subtitle: "\(downloads.downloaded.count) \(tn(downloads.downloaded.count, "трек", "трека", "треков")), \(bytesText(usage?.downloadsBytes ?? 0))")
                RowDivider()
                if !downloads.noSpace.isEmpty {
                    SystemButtonRow(icon: .download, title: t("Повторить скачивание"),
                                    subtitle: t("Не хватает места для загрузки"),
                                    enabled: !OfflineMode.shared.isOn) { downloads.retryAfterCleanup() }
                    RowDivider()
                }
                if downloads.paused || !downloads.progress.isEmpty {
                    SystemButtonRow(icon: downloads.paused ? .play : .pause,
                                    title: downloads.paused ? t("Продолжить") : t("Пауза"),
                                    subtitle: t("Скачивание: {n}", ["n": tracksCount(downloads.progress.count)])) {
                        downloads.setPaused(!downloads.paused)
                    }
                    RowDivider()
                }
                SystemToggle(icon: .cellphone, title: t("Только по Wi‑Fi"),
                             subtitle: t("По сотовой сети загрузки ждут Wi‑Fi"), isOn: wifiOnly)
                RowDivider()
                SystemToggle(icon: .heart, title: t("Скачивать Любимые"),
                             subtitle: t("Лайкнутые треки сами скачиваются на этот телефон по Wi‑Fi, пока не упрутся в лимит"),
                             isOn: autoLiked)
                if settings.bool(LikedAutoDownload.enabledKey) {
                    RowDivider()
                    VStack(alignment: .leading, spacing: 10) {
                        SystemRow(icon: .storage, title: t("Лимит для Любимых"),
                                  subtitle: t("Сколько места на диске могут занять скачанные треки"))
                            .padding(.bottom, -12)
                        SystemSegments(options: DownloadPlan.limitOptions.map { SystemSegments<Int>.Option(id: $0, title: t("{n} ГБ", ["n": "\($0)"])) },
                                       selection: likedLimit)
                            .padding(.horizontal, 12)
                            .padding(.bottom, 12)
                    }
                    .transition(.opacity)
                }
                RowDivider()
                travelRow
                RowDivider()
                SystemButtonRow(icon: .trash, title: t("Удалить все скачанные"), tint: Theme.danger,
                                enabled: !downloads.downloaded.isEmpty) { confirm = .downloads }
            }
            .cascade(1)

            SystemSection {
                SystemToggle(icon: .storage, title: t("Кеширование треков"),
                             subtitle: t("Прослушанные треки сохраняются на диск и в следующий раз играют без сети"), isOn: cacheTracks)
                if settings.bool(TrackCachePlan.enabledKey) {
                    RowDivider()
                    VStack(alignment: .leading, spacing: 10) {
                        SystemRow(icon: .sliders, title: t("Размер кэша треков"),
                                  subtitle: t("Сверх лимита удаляются давно не игравшие"))
                            .padding(.bottom, -12)
                        SystemSegments(options: TrackCachePlan.limitOptions.map { SystemSegments<Int>.Option(id: $0, title: limitTitle($0)) },
                                       selection: cacheLimit)
                            .padding(.horizontal, 12)
                            .padding(.bottom, 12)
                    }
                    .transition(.opacity)
                }
            }
            .cascade(2)

            SystemSection(title: t("Очистка кеша")) {
                cacheRow(icon: .storage, title: t("Кеширование треков"),
                         detail: "\(usage?.trackCache ?? 0) \(tn(usage?.trackCache ?? 0, "трек", "трека", "треков")), \(bytesText(usage?.trackCacheBytes ?? 0))",
                         tint: Self.trackCacheTint, enabled: !checkingCache && (usage?.trackCache ?? 0) > 0) {
                    checkingCache = true
                    Task {
                        defer { checkingCache = false }
                        let preview = await TrackCache.shared.preview()
                        guard preview.bytes > 0 else {
                            router.say(t("Все файлы сейчас используются"))
                            await refresh()
                            return
                        }
                        cachePreview = preview
                    }
                }
                RowDivider()
                cacheRow(icon: .pic, title: t("Обложки"), detail: bytesText(usage?.coversBytes ?? 0),
                         tint: Self.coversTint, enabled: (usage?.coversBytes ?? 0) > 0) {
                    URLCache.shared.removeAllCachedResponses()
                    done(t("Обложки удалены"))
                }
                RowDivider()
                cacheRow(icon: .lyrics, title: t("Тексты"),
                         detail: "\(usage?.lyrics ?? 0) \(tn(usage?.lyrics ?? 0, "текст", "текста", "текстов")), \(bytesText(usage?.lyricsBytes ?? 0))",
                         tint: Self.lyricsTint, enabled: (usage?.lyrics ?? 0) > 0) {
                    try? FileManager.default.removeItem(at: lyricsDirectory)
                    done(t("Тексты удалены"))
                }
                RowDivider()
                VStack(alignment: .leading, spacing: 10) {
                    SystemRow(icon: .sliders, title: t("Размер кэша обложек"), subtitle: t("Сверх лимита iOS удаляет старые"))
                        .padding(.bottom, -12)
                    SystemSegments(options: StorageUsage.coverLimits.map { SystemSegments<Int>.Option(id: $0, title: limitTitle($0)) }, selection: coverLimit)
                        .padding(.horizontal, 12)
                        .padding(.bottom, 12)
                }
            }
            .cascade(2)

            SystemSection(title: t("Данные"), footer: t("Тексты хранятся неделю с последнего показа, у Любимых две недели.")) {
                SystemButtonRow(icon: .history, title: t("История прослушиваний"),
                                subtitle: "\(log.rows.count) \(tn(log.rows.count, "запись", "записи", "записей")) · \(t("Недавнее, статистика и вкус волны"))",
                                value: bytesText(usage?.historyBytes ?? 0), tint: nil,
                                enabled: !log.rows.isEmpty || !PlayHistory.shared.recent.isEmpty) {
                    guard session == .current else { return }
                    historyConfirmation = session
                    confirm = .history
                }
                RowDivider()
                SystemButtonRow(icon: .search, title: t("История поиска"),
                                subtitle: "\(searchCount) \(tn(searchCount, "запись", "записи", "записей"))",
                                value: searchCount > 0 ? t("Очистить") : nil, enabled: searchCount > 0) {
                    guard RemoteLibraryScope.ownerKey == owner else { return }
                    SearchHistory.shared.clear(owner: owner)
                    done(t("История поиска очищена"))
                }
            }
            .cascade(3)
        }
        .task(id: session) {
            usage = nil
            if confirm == .history { confirm = nil }
            historyConfirmation = nil
            await refresh()
        }
        .onDisappear { packing?.cancel() }
        .sheet(item: $trip) { request in
            TravelPlaylistSheet(request: request)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .confirmationDialog(confirm == .downloads ? t("Удалить все скачанные треки? Их можно будет скачать снова.")
                                : t("Очистить историю прослушиваний? Пропадут Недавнее, статистика и то, что волна узнала о твоём вкусе."),
                            isPresented: Binding(get: { confirm != nil }, set: { if !$0 { confirm = nil } }),
                            titleVisibility: .visible, presenting: confirm) { kind in
            Button(kind == .downloads ? t("Удалить") : t("Очистить"), role: .destructive) {
                switch kind {
                case .downloads:
                    downloads.removeAll()
                    done(t("Скачанные удалены"))
                case .history:
                    guard historyConfirmation == ListeningSession.current else { return }
                    PlayHistory.shared.clear()
                    done(t("История очищена"))
                }
            }
            Button(t("Отмена"), role: .cancel) {}
        }
        .alert(t("Кеширование треков"),
               isPresented: Binding(get: { cachePreview != nil }, set: { if !$0 { cachePreview = nil } }),
               presenting: cachePreview) { plan in
            Button(t("Очистить"), role: .destructive) {
                checkingCache = true
                Task {
                    defer { checkingCache = false }
                    let removed = await TrackCache.shared.clear(plan)
                    done(t("Освобождено {size}", ["size": bytesText(removed)]))
                }
            }
            Button(t("Отмена"), role: .cancel) {}
        } message: { plan in
            Text(t("Освободится до {size}", ["size": bytesText(plan.bytes)]))
        }
        .alert(t("Скачивать Любимые?"), isPresented: Binding(get: { likedBatch != nil }, set: { if !$0 { likedBatch = nil } }),
               presenting: likedBatch) { _ in
            Button(t("Включить")) { enableLiked() }
            Button(t("Отмена"), role: .cancel) {}
        } message: { batch in
            Text(likedSummary(batch) + "\n" + t("Не закрывай Sonar, пока качается"))
        }
    }

    static var downloadsTint: Color { Theme.accent }
    static let coversTint = Color(red: 0.45, green: 0.65, blue: 1.0)
    static let lyricsTint = Color(red: 0.98, green: 0.72, blue: 0.35)
    static let historyTint = Color(red: 0.62, green: 0.86, blue: 0.6)
    static let trackCacheTint = Color(red: 0.75, green: 0.6, blue: 0.95)

    /// Итог сверху: «12.4 МБ занято» и полоса по типам.
    private var summary: some View {
        let u = usage ?? StorageUsage()
        let parts: [(String, Int64, Color)] = [
            (t("Скачанные"), u.downloadsBytes, Self.downloadsTint),
            (t("Кеширование треков"), u.trackCacheBytes, Self.trackCacheTint),
            (t("Временный кэш"), u.temporaryBytes, Theme.textSecondary),
            (t("Сведение"), u.blendBytes, Theme.tint),
            (t("Обложки"), u.coversBytes, Self.coversTint),
            (t("Тексты"), u.lyricsBytes, Self.lyricsTint),
            (t("История"), u.historyBytes, Self.historyTint),
        ]
        let total = max(1, u.total)
        let occupied = parts.filter { $0.1 > 0 }
        return VStack(alignment: .leading, spacing: 14) {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(bytesText(u.total))
                    .font(.system(size: 40, weight: .heavy, design: .rounded).monospacedDigit())
                    .foregroundStyle(Theme.text)
                    .contentTransition(.numericText())
                Text(t("Занято"))
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.textSecondary)
            }
            GeometryReader { proxy in
                let width = max(0, proxy.size.width - 3 * CGFloat(max(0, occupied.count - 1)))
                HStack(spacing: 3) {
                    ForEach(occupied, id: \.0) { part in
                        Capsule()
                            .fill(part.2)
                            .frame(width: width * CGFloat(part.1) / CGFloat(total))
                    }
                }
            }
            .frame(height: 12)
            .background(Theme.raised.opacity(0.6), in: Capsule())
            .clipShape(Capsule())
            FlowLegend(parts: parts.map { ($0.0, bytesText($0.1), $0.2) })
        }
        .padding(18)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
        .animation(Motion.spring, value: usage)
        .redacted(reason: usage == nil ? .placeholder : [])
    }

    private func cacheRow(icon: IconName, title: String, detail: String, tint: Color, enabled: Bool,
                          clear: @escaping @MainActor () -> Void) -> some View {
        HStack(spacing: 14) {
            Circle().fill(tint).frame(width: 9, height: 9)
            SonarIcon(icon, size: 22)
                .foregroundStyle(Theme.textSecondary)
            VStack(alignment: .leading, spacing: 3) {
                Text(title)
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                Text(detail)
                    .font(.system(size: 13).monospacedDigit())
                    .foregroundStyle(Theme.textSecondary)
                    .contentTransition(.numericText())
            }
            Spacer(minLength: 8)
            Button {
                clear()
            } label: {
                Text(t("Очистить"))
                    .sonarFont(.small, weight: .semibold)
                    .foregroundStyle(enabled ? Theme.text : Theme.textTertiary)
                    .padding(.horizontal, 14)
                    .frame(height: 34)
                    .background(Theme.raised.opacity(0.8), in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.94))
            .disabled(!enabled)
        }
        .padding(.horizontal, 16)
        .frame(minHeight: 62)
    }

    /// «Набор в дорогу»: Sonar Mix + Любимые на N часов — заранее, пока есть сеть (как ПК `Storage.svelte`).
    private var travelRow: some View {
        VStack(alignment: .leading, spacing: 10) {
            SystemRow(icon: .headphone, title: t("Набор в дорогу"),
                      subtitle: t("Скачать заранее музыку на поездку: половина из Sonar Mix, половина из Любимых"))
                .padding(.bottom, -12)
            HStack(spacing: 8) {
                ForEach(TravelSet.hours, id: \.self) { hours in
                    let enabled = packing == nil && !OfflineMode.shared.isOn
                    Button { pack(hours) } label: {
                        Text(t("{n} ч", ["n": String(hours)]))
                            .sonarFont(.small, weight: .semibold)
                            .foregroundStyle(enabled ? Theme.text : Theme.textTertiary)
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: 44)
                            .background(Theme.raised.opacity(0.8), in: Capsule())
                    }
                    .buttonStyle(PressableStyle(scale: 0.94))
                    .disabled(!enabled)
                }
            }
            .padding(.horizontal, 16)
            SystemButtonRow(icon: .music, title: t("Выбрать плейлисты"),
                            subtitle: t("Оценка загрузки"), enabled: packing == nil, chevron: true) {
                guard let owner = RemoteLibraryScope.capture(soundCloud: true) else { return }
                trip = TravelRequest(owner: owner, mix: nil)
            }
        }
    }

    private func pack(_ hours: Int) {
        guard packing == nil, !OfflineFlag.isOn, let owner = RemoteLibraryScope.capture(soundCloud: true) else { return }
        packing = Task {
            defer { packing = nil }
            let wave = await travelWave(TravelSet.waveWanted(hours), owner: owner)
            guard !Task.isCancelled, owner.isCurrent(), !OfflineFlag.isOn else { return }
            let liked = LibraryStore.shared.liked
            guard !wave.isEmpty || !liked.isEmpty else {
                return router.say(t("Собрать нечего: Sonar Mix не ответил, Любимых нет"))
            }
            let have = Set(downloads.downloaded.map(\.ref)).union(downloads.progress.keys)
            let list = TravelSet.pick(wave: wave, liked: liked, hours: Double(hours), have: have)
            guard !list.isEmpty else { return router.say(t("Всё подходящее уже скачано")) }
            trip = TravelRequest(owner: owner, mix: list)
        }
    }

    /// Порции отдельной волны (плеер не трогаем), пока не наберётся `wanted` или волна не иссякнет.
    private func travelWave(_ wanted: Int, owner: RemoteLibraryScope) async -> [Track] {
        let wave = MyWave(source: MusicCore.shared, library: .shared, history: .shared, log: nil) // подбор впрок — не выдача, в журнал волны не пишем
        let mode = WaveMode.stored(settings.string("wave.mode"))
        guard var out = try? await wave.start(seed: nil, mode: mode) else { return [] }
        while out.count < wanted, !Task.isCancelled, !OfflineFlag.isOn, owner.isCurrent(),
              let more = try? await wave.more(), !more.isEmpty {
            out += more
        }
        return out
    }

    private func limitTitle(_ mb: Int) -> String {
        mb < 1024 ? t("{n} МБ", ["n": String(mb)]) : t("{n} ГБ", ["n": String(mb / 1024)])
    }

    private func done(_ text: String) {
        Haptics.success()
        router.say(text)
        Task { await refresh() }
    }

    private func refresh() async {
        let lyricsDir = lyricsDirectory
        let session = ListeningSession.current
        let files = session.owner.historyFiles
        let downloadsDir = downloads.directory
        let downloadCount = downloads.downloaded.count
        let cacheDir = TrackCache.shared.directory
        let measured = await Task.detached(priority: .utility) { () -> StorageUsage in
            var u = StorageUsage()
            var map = StorageFileMap()
            u.downloadsBytes = map.folder(downloadsDir).bytes
            u.downloads = downloadCount
            u.temporaryBytes = map.folder(WaveCache.storageDirectory).bytes
            u.temporaryBytes += map.folder(RecentCache.storageDirectory).bytes
            u.blendBytes = map.folder(BlendStitchCache.shared.directory).bytes
            u.blendBytes += map.folder(BlendAnalysisFiles.directory).bytes
            let cached = map.folder(cacheDir)
            u.trackCache = cached.count
            u.trackCacheBytes = cached.bytes
            let l = map.folder(lyricsDir)
            u.lyrics = l.count
            u.lyricsBytes = l.bytes
            for file in files { u.historyBytes += map.file(file) }
            return u
        }.value
        guard !Task.isCancelled, session == .current else { return }
        var next = measured
        next.coversBytes = Int64(URLCache.shared.currentDiskUsage)
        withAnimation(Motion.spring) { usage = next }
    }
}

/// Подписи к полосе: цвет, тип, размер — переносятся по строкам.
private struct FlowLegend: View {
    let parts: [(String, String, Color)]

    var body: some View {
        LazyVGrid(columns: [GridItem(.flexible(), alignment: .leading), GridItem(.flexible(), alignment: .leading)], spacing: 8) {
            ForEach(parts, id: \.0) { part in
                HStack(spacing: 8) {
                    Circle().fill(part.2).frame(width: 8, height: 8)
                    Text(part.0)
                        .sonarFont(.meta, weight: .medium)
                        .foregroundStyle(Theme.textSecondary)
                    Text(part.1)
                        .font(.system(size: 13).monospacedDigit())
                        .foregroundStyle(Theme.textTertiary)
                }
            }
        }
    }
}
