import SwiftUI

/// «Продолжить с ПК» и «Чарты Sonar» на Главной (этап 8, как ПК `components/HomeServer.svelte`).
struct HomeServerSection: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.scenePhase) private var scenePhase
    @State private var store = HomeServerStore.shared

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s5) {
            if let e = store.elsewhere, e.updatedAt > store.dismissedAt,
               HomeServerMath.shouldOffer(e, currentRef: engine.current?.ref, now: Int64(Date().timeIntervalSince1970 * 1000)) {
                resume(e)
            }
            if let charts = store.charts {
                let cols: [(String, [ChartTrack])] = [("Топ недели", charts.week), ("Растут", charts.rising), ("Новое в Sonar", charts.fresh)]
                    .filter { !$0.1.isEmpty }
                if !cols.isEmpty {
                    SectionTitle(t("Чарты Sonar"))
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(alignment: .top, spacing: Sp.s4) {
                            ForEach(cols, id: \.0) { title, list in column(title, list) }
                        }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .task(id: scenePhase) { if scenePhase == .active { await store.load() } }
    }

    private func resume(_ e: Elsewhere) -> some View {
        let name = HomeServerMath.deviceName(e.device)
        return HStack(spacing: Sp.s3) {
            CoverImage(url: e.state.track?.coverURL, cornerRadius: Sp.s2).frame(width: Ctl.l, height: Ctl.l)
            VStack(alignment: .leading, spacing: 1) {
                Text(t("Продолжить с {device}", ["device": name])).sonarFont(.small, weight: .semibold)
                Text("\(e.state.track?.title ?? "") · \(e.state.track?.artist ?? "")").sonarFont(.meta)
                    .foregroundStyle(Theme.textSecondary).lineLimit(1)
            }
            Spacer(minLength: 0)
            Button {
                let card = e.state.track
                let track = Track(ref: e.state.ref, title: card?.title ?? "", artist: card?.artist ?? "", artists: [], album: nil,
                                  durationMs: card?.durationMs ?? 0, coverURL: card?.coverURL, url: nil, explicit: false, available: true)
                engine.play([track], at: 0, context: t("Продолжено с {device}", ["device": name]))
                store.dismissedAt = e.updatedAt
                if let pos = e.state.positionMs, pos > 0 {
                    let ref = e.state.ref
                    Task { @MainActor in
                        // ждём, пока поток правда заиграл; успели переключить трек — позицию не переносим на чужой
                        for _ in 0 ..< 60 where engine.current?.ref == ref && (engine.isLoading || !engine.isPlaying) {
                            try? await Task.sleep(nanoseconds: 100_000_000)
                        }
                        guard engine.current?.ref == ref else { return }
                        engine.seek(to: Double(pos) / 1000)
                    }
                }
            } label: {
                Text(t("Продолжить")).sonarFont(.small, weight: .semibold)
                    .padding(.horizontal, Sp.s3).frame(height: Ctl.s)
                    .foregroundStyle(Theme.accentInk).background(Theme.accent, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.95))
            Button { store.dismissedAt = e.updatedAt } label: {
                SonarIcon(.close, size: 16).foregroundStyle(Theme.textSecondary).frame(width: Ctl.s, height: Ctl.s)
            }
            .accessibilityLabel(t("Скрыть"))
        }
        .padding(Sp.s2)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
    }

    private func column(_ title: String, _ list: [ChartTrack]) -> some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            Text(t(title)).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.textSecondary)
            ForEach(Array(list.prefix(5).enumerated()), id: \.element.ref) { i, tr in
                Button {
                    engine.play(list.map(\.track), at: i, context: t(title))
                } label: {
                    HStack(spacing: Sp.s2) {
                        Text("\(i + 1)").sonarFont(.meta).monospacedDigit().foregroundStyle(Theme.textTertiary).frame(width: 16)
                        CoverImage(url: tr.coverURL, cornerRadius: Sp.s1 + 2).frame(width: Ctl.s + Sp.s1, height: Ctl.s + Sp.s1)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(tr.title).sonarFont(.small, weight: .medium).lineLimit(1)
                            Text(tr.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                        }
                    }
                    .frame(width: Ctl.l * 5 - Sp.s2, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.98))
                .foregroundStyle(Theme.text)
            }
        }
    }
}
