import Foundation

/// Снимок строго текущего плана и двух уже доступных файлов. При замене файла редактор
/// не перепривязывает открытый черновик даже при полном совпадении метаданных песни.
struct BlendPreviewBinding: Identifiable {
    let id = UUID()
    let tool: BlendPreview
    let next: BlendNext
    let store: BlendPreviewStore
    let titleA, titleB: String
    let vocalA, vocalB: BlendVocalTiming?
    private let lease: BlendPreviewLease
    private let first, second: RenderStream.File
    private let owner: ListeningOwner

    @MainActor
    init?(_ engine: PlaybackEngine, next: BlendNext, a: BlendAnalysis, b: BlendAnalysis) {
        let owner = ListeningOwner.current
        guard let lease = engine.previewLease(next, owner: owner),
              let directory = owner.directory(in: ListeningOwner.root),
              let store = try? BlendPreviewStore(lease.address, directory: directory),
              let first = TransitionClipSession.file(next.from), let second = TransitionClipSession.file(next.to) else { return nil }
        let tool = BlendPreview(plan: next.plan, bpmA: a.bpm, bpmB: b.bpm, durationA: a.durationMs,
                                durationB: b.durationMs, stableA: a.gridStable, stableB: b.gridStable, directReturn: engine.directBlendReturn)
        guard tool.clip(nil) != nil else { return nil }
        self.tool = tool
        self.next = next
        self.store = store
        self.lease = lease
        self.first = first
        self.second = second
        self.owner = owner
        titleA = engine.tracks[lease.address.a.index].title
        titleB = engine.tracks[lease.address.b.index].title
        vocalA = engine.vocals(next.from, durationMs: a.durationMs)?.timing
        vocalB = engine.vocals(next.to, durationMs: b.durationMs)?.timing
    }

    @MainActor
    func valid(_ engine: PlaybackEngine, files: Bool = false) -> Bool {
        guard engine.previewLease(next, owner: owner) == lease else { return false }
        return !files || (owner == ListeningOwner.current && TransitionClipSession.file(next.from) == first &&
            TransitionClipSession.file(next.to) == second && first.isCurrent() && second.isCurrent())
    }

    @MainActor
    func edition(_ engine: PlaybackEngine) async throws -> String {
        var firstDigest: String?
        return try await lease.edition(tool, current: { valid(engine, files: true) ? lease : nil }, read: { head in
            let file = head ? first : second
            if !head, first == second, let firstDigest { return firstDigest }
            let value = try await BlendRecipe.fileDigest(file.url, bytes: file.bytes)
            if head { firstDigest = value }
            return value
        })
    }
}
