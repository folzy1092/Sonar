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
        for service in services(for: track, order: order) {
            if Task.isCancelled { return nil }
            do {
                if let found = try await twin(wanted, in: service, backend: backend) {
                    return ImportStep(index: index, status: .found, track: found)
                }
            } catch {
                if Task.isCancelled { return nil }
                CrashLog.warn("[import] поиск в \(ServiceRegistry.info(service).name): \(error.localizedDescription)")
            }
        }
        return ImportStep(index: index, status: .missing, track: nil)
    }

    /// Тот же трек в выдаче сервиса (не больше двух запросов, `TrackMatch.queries`).
    nonisolated static func twin(_ wanted: TrackMatch, in service: ServiceID, backend: any ImportBackend) async throws -> Track? {
        for query in wanted.queries {
            let found = try await backend.search(query, in: service)
            if let match = wanted.best(found, reuploads: service == .sc) { return match }
        }
        return nil
    }
}
