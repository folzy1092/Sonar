import UIKit

/// Загрузчик обложек (FIXES Э5б §5.1): вместо голого `AsyncImage`, который качал полный 500×500 и забывал картинку,
/// как только строка ушла с экрана.
/// - память: `NSCache` уже декодированных картинок под размер блока — вернулся к строке, обложка на месте сразу;
/// - диск: `URLCache.shared` (потолок — «Хранилище» → `storage.covers_limit_mb`, там же «Очистить»); в офлайне — только
///   то, что уже лежит в нём, без запросов (и без счётчика заблокированных);
/// - ссылка под размер блока (`CoverSize.sized`), уменьшенной нет (404 и т. п.) — один раз исходная; не вышло —
///   ключ помнится до конца сессии, второй раз не просим. Промах дискового кэша в офлайне не считается;
/// - декод вне главного потока (`byPreparingThumbnail`), одна загрузка на ключ, сколько бы строк ни ждали;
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
    private var inflight: [String: Task<UIImage?, Never>] = [:]
    private var failed = Set<String>()
    private var queue: [(url: URL, px: Int)] = []
    private var prefetchRunning = 0

    init(session: URLSession? = nil, cache: URLCache = .shared) {
        // ~ три экрана строк крупных обложек; NSCache сам отдаёт память под давлением системы
        memory.totalCostLimit = 48 * 1024 * 1024
        self.cache = cache
        // у `.default` дисковый кэш — `URLCache.shared`: его потолок и очистка — в «Хранилище»
        self.session = session ?? URLSession(configuration: Net.configuration(.default))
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

    /// Картинка для блока `px`; `nil` — не загрузилась (заглушка). Отмена ожидающей задачи не отменяет общую загрузку:
    /// её могут ждать другие строки.
    func image(_ url: URL, px: Int) async -> UIImage? {
        let sized = Self.request(url, px: px)
        let key = Self.key(sized, px: px)
        if let hit = memory.object(forKey: key as NSString) { return hit }
        let cacheOnly = !url.isFileURL && OfflineFlag.isOn
        // После возврата сети не ждать старое чтение только с диска — у него мог быть промах.
        let requestKey = cacheOnly ? "offline|\(key)" : key
        let task: Task<UIImage?, Never>? = lock.withLock {
            if !cacheOnly, failed.contains(key) { return nil }
            if let running = inflight[requestKey] { return running }
            let task = Task.detached(priority: .userInitiated) { [self] in
                var image = await load(sized, px: px, cacheOnly: cacheOnly)
                if image == nil, sized != url { image = await load(url, px: px, cacheOnly: cacheOnly) }
                if let image {
                    let cost = Int(image.size.width * image.size.height * image.scale * image.scale * 4)
                    memory.setObject(image, forKey: key as NSString, cost: cost)
                }
                lock.withLock {
                    inflight[requestKey] = nil
                    if image == nil, !cacheOnly, !OfflineFlag.isOn { failed.insert(key) }
                }
                return image
            }
            inflight[requestKey] = task
            return task
        }
        return await task?.value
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
        while let next: (url: URL, px: Int) = lock.withLock({
            guard prefetchRunning < Self.prefetchSlots, !queue.isEmpty else { return nil }
            prefetchRunning += 1
            return queue.removeLast()
        }) {
            Task.detached(priority: .utility) { [self] in
                _ = await image(next.url, px: next.px)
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
        guard let data = await bytes(url, cacheOnly: cacheOnly) else { return nil }
        guard let image = UIImage(data: data) else { return nil }
        // декод под размер блока: картинка крупнее нужного не держит лишнюю память
        let side = CGFloat(px)
        let ratio = image.size.width / max(image.size.height, 1)
        let target = ratio >= 1 ? CGSize(width: side * ratio, height: side) : CGSize(width: side, height: side / ratio)
        if image.size.width * image.scale > target.width * 1.2 {
            return await image.byPreparingThumbnail(ofSize: target) ?? image
        }
        return await image.byPreparingForDisplay() ?? image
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
