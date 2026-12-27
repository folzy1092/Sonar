import UIKit

/// Загрузчик обложек (FIXES Э5б §5.1): вместо голого `AsyncImage`, который качал полный 500×500 и забывал картинку,
/// как только строка ушла с экрана.
/// - память: `NSCache` уже декодированных картинок под размер блока — вернулся к строке, обложка на месте сразу;
/// - диск: `URLCache.shared` (потолок — «Хранилище» → `storage.covers_limit_mb`, там же «Очистить»); в офлайне — только
///   то, что уже лежит в нём, без запросов (и без счётчика заблокированных);
/// - ссылка под размер блока (`CoverSize.sized`), уменьшенной нет (404 и т. п.) — один раз исходная; не вышло —
///   ключ помнится до конца сессии, второй раз не просим. Промах дискового кэша в офлайне не считается;
/// - декод вне главного потока через ImageIO, одна загрузка на ключ, сколько бы строк ни ждали;
/// - подгрузка заранее (`prefetch`) — своя очередь на `prefetchSlots` загрузок: новые просьбы вытесняют старые, ещё не
///   начатые, — пролистанное быстро не держит сеть, строки на экране не ждут за ним.
/// Сеть — только через `Net.configuration` (в офлайне её закрывает `OfflineGuard`); локальные файлы читаются с диска.
final class ImageLoader: @unchecked Sendable {
    static let shared = ImageLoader()
    /// Сколько обложек подгрузки заранее качается одновременно и сколько ждёт в очереди.
    static let prefetchSlots = 4
    static let prefetchQueueMax = 30

    private let memory = NSCache<NSString, UIImage>()
    private let session: URLSession
    private let cache: URLCache
    private let lock = NSLock()
    private struct Flight {
        let id: UUID
        let task: Task<UIImage?, Never>
        let generation: Int
        var waiters: [UUID: Bool] // true — видимая строка, false — упреждающая загрузка
    }
    private var inflight: [String: Flight] = [:]
    private var generation = 0
    private var observer: NSObjectProtocol?
    private var failed = Set<String>()
    private var portraitRetries: [String: TimeInterval] = [:]
    private var queue: [(url: URL, px: Int)] = []
    private var prefetchRunning = 0

    init(session: URLSession? = nil, cache: URLCache = .shared) {
        // ~ три экрана строк крупных обложек; NSCache сам отдаёт память под давлением системы
        memory.totalCostLimit = 32 * 1024 * 1024
        memory.countLimit = 512
        self.cache = cache
        // у `.default` дисковый кэш — `URLCache.shared`: его потолок и очистка — в «Хранилище»
        self.session = session ?? URLSession(configuration: Net.configuration(.default))
        observer = NotificationCenter.default.addObserver(forName: UIApplication.didReceiveMemoryWarningNotification,
                                                          object: nil, queue: nil) { [weak self] _ in
            self?.discardDecoded()
        }
    }

    deinit {
        if let observer { NotificationCenter.default.removeObserver(observer) }
    }

    /// На экране изображение удерживает сама строка. Старые ответы могут закончить
    /// выдачу видимым строкам, но не должны заполнить очищенный кэш.
    func discardDecoded() {
        let cancelled = lock.withLock {
            generation &+= 1
            queue.removeAll()
            memory.removeAllObjects()
            let stale = inflight.filter { !$0.value.waiters.values.contains(true) }
            for key in stale.keys { inflight.removeValue(forKey: key) }
            return stale.values.map(\.task)
        }
        for task in cancelled { task.cancel() }
    }

    /// Ключ кэша: адрес картинки (уже под размер) и сторона в пикселях.
    static func key(_ url: URL, px: Int) -> String { "\(px)|\(url.absoluteString)" }

    /// Ссылка, которую качаем для блока `px`: у сетевой — уменьшенная копия, локальный файл — как есть.
    static func request(_ url: URL, px: Int) -> URL {
        guard !url.isFileURL else { return url }
        return URL(string: CoverSize.sized(url.absoluteString, px: px)) ?? url
    }

    /// Уже в памяти — без ожидания (строка рисуется сразу, без появления).
    func cached(_ url: URL, px: Int) -> UIImage? {
        memory.object(forKey: Self.key(Self.request(url, px: px), px: px) as NSString)
    }

    /// Отмена ожидания одной строки не мешает соседней строке с той же обложкой.
    func image(_ url: URL, px: Int) async -> UIImage? {
        await image(url, px: px, prefetch: nil)
    }

    /// A temporarily unavailable verified portrait must not stay failed for the whole session.
    /// Only the portrait path can unlock its own negative entry, at most once per minute.
    /// Normal success still uses the shared decoded cache and coalesced image flight.
    func retryFriendPortrait(_ url: URL, px: Int) async -> UIImage? {
        guard !Task.isCancelled, px > 0 else { return nil }
        if !OfflineFlag.isOn {
            let key = Self.key(Self.request(url, px: px), px: px)
            let now = ProcessInfo.processInfo.systemUptime
            lock.withLock {
                guard failed.contains(key) else { return }
                if let last = portraitRetries[key], now - last < 60 { return }
                if portraitRetries.count >= 128 { portraitRetries = portraitRetries.filter { now - $0.value < 60 } }
                guard portraitRetries.count < 128 else { return }
                portraitRetries[key] = now
                failed.remove(key)
            }
        }
        return await image(url, px: px)
    }

    private func image(_ url: URL, px: Int, prefetch: Int?) async -> UIImage? {
        guard !Task.isCancelled, px > 0 else { return nil }
        let sized = Self.request(url, px: px)
        let key = Self.key(sized, px: px)
        if let hit = memory.object(forKey: key as NSString) { return hit }
        let cacheOnly = !url.isFileURL && OfflineFlag.isOn
        let requestKey = cacheOnly ? "offline|\(key)" : key
        let waiter = UUID()
        let task: Task<UIImage?, Never>? = lock.withLock {
            if let prefetch, generation != prefetch { return nil }
            if !cacheOnly, failed.contains(key) { return nil }
            if let running = inflight[requestKey] {
                inflight[requestKey]?.waiters[waiter] = prefetch == nil
                return running.task
            }
            if let hit = memory.object(forKey: key as NSString) { return Task { hit } }
            let id = UUID()
            let task = Task.detached(priority: prefetch == nil ? .userInitiated : .utility) { [self] in
                var image = await load(sized, px: px, cacheOnly: cacheOnly)
                if image == nil, sized != url, !Task.isCancelled {
                    image = await load(url, px: px, cacheOnly: cacheOnly)
                }
                lock.withLock {
                    guard let flight = inflight[requestKey], flight.id == id else { return }
                    inflight[requestKey] = nil
                    guard flight.generation == generation, !Task.isCancelled else { return }
                    if let image, let decoded = image.cgImage {
                        memory.setObject(image, forKey: key as NSString, cost: decoded.bytesPerRow * decoded.height)
                    } else if !cacheOnly, !OfflineFlag.isOn {
                        failed.insert(key)
                    }
                }
                return image
            }
            inflight[requestKey] = Flight(id: id, task: task, generation: generation, waiters: [waiter: prefetch == nil])
            return task
        }
        guard let task else { return nil }
        return await withTaskCancellationHandler {
            let value = await task.value
            return Task.isCancelled ? nil : value
        } onCancel: { [self] in
            let abandoned: Task<UIImage?, Never>? = lock.withLock {
                guard inflight[requestKey]?.waiters.removeValue(forKey: waiter) != nil,
                      inflight[requestKey]?.waiters.isEmpty == true else { return nil }
                return inflight.removeValue(forKey: requestKey)?.task
            }
            abandoned?.cancel()
        }
    }

    /// Подгрузка заранее: обложки строк, которые вот-вот покажутся. В офлайне — не нужна (с диска и так быстро).
    func prefetch(_ urls: [URL], px: Int) {
        guard !OfflineFlag.isOn else { return }
        let fresh = urls.filter { cached($0, px: px) == nil }
        guard !fresh.isEmpty else { return }
        lock.withLock {
            let keys = Set(fresh.map { Self.key($0, px: px) })
            queue.removeAll { keys.contains(Self.key($0.url, px: $0.px)) }
            queue.append(contentsOf: fresh.map { (url: $0, px: px) })
            if queue.count > Self.prefetchQueueMax { queue.removeFirst(queue.count - Self.prefetchQueueMax) }
        }
        pump()
    }

    /// Запустить из очереди подгрузки столько, сколько свободно слотов. Свежие просьбы — первыми.
    private func pump() {
        while let next: (url: URL, px: Int, generation: Int) = lock.withLock({
            guard prefetchRunning < Self.prefetchSlots, !queue.isEmpty else { return nil }
            prefetchRunning += 1
            let item = queue.removeLast()
            return (item.url, item.px, generation)
        }) {
            Task.detached(priority: .utility) { [self] in
                _ = await image(next.url, px: next.px, prefetch: next.generation)
                lock.withLock { prefetchRunning -= 1 }
                pump()
            }
        }
    }

    /// У адреса своего аватара нет версии. Используем срок HTTP-кэша, без запоминания
    /// изображения или ошибки на всю сессию, чтобы при следующем открытии можно было повторить запрос.
    func profileAvatar(_ url: URL, px: Int) async -> UIImage? {
        await load(url, px: px, cacheOnly: OfflineFlag.isOn)
    }

    private func load(_ url: URL, px: Int, cacheOnly: Bool) async -> UIImage? {
        guard !Task.isCancelled, let data = await bytes(url, cacheOnly: cacheOnly) else { return nil }
        return await CoverDecoder.shared.image(data, px: px)
    }

    private func bytes(_ url: URL, cacheOnly: Bool) async -> Data? {
        if url.isFileURL { return try? Data(contentsOf: url) }
        // офлайн: только из дискового кэша, мимо сторожа — промах не считается заблокированным запросом
        if cacheOnly || OfflineFlag.isOn { return cache.cachedResponse(for: URLRequest(url: url))?.data }
        guard let reply = try? await session.data(from: url),
              let http = reply.1 as? HTTPURLResponse, (200 ..< 300).contains(http.statusCode)
        else { return nil }
        return reply.0
    }
}
