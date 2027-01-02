import SwiftUI

// Android — features/menus/ArtistTasteChips.kt (чипы) и features/settings/TasteScreen.kt (экран «Вкус»).

/// «Чаще · Реже · Никогда» для артиста (`ArtistPrefs`, зеркало ПК `components/ArtistTasteSeg.svelte`): лист трека
/// и Профиль → Вкус. Нажатое ещё раз — снять. Выбранное подсвечено, «Никогда» — красным.
struct ArtistTasteChips: View {
    let name: String
    var onPick: (@MainActor (ArtistLevel?) -> Void)?
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings

    private var level: ArtistLevel? { ArtistPrefs.level(settings.artistPrefs, name: name) }

    var body: some View {
        HStack(spacing: 4) {
            ForEach(ArtistLevel.allCases, id: \.self) { item in
                let on = level == item
                Button {
                    engine.setArtistTaste(name, item)
                    Haptics.select()
                    onPick?(ArtistPrefs.level(settings.artistPrefs, name: name))
                } label: {
                    Text(t(item.title))
                        .sonarFont(.small, weight: .semibold)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                        .foregroundStyle(on ? (item == .never ? Theme.danger : Theme.text) : Theme.textSecondary)
                        .frame(maxWidth: .infinity, minHeight: 36)
                        .background(on ? Theme.raisedHigh : .clear, in: Capsule())
                        .contentShape(Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.95))
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(4)
        .background(Theme.raised.opacity(0.6), in: Capsule())
        .animation(Motion.spring, value: level)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(t("Артист в Sonar Mix"))
    }
}

/// «Чаще · Средне · Реже · Нет» для оттенка или одного артиста в нём (docs/TASTE_AUTO.md §2.2, ПК `ShadeSeg.svelte`).
/// `value == nil` — у артистов оттенка разные уровни: ни одна кнопка не выбрана.
struct ShadeChips: View {
    let value: ShadeLevel?
    let label: String
    let onPick: @MainActor (ShadeLevel) -> Void

    var body: some View {
        HStack(spacing: 4) {
            ForEach(ShadeLevel.allCases, id: \.self) { item in
                let on = value == item
                Button {
                    onPick(item)
                    Haptics.select()
                } label: {
                    Text(t(item.title))
                        .sonarFont(.small, weight: .semibold)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                        .foregroundStyle(on ? (item == .never ? Theme.danger : Theme.text) : Theme.textSecondary)
                        .frame(maxWidth: .infinity, minHeight: Ctl.s)
                        .background(on ? Theme.raisedHigh : .clear, in: Capsule())
                        .contentShape(Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.95))
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(4)
        .background(Theme.raised.opacity(0.6), in: Capsule())
        .animation(Motion.spring, value: value)
        .accessibilityElement(children: .contain)
        .accessibilityLabel(label)
    }
}

/// Профиль → Вкус (ПК — Плеер → Вкус, docs/TASTE_AUTO.md): оттенки из прослушиваний за 90 дней с уровнем на оттенок и на
/// каждого артиста, подсказки «Может, чаще?», выставленное руками вне оттенков и сколько треков с 👎. Ядро —
/// `Core/Library/TasteShades.swift`. Соседей по карте у телефона нет — подсказки «Из окружения» только на ПК.
struct TasteSettingsView: View {
    @Environment(SettingsStore.self) private var settings
    @Environment(LibraryStore.self) private var library
    @Environment(PlaybackEngine.self) private var engine
    @State private var query = ""
    @State private var source: (artists: [ShadeArtist], edges: [ShadeEdge]) = ([], [])
    @State private var loaded = false
    @State private var open: String?
    @State private var hidden: [String: Int64] = TasteHidden.load()
    /// Группы считаются раз — при загрузке; уровни оттенков — из `prefs` при каждой правке (дёшево).
    @State private var base = TasteView(shades: [], rest: nil, total: 0)
    @State private var byKey: [String: ShadeArtist] = [:]
    @State private var starterRemovalFailed = false
    private var starter: FirstArtistsStore { .shared }

    var body: some View {
        let prefs = settings.artistPrefs
        let view = TasteView(shades: base.shades.map { shade in
            var s = shade
            s.level = TasteShades.level(shade.keys, prefs: prefs)
            return s
        }, rest: base.rest, total: base.total)
        let inShades = Set(view.shades.flatMap(\.keys))
        let all = ArtistPrefs.list(prefs).filter { !inShades.contains($0.id) }
        let shown = ArtistPrefs.list(prefs, query: query).filter { !inShades.contains($0.id) }
        let hints = TasteShades.hints(source.artists, prefs: prefs, around: [], hidden: hidden, now: TasteHidden.nowMs())
        PlayerSettingsPage(title: t("Вкус")) {
            PlayerCard(title: t("Оттенки"),
                       footer: VisualBeta.enabled && view.total < TasteShades.minPlays ? nil : t("Из того, что ты слушал за 90 дней. «Чаще» и «Реже» двигают артистов в Sonar Mix, «Нет» убирает их")) {
                if !loaded {
                    SkeletonLines()
                        .padding(.horizontal, 18)
                        .padding(.vertical, 12)
                } else if view.total < TasteShades.minPlays {
                    VStack(alignment: .leading, spacing: Sp.s3) {
                        Text(t("Послушай немного, и тут появятся твои оттенки"))
                            .sonarFont(.body)
                            .foregroundStyle(Theme.textSecondary)
                        Button { engine.playMyWave() } label: {
                            Text("Sonar Mix").sonarFont(.small, weight: .semibold)
                                .padding(.horizontal, Sp.s4).frame(height: Ctl.s)
                                .background(Theme.raisedHigh, in: Capsule())
                        }
                        .buttonStyle(PressableStyle(scale: 0.95))
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 18)
                    .padding(.vertical, 12)
                } else {
                    if !hints.isEmpty { hintBlock(hints) }
                    ForEach(Array(view.shades.enumerated()), id: \.element.id) { index, shade in
                        if index > 0 || !hints.isEmpty { PlayerRowDivider() }
                        shadeRow(shade, prefs: prefs)
                    }
                    if let rest = view.rest {
                        PlayerRowDivider()
                        Text("\(t("Остальное")) · \(rest.share)% · \(rest.count) \(tn(rest.count, "артист", "артиста", "артистов"))")
                            .sonarFont(.meta)
                            .monospacedDigit()
                            .foregroundStyle(Theme.textSecondary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal, 18)
                            .padding(.vertical, 10)
                    }
                }
            }
            .animation(Motion.spring, value: view.shades.map(\.id))
            .cascade(0)

            if let artists = starter.decision?.artists, !artists.isEmpty {
                PlayerCard(title: t("Для первых рекомендаций")) {
                    ForEach(Array(artists.enumerated()), id: \.element.ref) { index, artist in
                        if index > 0 { PlayerRowDivider() }
                        HStack {
                            Text(artist.name).sonarFont(.body, weight: .medium)
                            Spacer()
                            Button(t("Убрать")) {
                                Task { starterRemovalFailed = !(await starter.remove(artist)) }
                            }
                            .sonarFont(.small).foregroundStyle(Theme.accent)
                            .disabled(starter.saving || OfflineMode.shared.isOn)
                        }
                        .padding(.horizontal, 18).padding(.vertical, 12)
                    }
                    if starterRemovalFailed { note(t("Не удалось убрать исполнителя. Попробуй ещё раз.")) }
                }
            }

            if !VisualBeta.enabled || !all.isEmpty {
                PlayerCard(title: t("Вручную"), footer: t("Кого ты отметил сам и кого нет в оттенках")) {
                    if all.count > 6 {
                        TextField(t("Найти артиста"), text: $query)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .padding(.horizontal, 18)
                            .padding(.vertical, 10)
                        PlayerRowDivider()
                    }
                    if all.isEmpty {
                        note(t("Пусто. Отметить артиста можно в меню трека или на его странице."))
                    } else if shown.isEmpty {
                        note(t("Никого не нашлось"))
                    } else {
                        ForEach(Array(shown.enumerated()), id: \.element.id) { index, item in
                            if index > 0 { PlayerRowDivider() }
                            VStack(alignment: .leading, spacing: 8) {
                                HStack {
                                    Text(item.pref.name)
                                        .sonarFont(.body, weight: .medium)
                                        .foregroundStyle(Theme.text)
                                        .lineLimit(1)
                                    Spacer(minLength: 8)
                                    Button {
                                        engine.setArtistTaste(item.pref.name, nil)
                                    } label: {
                                        SonarIcon(.close, size: 18)
                                            .foregroundStyle(Theme.textSecondary)
                                            .frame(width: 32, height: 32)
                                            .contentShape(Rectangle())
                                    }
                                    .buttonStyle(PressableStyle(scale: 0.85))
                                    .accessibilityLabel(t("Убрать"))
                                }
                                ArtistTasteChips(name: item.pref.name)
                            }
                            .padding(.horizontal, 18)
                            .padding(.vertical, 10)
                            .transition(.opacity)
                        }
                    }
                }
                .animation(Motion.spring, value: shown.map(\.id))
                .cascade(1)
            }
            if !VisualBeta.enabled || !library.disliked.isEmpty {
                PlayerCard(title: t("Не нравится"), footer: t("Треки с отметкой «Не нравится» не попадают в Sonar Mix и похожие")) {
                    if library.disliked.isEmpty {
                        note(t("Таких треков нет"))
                    } else {
                        Text("\(library.disliked.count) \(tn(library.disliked.count, "трек", "трека", "треков"))")
                            .sonarFont(.body, weight: .medium)
                            .foregroundStyle(Theme.text)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal, 18)
                            .padding(.vertical, 12)
                    }
                }
                .cascade(2)
            }
        }
        .task { starter.refresh() }
        .task {
            source = TasteSources.build(rows: PlayLog.shared.recommendationRows, tracks: PlayLog.shared.tracks, liked: library.liked,
                                        signals: PlayHistory.shared.recommendationSignals, now: Date())
            base = TasteShades.view(source.artists, source.edges, prefs: [:])
            byKey = Dictionary(source.artists.map { ($0.key, $0) }, uniquingKeysWith: { a, _ in a })
            loaded = true
        }
    }

    private func shadeRow(_ shade: Shade, prefs: [String: ArtistPref]) -> some View {
        let isOpen = open == shade.id
        let members = shade.keys.compactMap { byKey[$0] }
        return VStack(alignment: .leading, spacing: Sp.s3) {
            HStack(alignment: .center, spacing: Sp.s4) {
                collage(shade.covers)
                VStack(alignment: .leading, spacing: 4) {
                    Text("\(shade.share)%")
                        .sonarFont(.h2)
                        .monospacedDigit()
                        .foregroundStyle(Theme.text)
                    Button {
                        withAnimation(Motion.spring) { open = isOpen ? nil : shade.id }
                    } label: {
                        HStack(spacing: 4) {
                            Text(shade.more > 0 ? t("{names} и ещё {n}", ["names": shade.names.joined(separator: ", "), "n": "\(shade.more)"])
                                : shade.names.joined(separator: ", "))
                                .sonarFont(.small)
                                .lineLimit(2)
                                .multilineTextAlignment(.leading)
                            SonarIcon(.chevronDown, size: 12).rotationEffect(.degrees(isOpen ? 180 : 0))
                        }
                        .foregroundStyle(Theme.textSecondary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(isOpen ? .isSelected : [])
                }
                Spacer(minLength: 0)
            }
            ShadeChips(value: shade.level, label: t("Оттенок в Sonar Mix")) { level in
                settings.setArtistPrefs(TasteShades.with(prefs, names: members.map(\.name), level: level))
                // «Нет» — их нет совсем: поставленные волной треки уходят из «Далее»
                if level == .never { engine.dropArtists(Set(shade.keys)) }
            }
            if isOpen {
                ForEach(members, id: \.key) { a in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(a.name).sonarFont(.body, weight: .medium).foregroundStyle(Theme.text).lineLimit(1)
                        ShadeChips(value: TasteShades.level([a.key], prefs: prefs) ?? .mid,
                                   label: t("Артист в Sonar Mix")) { level in
                            settings.setArtistPrefs(TasteShades.with(settings.artistPrefs, names: [a.name], level: level))
                            if level == .never { engine.dropArtists([a.key]) }
                        }
                    }
                    .padding(.leading, Sp.s4)
                    .transition(.opacity)
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
    }

    private func collage(_ covers: [String]) -> some View {
        Group {
            if covers.count >= 4 {
                VStack(spacing: 0) {
                    HStack(spacing: 0) { CoverImage(url: covers[0], cornerRadius: 0); CoverImage(url: covers[1], cornerRadius: 0) }
                    HStack(spacing: 0) { CoverImage(url: covers[2], cornerRadius: 0); CoverImage(url: covers[3], cornerRadius: 0) }
                }
            } else {
                CoverImage(url: covers.first, cornerRadius: 0)
            }
        }
        .frame(width: 72, height: 72)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    private func hintBlock(_ hints: [TasteHint]) -> some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            Text(t("Может, чаще?")).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text)
            ForEach(hints) { h in
                HStack(spacing: Sp.s2) {
                    Text(hintText(h)).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Button {
                        engine.setArtistTaste(h.name, h.level)
                        hide(h)
                    } label: {
                        Text(t(h.level == .more ? "вкус::Чаще" : "вкус::Реже")).sonarFont(.small, weight: .semibold)
                            .padding(.horizontal, Sp.s3).frame(height: Ctl.s)
                            .background(Theme.raisedHigh, in: Capsule())
                    }
                    .buttonStyle(PressableStyle(scale: 0.95))
                    Button { hide(h) } label: {
                        SonarIcon(.close, size: 16).foregroundStyle(Theme.textSecondary)
                            .frame(width: 32, height: 32).contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.85))
                    .accessibilityLabel(t("Скрыть"))
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
    }

    private func hintText(_ h: TasteHint) -> String {
        switch h.kind {
        case .listening: t("Слушаешь {artist}, включать чаще?", ["artist": h.name])
        case .around: t("Из окружения {artist}: {name}", ["artist": h.from ?? "", "name": h.name])
        case .skips: t("{artist} часто пропускаешь. Ставить реже?", ["artist": h.name])
        }
    }

    private func hide(_ h: TasteHint) {
        hidden = TasteShades.hide(hidden, id: h.id, now: TasteHidden.nowMs())
        TasteHidden.save(hidden)
    }

    private func note(_ text: String) -> some View {
        Text(text)
            .sonarFont(.small)
            .foregroundStyle(Theme.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
    }
}

/// Закрытые подсказки «Может, чаще?» — только на этом телефоне (на ПК — локальная настройка `wave.taste_hidden`).
enum TasteHidden {
    static let key = "sonar.taste.hidden"

    static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    static func load(_ defaults: UserDefaults = .standard) -> [String: Int64] {
        guard let data = defaults.data(forKey: key), let map = try? JSONDecoder().decode([String: Int64].self, from: data) else { return [:] }
        return map
    }

    static func save(_ map: [String: Int64], _ defaults: UserDefaults = .standard) {
        if let data = try? JSONEncoder().encode(map) { defaults.set(data, forKey: key) }
    }
}
