import SwiftUI

/// Анализ, состояние перехода и память очереди для разработчиков.
struct BlendDebugCard: View {
    @Environment(PlaybackEngine.self) private var engine
    private var hub: BlendAnalysisHub { .shared }

    var body: some View {
        let blend = engine.blend
        let stats = hub.stats()
        VStack(alignment: .leading, spacing: 8) {
            Text(t("Отладочная панель"))
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(Theme.textSecondary)
            if let track = engine.current { row(t("Отладка::сейчас"), trackLine(track)) }
            if let track = engine.upNext.first { row(t("Отладка::следующий"), trackLine(track)) }
            row(t("Отладка::переход"), t(BlendView.phaseText(blend.phase)) + " · "
                + t("фаза {ms} мс", ["ms": "\(Int(blend.phaseErrMs.rounded()))"]))
            row(t("Отладка::память"), t("анализов {ready} · в очереди {waiting} · считается {running} · ошибок {failed} · посчитано {computed}", [
                "ready": "\(stats.ready)", "waiting": "\(stats.waiting)", "running": "\(stats.running)",
                "failed": "\(stats.failed)", "computed": "\(stats.computed)",
            ]))
            if let a = engine.current, let b = engine.upNext.first,
               let hint = blend.plainTransitionHint(a.ref, b.ref) {
                row(t("Отладка::переход"), t(hint))
            }
            if let next = blend.next {
                row(t("Отладка::план"), t(BlendView.kindText(next.plan.kind).name) + " · "
                    + t("момент {rank} из {total}", ["rank": "\(next.rank)", "total": "\(next.total)"]))
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    private func trackLine(_ track: Track) -> String {
        let line: String
        if let analysis = hub.peek(track.ref) {
            line = BlendView.analysisLine(analysis)
        } else {
            switch hub.state(track.ref) {
            case .pending: line = t("считается…")
            case .failed: line = hub.failure(track.ref) ?? t("анализ не удался")
            default: line = t("нет анализа")
            }
        }
        return "\(track.artist) — \(track.title)\n\(line)"
    }

    private func row(_ title: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(Theme.textSecondary)
            Text(value)
                .font(.system(size: 12).monospacedDigit())
                .foregroundStyle(Theme.text)
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
        }
    }
}
