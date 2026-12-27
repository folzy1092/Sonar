// Android — features/home/HomeServerSection.kt, менять в обоих местах.
import SwiftUI

/// Строка колонки чартов: трек, плейлист, исполнитель или альбом.
private struct ChartRow: Identifiable {
    var id: String
    var title: String
    var sub: String
    var cover: String?
    var round = false
    var open: () -> Void
}

/// «Продолжить с ПК» и «Чарты Sonar» на Главной (этап 8, как ПК `components/HomeServer.svelte` + `SonarCharts.svelte`):
/// колонки «Треки · Плейлисты · Исполнители · Альбомы», пустые не показываем.
struct HomeServerSection: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.scenePhase) private var scenePhase
    @State private var store = HomeServerStore.shared
    @State private var community = CommunityStore.shared
    @State private var openingArtist = false
    @State private var resuming = false
    private static let perColumn = 5

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s5) {
            if !PrivateSession.shared.active, let e = store.elsewhere, e.updatedAt > store.dismissedAt,
               HomeServerMath.shouldOffer(e, currentRef: engine.current?.ref, now: Int64(Date().timeIntervalSince1970 * 1000)) {
                resume(e)
            }
            let cols = columns
            if !cols.isEmpty {
                SectionTitle(t("Чарты Sonar"))
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(alignment: .top, spacing: Sp.s4) {
                        ForEach(cols, id: \.0) { title, rows in column(title, rows) }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            await store.load()
            if store.charts != nil { await community.loadPlaylists() }
        }
    }

    private func resume(_ e: Elsewhere) -> some View {
        let name = HomeServerMath.deviceName(e.device)
        let queueLen = e.handoffPlan.refs.count
        var sub = "\(e.state.track?.title ?? "") · \(e.state.track?.artist ?? "")"
        if queueLen > 1 {
            sub += " · " + t("{n} {word} в очереди", ["n": "\(queueLen)", "word": tn(queueLen, "трек", "трека", "треков")])
        }
        return HStack(spacing: Sp.s3) {
            // обложка и подпись — тоже «Продолжить» (NOT_AI №28: выглядит нажимаемым — нажимается)
            Button { Task { await continueFrom(e, device: name) } } label: {
                HStack(spacing: Sp.s3) {
                    CoverImage(url: e.state.track?.coverURL, cornerRadius: Sp.s2).frame(width: Ctl.l, height: Ctl.l)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(t("Продолжить с {device}", ["device": name])).sonarFont(.small, weight: .semibold)
                        Text(sub).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.98))
            .foregroundStyle(Theme.text)
            .disabled(resuming)
            .accessibilityLabel(t("Продолжить с {device}", ["device": name]))
            Button { Task { await continueFrom(e, device: name) } } label: {
                Text(t("Продолжить")).sonarFont(.small, weight: .semibold)
                    .padding(.horizontal, Sp.s3).frame(height: Ctl.s)
                    .foregroundStyle(Theme.accentInk).background(Theme.accent, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.95))
            .disabled(resuming)
            .opacity(resuming ? 0.6 : 1)
            Button { store.dismissedAt = e.updatedAt } label: {
                SonarIcon(.close, size: 16).foregroundStyle(Theme.textSecondary).frame(width: Ctl.s, height: Ctl.s)
            }
            .accessibilityLabel(t("Скрыть"))
        }
        .padding(Sp.s2)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: Sp.s4, style: .continuous))
    }

    /// Очередь с другого устройства (до 200 треков, `QueueHandoff`) с того же места; не влезло — тост «и ещё N».
    private func continueFrom(_ e: Elsewhere, device name: String) async {
        guard !resuming, let mark = PrivateSession.shared.mark else { return }
        resuming = true
        defer { resuming = false }
        let playing = engine.current?.ref
        let q = await store.handoffQueue(e)
        // пока ждали сервисы, включили своё (в том числе запустили Sonar Mix) или скрыли плашку — чужая очередь не перебивает
        guard PrivateSession.shared.publicSince(mark), engine.current?.ref == playing, !engine.waveLoading, store.dismissedAt < e.updatedAt else { return }
        engine.play(q.tracks, at: q.index, context: t("Продолжено с {device}", ["device": name]))
        store.dismissedAt = e.updatedAt
        if q.plan.more > 0 {
            let n = q.plan.more
            router.say(t("Перенесена часть очереди, ещё {n} {word} на {device}",
                         ["n": "\(n)", "word": tn(n, "трек", "трека", "треков"), "device": name]))
        }
        guard let pos = e.state.positionMs, pos > 0 else { return }
        let ref = e.state.ref
        // ждём, пока поток правда заиграл; успели переключить трек — позицию не переносим на чужой
        for _ in 0 ..< 60 where engine.current?.ref == ref && (engine.isLoading || !engine.isPlaying) {
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        guard PrivateSession.shared.publicSince(mark), engine.current?.ref == ref else { return }
        engine.seek(to: Double(pos) / 1000)
    }

    private func listeners(_ n: Int) -> String { "\(n) \(tn(n, "слушатель", "слушателя", "слушателей"))" }

    private var columns: [(String, [ChartRow])] {
        guard let charts = store.charts else { return [] }
        // как ПК: в очередь — вся неделя, контекст «Топ недели»
        let week = charts.week
        let tracks = week.prefix(Self.perColumn).enumerated().map { i, tr in
            ChartRow(id: tr.ref, title: tr.title, sub: "\(tr.artist) · \(listeners(tr.listeners))", cover: tr.coverURL) { [engine] in
                engine.play(week.map(\.track), at: i, context: t("Топ недели"), tapped: true)
            }
        }
        let playlists = (community.playlists ?? []).prefix(Self.perColumn).map { p in
            let owner = p.owner.map { $0.displayName.isEmpty ? $0.username : $0.displayName } ?? "Sonar"
            return ChartRow(id: p.code, title: p.title,
                            sub: "\(owner) · \(p.trackCount) \(tn(p.trackCount, "трек", "трека", "треков"))", cover: p.covers.first) {
                router.push(.sharedList(code: p.code), on: chrome.tab, chrome: chrome)
            }
        }
        // карточку трека iPhone достаёт только у SoundCloud и Яндекса (`MusicCore.track(ref:)`) — прочих не показываем
        let artists = charts.artists.filter { a in
            guard let ref = a.trackRef else { return false }
            let service = ServiceRegistry.service(of: ref)
            return service == .sc || service == .ym
        }.prefix(Self.perColumn).map { a in
            ChartRow(id: a.name, title: a.name, sub: listeners(a.listeners), cover: a.coverURL, round: true) { openArtist(a) }
        }
        let albums = charts.albums.prefix(Self.perColumn).map { a in
            ChartRow(id: a.ref, title: a.title, sub: a.artist, cover: a.coverURL) {
                router.push(.album(ref: a.ref, title: a.title), on: chrome.tab, chrome: chrome)
            }
        }
        return [(t("Треки"), tracks), (t("Плейлисты"), Array(playlists)), (t("Исполнители"), Array(artists)), (t("Альбомы"), Array(albums))]
            .filter { !$0.1.isEmpty }
    }

    /// Страница исполнителя — по артисту его самого слушаемого трека; не узнали — играем этот трек.
    private func openArtist(_ a: ChartArtist) {
        guard let trackRef = a.trackRef, !openingArtist else { return }  // повторный тап на медленной сети — не стопка экранов
        openingArtist = true
        Task { @MainActor in
            defer { openingArtist = false }
            let track = await MusicCore.shared.track(ref: trackRef)
            if let ref = HomeServerMath.artistRef(track, name: a.name) {
                router.push(.artist(ref: ref, name: a.name), on: chrome.tab, chrome: chrome)
            } else if let track {
                engine.play([track], at: 0, context: a.name, tapped: true)
            } else {
                router.say(t("Не получилось открыть исполнителя"))
            }
        }
    }

    private func column(_ title: String, _ rows: [ChartRow]) -> some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            Text(title).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.textSecondary)
            ForEach(Array(rows.enumerated()), id: \.element.id) { i, row in
                Button(action: row.open) {
                    HStack(spacing: Sp.s2) {
                        Text("\(i + 1)").sonarFont(.meta).monospacedDigit().foregroundStyle(Theme.textTertiary).frame(width: 16)
                        CoverImage(url: row.cover, cornerRadius: row.round ? (Ctl.s + Sp.s1) / 2 : Sp.s1 + 2)
                            .frame(width: Ctl.s + Sp.s1, height: Ctl.s + Sp.s1)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(row.title).sonarFont(.small, weight: .medium).lineLimit(1)
                            Text(row.sub).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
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
