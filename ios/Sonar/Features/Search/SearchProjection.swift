import Foundation

/// Снимок полученных данных. Фильтры никогда не ставят запись на анализ или скачивание.
struct SearchProjection: Equatable, Sendable {
    let owner: String
    let rows: [Track]
    let filters: SearchFilters
    let source: String?
    let years: [String: Int]
    let analysisTick: Int
    let downloads: Set<String>

    @MainActor func run() async -> [SearchHit] {
        let files = DownloadStore.shared.fileSnapshot
        let cache = WaveCache.shared.fileSnapshot
        var memory: [String: SearchFilters.Analysis] = [:]
        if filters.needsAnalysis {
            for row in rows {
                if let analysis = BlendAnalysisHub.shared.peek(row.ref) {
                    memory[row.ref] = .init(bpm: analysis.bpm, key: analysis.key)
                }
            }
        }
        let ready = memory
        return await OfflineSearch.background {
            var result: [SearchHit] = []
            let folder = BlendAnalysisFiles.directory
            for hit in SearchHit.rows(rows) {
                if Task.isCancelled { return [] }
                let track = hit.track
                if let source, source != "any", ServiceRegistry.service(of: track.ref).map({ ServiceRegistry.info($0).key }) != source {
                    continue
                }
                let local = !filters.offline || files.hasAudio(track.ref) || cache.hasAudio(track.ref)
                var analysis = ready[track.ref]
                if filters.needsAnalysis, analysis == nil, let saved = BlendAnalysisFiles.read([track.ref], in: folder)[track.ref] {
                    analysis = .init(bpm: saved.bpm, key: saved.key)
                }
                let year = track.album.flatMap { years[$0.ref] }
                if filters.matches(track, albumYear: year, local: local, analysis: analysis) { result.append(hit) }
            }
            return result
        }
    }
}
