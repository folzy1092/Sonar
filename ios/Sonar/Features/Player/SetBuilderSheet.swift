import SwiftUI

/// Шторка сет-билдера (docs/PACK_2.md §1) — зеркало `windows/src/app/SetBuilder.svelte`: кривая энергии, прогресс
/// анализа, порядок с темпом и тональностью у каждой строки, «гладкий / есть скачки» и действия. Логика —
/// `BlendSetStore` + `SetBuilder` (общий фикстур-тест с ПК).
struct SetBuilderSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass

    private var store: BlendSetStore { .shared }
    private var inlineActions: Bool { typeSize.isAccessibilitySize || heightClass == .compact }

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            ScrollView {
                VStack(alignment: .leading, spacing: Sp.s3) {
                    Text(store.title)
                        .sonarFont(.sub)
                        .foregroundStyle(Theme.text)
                        .lineLimit(typeSize.isAccessibilitySize ? nil : 2)
                    choices(t("Кривая энергии"), SetCurve.allCases, store.curve, title: { t($0.title) }) {
                        store.curve = $0
                    }
                    choices(t("Длина сета"), SetLength.allCases, store.length, title: { length in
                        length == .all ? t("Весь список") : t("{m} мин", ["m": "\(length.rawValue)"])
                    }) { store.length = $0 }
                    content
                    if inlineActions { actions }
                    if let result = store.result, !result.rows.isEmpty { order(result) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, Sp.s2)
            }
            .scrollIndicators(.hidden)
            if !inlineActions { actions }
        }
        .padding(.horizontal, Sp.gutter)
        .padding(.top, Sp.s5)
        .padding(.bottom, Sp.s5)
        .animation(Motion.spring, value: store.analyzing)
        .animation(Motion.spring, value: store.curve)
        .onDisappear { store.close() }
    }

    private func choices<Option: Hashable>(_ label: String, _ options: [Option], _ selected: Option,
                                            title: @escaping (Option) -> String,
                                            select: @escaping (Option) -> Void) -> some View {
        func buttons(oneLine: Bool) -> some View {
            ForEach(options, id: \.self) { option in
                let on = selected == option
                Button { withAnimation(Motion.spring) { select(option) } } label: {
                    Text(title(option))
                        .sonarFont(.small, weight: .semibold)
                        .fixedSize(horizontal: oneLine, vertical: true)
                        .multilineTextAlignment(.center)
                        .foregroundStyle(on ? Theme.accentInk : Theme.text)
                        .padding(.horizontal, Sp.s2)
                        .padding(.vertical, Sp.s1)
                        .frame(maxWidth: .infinity, minHeight: Ctl.m + Sp.s1)
                        .background(on ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Theme.card), in: Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.92))
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        return VStack(alignment: .leading, spacing: Sp.s2) {
            Text(label).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: Sp.s1) { buttons(oneLine: true) }
                let columns = typeSize.isAccessibilitySize ? 1 : 2
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: Sp.s1), count: columns), spacing: Sp.s1) {
                    buttons(oneLine: false)
                }
            }
        }
    }

    @ViewBuilder private var content: some View {
        if store.cut > 0 {
            Text(t("В сет берутся первые {max} треков, ещё {count} не вошли",
                   ["max": "\(SetBuilder.maxTracks)", "count": "\(store.cut)"]))
                .sonarFont(.meta)
                .foregroundStyle(Theme.textTertiary)
        }
        if store.analyzing {
            VStack(alignment: .leading, spacing: Sp.s2) {
                Text(t("Анализирую {done} из {total}", ["done": "\(store.done)", "total": "\(store.total)"]))
                    .sonarFont(.small, mono: true)
                    .foregroundStyle(Theme.text)
                ProgressView(value: Double(store.done), total: Double(max(store.total, 1)))
                    .tint(Theme.accent)
                    .animation(Motion.progress, value: store.done)
                Text(t("Темп, тональность и энергия считаются один раз и запоминаются"))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textTertiary)
            }
            .padding(.vertical, Sp.s4)
            .transition(.opacity)
        } else if store.calculating {
            Text(t("Считаю длительность…"))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
        } else if let timed = store.timed, timed.result.rows.isEmpty {
            Text(timed.nextMs.map { t("Самый короткий трек длится {time}. Выбери сет подлиннее.", ["time": clock($0)]) }
                 ?? t("Нет доступных треков с известной длительностью."))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
        } else if let result = store.result {
            if let timed = store.timed { estimate(timed) }
            Text(summary(result))
                .sonarFont(.small)
                .foregroundStyle(result.jumps > 0 ? Theme.text : Theme.textSecondary)
                .contentTransition(.opacity)
        }
    }

    private func order(_ result: SetResult) -> some View {
        LazyVStack(spacing: 2) {
            let rows = store.rows(result)
            let tracks = rows.map(\.track)
            ForEach(Array(rows.enumerated()), id: \.element.id) { i, item in
                row(i, item.track, item.row)
                    .coverPrefetch(tracks, from: i)
            }
        }
        .id(store.curve)
        .transition(.opacity)
    }

    private func clock(_ ms: Double) -> String {
        guard let seconds = Int(exactly: (abs(ms) / 1000).rounded()) else { return "—" }
        return "\(seconds / 60):" + String(format: "%02d", seconds % 60)
    }

    private func signed(_ ms: Double) -> String { (ms < 0 ? "−" : "+") + clock(ms) }

    private func estimate(_ set: TimedSet) -> some View {
        let target = Double(store.length.rawValue) * 60_000
        let count = set.result.rows.count
        let tracks = "\(count) " + tn(count, "трек", "трека", "треков")
        let remaining = t("Осталось {time}", ["time": clock(set.remainingMs)])
        let dry = clock(set.dryMs) + " (" + signed(set.dryMs - set.durationMs) + ")"
        let details = [
            t("Внахлёст {time}", ["time": clock(set.overlapMs)]),
            t("Срезы {time}", ["time": clock(set.skippedMs)]),
            abs(set.tempoMs) >= 500 ? t("Темп {time}", ["time": signed(set.tempoMs)]) : nil,
            t("Без переходов {time}", ["time": dry])
        ].compactMap { $0 }.joined(separator: " · ")
        return VStack(alignment: .leading, spacing: Sp.s1) {
            Text("≈ \(clock(set.durationMs)) · \(tracks) · \(remaining)")
                .sonarFont(.small, weight: .semibold, mono: true)
                .foregroundStyle(Theme.text)
            Group {
                Text(details)
                if let next = set.nextMs, next - target < set.remainingMs {
                    Text(t("Ещё один трек даст {time}, на {extra} дольше цели.",
                           ["time": clock(next), "extra": clock(next - target)]))
                }
                if set.fallbacks > 0 { Text(t("Запасных переходов: {n}", ["n": "\(set.fallbacks)"])) }
                if set.unknown > 0 { Text(t("Пропущено без длительности: {n}", ["n": "\(set.unknown)"])) }
                if engine.shuffle || engine.repeatMode != .off {
                    Text(t("Расчёт для одного прохода по порядку. Проверь перемешивание и повтор."))
                }
            }
            .sonarFont(.meta, mono: true)
            .foregroundStyle(Theme.textSecondary)
        }
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
    }

    private func summary(_ r: SetResult) -> String {
        if r.analyzed == 0 { return t("Анализа нет ни у одного трека, порядок как был") }
        if r.jumps == 0 { return t("Гладкий сет") }
        return t("Есть скачки: {n} {word}", ["n": "\(r.jumps)", "word": tn(r.jumps, "переход", "перехода", "переходов")])
    }

    private func row(_ i: Int, _ track: Track, _ row: SetRow) -> some View {
        let stacked = typeSize >= .xxLarge
        return HStack(spacing: Sp.s3) {
            Text("\(i + 1)")
                .sonarFont(.meta, mono: true)
                .foregroundStyle(Theme.textTertiary)
                .frame(minWidth: 22, alignment: .trailing)
            CoverImage(url: track.coverURL, cornerRadius: 6)
                .frame(width: Ctl.m, height: Ctl.m)
            VStack(alignment: .leading, spacing: 1) {
                Text(track.title).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.text)
                    .lineLimit(typeSize.isAccessibilitySize ? nil : 2)
                    .fixedSize(horizontal: false, vertical: true)
                Text(track.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    .lineLimit(typeSize.isAccessibilitySize ? nil : (stacked ? 2 : 1))
                    .fixedSize(horizontal: false, vertical: true)
                if stacked { tags(row) }
            }
            Spacer(minLength: Sp.s2)
            if !stacked { tags(row) }
            if row.jump {
                Circle().fill(Theme.danger).frame(width: 6, height: 6)
                    .accessibilityLabel(t("Скачок по темпу или тональности"))
            }
        }
        .padding(.vertical, Sp.s1)
    }

    @ViewBuilder private func tags(_ row: SetRow) -> some View {
        if row.analyzed {
            tag("\(Int((row.bpm ?? 0).rounded()))", Theme.textSecondary)
            tag(BlendCamelot.name(row.key), Theme.text)
        } else {
            tag(t("без анализа"), Theme.textSecondary)
        }
    }

    private func tag(_ text: String, _ color: Color) -> some View {
        Text(text)
            .sonarFont(.meta, mono: true)
            .foregroundStyle(color)
            .padding(.horizontal, Sp.s2)
            .padding(.vertical, 2)
            .background(Theme.card, in: Capsule())
    }

    private var actions: some View {
        let blendOff = RemoteFlags.shared.isOff(RemoteFlags.blend)
        let blendLocked = SonarDeep.locked(SonarDeep.mine())
        let hasResult = store.result?.rows.isEmpty == false
        let ready = hasResult && !blendOff && !blendLocked
        let layout = typeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: Sp.s2)) : AnyLayout(HStackLayout(spacing: Sp.s2))
        return VStack(spacing: Sp.s2) {
            if blendOff {
                Text(t("Сведение временно отключено. Ваша настройка сохранится."))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textSecondary)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            } else if blendLocked {
                HintCard(icon: .lock, text: SonarDeep.deepReason)
            }
            Button {
                guard !RemoteFlags.shared.isOff(RemoteFlags.blend), !SonarDeep.locked(SonarDeep.mine()) else { return }
                store.play(engine)
                dismiss()
            } label: {
                Text(t("Играть со сведением"))
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(Theme.accentInk)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, Sp.s5)
                    .padding(.vertical, Sp.s2)
                    .frame(maxWidth: .infinity, minHeight: Ctl.l)
                    .background(Theme.text, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            .disabled(!ready)
            .opacity(ready ? 1 : 0.4)
            layout {
                secondary(t("Отмена")) { dismiss() }
                secondary(t("В мои плейлисты")) {
                    if let set = store.take() {
                        SaveToMine.save(name: set.name, tracks: set.tracks, router: router) { id in
                            router.push(.sonarPlaylist(id: id), on: chrome.tab, chrome: chrome)
                        }
                    }
                    dismiss()
                }
                .disabled(!hasResult)
                .opacity(hasResult ? 1 : 0.4)
            }
        }
    }

    private func secondary(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .sonarFont(.small, weight: .semibold)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, Sp.s3)
                .padding(.vertical, Sp.s2)
                .foregroundStyle(Theme.text)
                .frame(maxWidth: .infinity, minHeight: Ctl.m + Sp.s1)
                .background(Theme.card, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }
}
