import Foundation
import Network
import Observation

// Android — core/downloads/NetworkStatus.kt, менять в обоих местах (только комментарий, код не менялся).
// Android — playback/WaveCache.kt и playback/WaveCachePlan.kt (план — `WaveCachePlan` в PlayerExtras.swift), менять в обоих местах.
/// Сеть телефона: есть ли связь и безлимитная ли она (Wi‑Fi — не «дорогая» и не «экономия трафика»).
@MainActor
@Observable
final class NetworkStatus {
    static let shared = NetworkStatus()

    private(set) var isOnline = true
    private(set) var isUnmetered = false

    @ObservationIgnored private let monitor = NWPathMonitor()
    /// Кто ждёт смены сети (кэш волны).
    @ObservationIgnored var onChange: (@MainActor () -> Void)?

    init() {
        Self.start(monitor) { [weak self] online, unmetered in
            Task { @MainActor in self?.update(online: online, unmetered: unmetered) }
        }
    }

    private func update(online: Bool, unmetered: Bool) {
        guard online != isOnline || unmetered != isUnmetered else { return }
        isOnline = online
        isUnmetered = unmetered
        onChange?()
    }

    /// Вне главного актора: монитор зовёт обработчик со своей очереди, замыкание с главного актора упало
    /// бы на проверке изоляции.
    nonisolated private static func start(_ monitor: NWPathMonitor, _ handler: @escaping @Sendable (Bool, Bool) -> Void) {
        monitor.pathUpdateHandler = { path in
            let online = path.status == .satisfied
            handler(online, online && !path.isExpensive && !path.isConstrained)
        }
        monitor.start(queue: DispatchQueue(label: "com.folzy.sonar.network"))
    }
}

/// Волна без сети (`storage.wave_offline`): на Wi‑Fi следующие 15 треков волны подкачиваются в кэш
/// (Caches/Sonar/WaveCache — в бэкап не идёт, iOS может почистить при нехватке места), без сети плеер играет
/// их оттуда. Качает так же, как «Скачать» (`DownloadStore` — файл; HLS SoundCloud склеивается), по два за раз. Сыгранное и ушедшее из «Далее» удаляется. План — `WaveCachePlan`.
@MainActor
final class WaveCache {
    static let shared: WaveCache = {
        let cache = WaveCache()
        DownloadStore.Group.shared.attach(cache.store, as: .wave)
        return cache
    }()

    private let store: DownloadStore
    private let network = NetworkStatus.shared
    /// Что ещё скачать, по порядку.
    private var queue: [Track] = []
    /// Уже пробовали в эту сессию — не повторять (HLS без файла, ошибки).
    private var attempted: Set<String> = []
    private var pump: Task<Void, Never>?
    private var lastUpcoming: [Track] = []
    private var lastCurrent: Track?
    private var lastEnabled = false
    private var hasRetentionPolicy = false
    private var renderPins: Set<String> = []
    private var releasedPinsNeedPrune = false

    nonisolated static var storageDirectory: URL {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("Sonar/WaveCache", isDirectory: true)
    }

    init() {
        store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: Self.storageDirectory) {
            NetworkStatus.shared.isUnmetered
        }
        store.waitForDisk = false
        network.onChange = { [weak self] in self?.reapply() }
    }

    func suspendForOffline() { store.suspendForOffline() }

    func audioWaiting(_ waiting: Bool) { store.audioWaiting(waiting) }

    var isOnline: Bool { network.isOnline }

    var renderRefs: Set<String> { Set(store.downloaded.map(\.ref)) }

    /// Only actual cache-owned files from the live graph slots, not other stores
    /// containing the same ref. Called on control-side exact slot membership changes.
    func setRenderFiles(_ files: [DownloadStore.SingleOutputAuthorization]) {
        let next = Set(files.compactMap { file in store.localURL(file.ref) == file.url ? file.ref : nil })
        guard next != renderPins else { return }
        let released = !renderPins.subtracting(next).isEmpty
        renderPins = next
        if released, hasRetentionPolicy { releasedPinsNeedPrune = true; flushReleasedRenderPins() }
    }

    func flushReleasedRenderPins() {
        guard releasedPinsNeedPrune, !OfflineFlag.isOn else { return }
        prune()
    }

    func renderFile(_ ref: String) -> DownloadStore.SingleOutputAuthorization? {
        store.singleOutputAuthorization(ref: ref)
    }

    func retainsRenderAuthorization(_ file: DownloadStore.SingleOutputAuthorization) -> Bool {
        store.retainsRenderAuthorization(file)
    }

    func localURL(_ ref: String) -> URL? {
        store.localURL(ref)
    }

    func localCover(_ url: String) -> URL? {
        store.localCover(url)
    }

    /// Трек в кэше волны (без проверки файла — для фильтров офлайна).
    func has(_ ref: String) -> Bool {
        store.isDownloaded(ref)
    }

    /// Что лежит в кэше волны — для офлайн-главной.
    var tracks: [Track] { store.downloaded }

    /// Проверка доступности из фонового поиска без обращения к состоянию кэша на каждую запись.
    var fileSnapshot: DownloadStore.FileSnapshot { store.fileSnapshot }

    func quality(_ ref: String) -> String? {
        store.quality(ref).map { "\($0) · офлайн" }
    }

    /// Сколько места занято (для Хранилища).
    var totalBytes: Int64 { store.totalBytes }

    /// Плеер зовёт при смене трека и догрузке волны. Не волна — ничего (кэш ждёт следующей волны);
    /// выключено — очистить.
    func update(upcoming: [Track], current: Track?, isWave: Bool, enabled: Bool) {
        guard isWave || !enabled else { return }
        // офлайн: ни подкачки, ни чистки — сыгранное ещё пригодится без сети
        guard !OfflineFlag.isOn else { return }
        lastUpcoming = upcoming
        lastCurrent = current
        lastEnabled = enabled
        hasRetentionPolicy = true
        let plan = prune()
        let byRef = Dictionary(upcoming.map { ($0.ref, $0) }, uniquingKeysWith: { first, _ in first })
        queue = plan.fetch.compactMap { byRef[$0] }
        startPump()
    }

    @discardableResult
    private func prune() -> WaveCachePlan.Plan {
        releasedPinsNeedPrune = false
        let plan = WaveCachePlan.plan(upcoming: lastUpcoming.map(\.ref), current: lastCurrent?.ref,
                                      cached: Set(store.downloaded.map(\.ref)),
                                      downloaded: Set(DownloadStore.shared.downloaded.map(\.ref)),
                                      attempted: attempted, enabled: lastEnabled, pinned: renderPins)
        for ref in plan.evict { store.remove(ref) }
        return plan
    }

    /// Сеть сменилась (пришёл Wi‑Fi) — продолжить с тем же «Далее».
    func resume() { store.resume() }

    private func reapply() {
        store.resume()
        guard lastEnabled else { flushReleasedRenderPins(); return }
        update(upcoming: lastUpcoming, current: lastCurrent, isWave: true, enabled: true)
    }

    /// Качать по `parallel` за раз и только на безлимитной сети; ушли с Wi‑Fi — ждать.
    private func startPump() {
        guard pump == nil, !queue.isEmpty else { return }
        pump = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, self.step() else { return }
                try? await Task.sleep(for: .seconds(2))
            }
        }
    }

    /// Шаг подкачки: false — очередь пуста, подкачка закончилась.
    private func step() -> Bool {
        guard !queue.isEmpty else {
            pump = nil
            return false
        }
        if network.isUnmetered, !OfflineFlag.isOn {
            while store.progress.count < WaveCachePlan.parallel, !queue.isEmpty {
                let track = queue.removeFirst()
                attempted.insert(track.ref)
                store.download(track)
            }
        }
        return true
    }
}
