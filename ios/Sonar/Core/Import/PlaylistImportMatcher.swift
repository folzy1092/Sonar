import Foundation

// Сверка пары одного трека при переносе по ссылке — порт `import_match` / `keeps_own` / `own_service` из
// `windows/src-tauri/src/services/import.rs` и `search_twin` из `services/fallback.rs` — **менять в обоих местах** (и в Android `core/importer/PlaylistImportMatcher.kt`).
// Сама оценка «название / исполнитель / длительность» — `TrackMatch` (`Matching.swift`, порт `providers/matching.rs`):
// длительность ±3 с, исполнитель совпадает, название ≥ 0.9, «версии» (remix, live, sped up…) те же. Лучше «не нашёлся»,
// чем чужая версия.

enum ImportMatcher {
    /// Играет ли трек в Sonar сам (его сервис ищет и отдаёт поток) — тогда пару искать не нужно. Spotify (без потока),
    /// убранный VK и свои файлы — ищутся.
    nonisolated static func keepsOwn(_ ref: String) -> Bool {
        guard let parsed = ServiceRegistry.parse(ref: ref), parsed.kind == .track, parsed.info.id != .local else { return false }
        return FallbackPlan.canBackUp(parsed.info)
    }

    /// Сервис трека-источника (неизвестные ref — nil): в нём пару не ищем.
    nonisolated static func ownService(_ ref: String) -> ServiceID? {
        ServiceRegistry.parse(ref: ref).flatMap { $0.kind == .track ? $0.info.id : nil }
    }

    /// Где искать пару: сервисы порядка без сервиса самого трека; у трека без сервиса — все.
    nonisolated static func services(for track: Track, order: [ServiceID]) -> [ServiceID] {
        guard let from = ownService(track.ref) else { return order }
        return FallbackPlan.candidates(order: order, from: from, skip: [])
    }

    /// Пара одного трека: свой сервис играет — он сам; иначе первый найденный по порядку сервисов.
    /// Сбой сети или ключей одного сервиса — пробуем следующий.
    nonisolated static func match(_ track: Track, index: Int, order: [ServiceID], backend: any ImportBackend) async -> ImportStep? {
        // остановленный импорт больше не ищет (`cancelled(job)` на ПК)
        if Task.isCancelled { return nil }
        if keepsOwn(track.ref) { return ImportStep(index: index, status: .kept, track: track) }
        let wanted = TrackMatch.from(track)
        var alternatives: [Track] = []
        var seen = Set<String>()
        for service in services(for: track, order: order) {
            if Task.isCancelled { return nil }
            do {
                for query in wanted.queries {
                    if Task.isCancelled { return nil }
                    let results = try await backend.search(query, in: service)
                    if Task.isCancelled { return nil }
                    // Флаг explicit сверяем только при автоматическом переносе. В резерве
                    // часть сервисов не отдаёт признак, и это не должно обрывать звук.
                    let candidates = results.filter { item in
                        guard keepsOwn(item.ref), ownService(item.ref) == service else { return false }
                        // Apple's metadata contract has no explicit flag; don't invent a clean edition.
                        return (track.ref.hasPrefix("catalog:apple:") || track.ref.hasPrefix("catalog:apple-file:") || track.ref.hasPrefix("am:") || track.ref.hasPrefix("amfile:") || track.ref.hasPrefix("catalog:vk-file:")) || item.explicit == track.explicit
                    }
                    let found = wanted.best(candidates, reuploads: service == .sc)
                    for item in results where alternatives.count < PlaylistImport.searchLimit {
                        if item.available, item.ref != found?.ref, ownService(item.ref) == service, keepsOwn(item.ref), seen.insert(item.ref).inserted {
                            alternatives.append(item)
                        }
                    }
                    if let found {
                        alternatives.removeAll { $0.ref == found.ref }
                        return ImportStep(index: index, status: .found, track: found, alternatives: alternatives)
                    }
                }
            } catch {
                if Task.isCancelled { return nil }
                CrashLog.warn("[import] поиск в \(ServiceRegistry.info(service).name): \(error.localizedDescription)")
            }
        }
        return ImportStep(index: index, status: .missing, track: nil, alternatives: alternatives)
    }
}
