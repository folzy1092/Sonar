import Foundation

/// Цвета следуют за тем же источником, что и обложка плеера. Загрузчик картинок может закончить
/// общую загрузку уже после отмены этого запроса, в том числе когда снова выбрана та же ссылка.
@MainActor
final class CoverPaletteLoader {
    private var current: URL?
    private var cache: [URL: CoverSample] = [:]
    private var task: Task<Void, Never>?

    @discardableResult
    func follow(_ source: URL?, retryPending: Bool = false, sample: @escaping @MainActor (URL) async -> CoverSample?,
                apply: @escaping @MainActor (CoverSample?) -> Void) -> Task<Void, Never>? {
        guard current != source || (retryPending && task != nil) else { return task }
        current = source
        task?.cancel()
        task = nil
        guard let source else {
            apply(nil)
            return nil
        }
        if let known = cache[source] {
            apply(known)
            return nil
        }
        // Не держим в интерфейсе цвет предыдущего трека до прихода новой картинки.
        apply(nil)
        task = Task { [weak self] in
            guard !Task.isCancelled else { return }
            let result = await sample(source)
            guard !Task.isCancelled, let self, current == source else { return }
            task = nil
            guard let result else {
                // Например, промах дискового кэша. Ту же ссылку можно запросить после возврата сети.
                current = nil
                return
            }
            if cache.count >= 300 { cache.removeAll(keepingCapacity: true) }
            cache[source] = result
            apply(result)
        }
        return task
    }
}
