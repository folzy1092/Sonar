import SwiftUI

/// Шторка сет-билдера (docs/PACK_2.md §1) — зеркало `windows/src/app/SetBuilder.svelte`: кривая энергии, прогресс
/// анализа, порядок с темпом и тональностью у каждой строки, «гладкий / есть скачки» и действия. Логика —
/// `BlendSetStore` + `SetBuilder` (общий фикстур-тест с ПК).
struct SetBuilderSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(Router.self) private var router
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss

    private var store: BlendSetStore { .shared }

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            Text(store.title)
                .sonarFont(.sub)
                .foregroundStyle(Theme.text)
                .lineLimit(1)
            Text(t("Кривая энергии"))
                .sonarFont(.meta)
                .foregroundStyle(Theme.textTertiary)
            curves
            content
            Spacer(minLength: 0)
            actions
        }
        .padding(.horizontal, Sp.gutter)
        .padding(.top, Sp.s6)
        .padding(.bottom, Sp.s5)
        .animation(Motion.spring, value: store.analyzing)
        .animation(Motion.spring, value: store.curve)
        .onDisappear { store.close() }
    }

    private var curves: some View {
        HStack(spacing: Sp.s1) {
            ForEach(SetCurve.allCases, id: \.self) { c in
                let on = store.curve == c
                Button {
                    withAnimation(Motion.spring) { store.curve = c }
                } label: {
                    Text(t(c.title))
                        .sonarFont(.small, weight: .semibold)
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                        .foregroundStyle(on ? Theme.accentInk : Theme.text)
                        .frame(maxWidth: .infinity, minHeight: Ctl.s + 6)
                        .background(on ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Theme.card), in: Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.92))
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
        } else if let result = store.result {
            Text(summary(result))
                .sonarFont(.small)
                .foregroundStyle(result.jumps > 0 ? Theme.text : Theme.textSecondary)
                .contentTransition(.opacity)
            ScrollView {
                LazyVStack(spacing: 2) {
                    let rows = store.rows(result)
                    let tracks = rows.map(\.track)
                    ForEach(Array(rows.enumerated()), id: \.element.id) { i, item in
                        row(i, item.track, item.row)
                            .coverPrefetch(tracks, from: i)
                    }
                }
                .id(store.curve)
            }
            .scrollIndicators(.hidden)
            .transition(.opacity)
        }
    }

    private func summary(_ r: SetResult) -> String {
        if r.analyzed == 0 { return t("Анализа нет ни у одного трека, порядок как был") }
        if r.jumps == 0 { return t("Гладкий сет") }
        return t("Есть скачки: {n} {word}", ["n": "\(r.jumps)", "word": tn(r.jumps, "переход", "перехода", "переходов")])
    }

    private func row(_ i: Int, _ track: Track, _ row: SetRow) -> some View {
        HStack(spacing: Sp.s3) {
            Text("\(i + 1)")
                .sonarFont(.meta, mono: true)
                .foregroundStyle(Theme.textTertiary)
                .frame(width: 22, alignment: .trailing)
            CoverImage(url: track.coverURL, cornerRadius: 6)
                .frame(width: Ctl.m, height: Ctl.m)
            VStack(alignment: .leading, spacing: 1) {
                Text(track.title).sonarFont(.small, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                Text(track.artist).sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
            }
            Spacer(minLength: Sp.s2)
            if row.analyzed {
                tag("\(Int((row.bpm ?? 0).rounded()))", Theme.textSecondary)
                tag(BlendCamelot.name(row.key), Theme.text)
            } else {
                tag(t("без анализа"), Theme.textTertiary)
            }
            if row.jump {
                Circle().fill(Theme.danger).frame(width: 6, height: 6)
                    .accessibilityLabel(t("Скачок по темпу или тональности"))
            }
        }
        .padding(.vertical, Sp.s1)
        .opacity(row.analyzed ? 1 : 0.6)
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
        let hasResult = store.result != nil
        let ready = hasResult && !blendOff && !blendLocked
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
                    .frame(maxWidth: .infinity, minHeight: Ctl.l)
                    .background(Theme.text, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.96))
            .disabled(!ready)
            .opacity(ready ? 1 : 0.4)
            HStack(spacing: Sp.s2) {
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
                .lineLimit(1)
                .minimumScaleFactor(0.8)
                .foregroundStyle(Theme.text)
                .frame(maxWidth: .infinity, minHeight: Ctl.m)
                .background(Theme.card, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
    }
}
