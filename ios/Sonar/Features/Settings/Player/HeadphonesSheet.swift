import SwiftUI

/// Аудио → «Наушники» (docs/PACK_2.md §2) — зеркало ПК `pages/settings/Headphones.svelte`: поиск модели в базе AutoEq
/// (сервер Sonar), выбранная модель с подписью источника измерений, «Коррекция», удержание — послушать без неё,
/// график АЧХ коррекции. Логика и проверка ответа — `HeadphoneEQ`; звучит в `AudioTap` до своего эквалайзера.
struct HeadphonesSheet: View {
    @Environment(SettingsStore.self) private var settings
    @Environment(OfflineMode.self) private var offline
    @State private var query = ""
    @State private var hits: [HeadphoneHit] = []
    @State private var searching = false
    @State private var error: String?
    @State private var choosing: String?
    @State private var picking = false
    @State private var gate = HoldGate()
    @State private var holding = false

    private var profile: HeadphoneProfile? { HeadphoneEQ.stored(settings.string(HeadphoneEQ.key)) }
    private var on: Bool { settings.bool(HeadphoneEQ.onKey) }
    private var client: HeadphoneClient? { AccountStore.shared.apiBaseURL.map { HeadphoneClient(base: $0) } }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Sp.s3) {
                Text(t("Наушники"))
                    .sonarFont(.h2)
                    .foregroundStyle(Theme.text)
                Text(t("Коррекция под модель наушников из открытой базы AutoEq. Звучит до твоего эквалайзера"))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                if let profile, !picking {
                    chosen(profile)
                        .transition(.opacity.combined(with: .move(edge: .top)))
                } else {
                    search
                        .transition(.opacity.combined(with: .move(edge: .top)))
                }
                // HLS SoundCloud идёт мимо обработки звука — честно, как у тона и реверба
                HintCard(icon: .info, text: t("На потоках HLS SoundCloud коррекции не слышно, она работает только на файлах: Яндекс, скачанные треки, SoundCloud через Яндекс"))
            }
            .padding(.horizontal, Sp.gutter)
            .padding(.top, Sp.s6)
            .padding(.bottom, Sp.s5)
            .animation(Motion.spring, value: picking)
            .animation(Motion.spring, value: profile?.id)
        }
        .scrollIndicators(.hidden)
        .task(id: query) { await runSearch() }
        .onDisappear { if let action = gate.cancel() { hold(action) } }
    }

    // MARK: выбранная модель

    private func chosen(_ p: HeadphoneProfile) -> some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            HStack(spacing: Sp.s3) {
                SonarIcon(.headphone, size: 22)
                    .foregroundStyle(Theme.text)
                    .frame(width: Ctl.m, height: Ctl.m)
                    .background(Theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                VStack(alignment: .leading, spacing: 2) {
                    Text(p.name).sonarFont(.body, weight: .semibold).foregroundStyle(Theme.text).lineLimit(1)
                    Text(caption(p)).sonarFont(.meta).foregroundStyle(Theme.textTertiary).lineLimit(2)
                }
                Spacer(minLength: 0)
            }
            HeadphoneCurve(profile: p, active: on && !holding)
                .frame(height: 96)
            Toggle(isOn: Binding(get: { on }, set: { settings.set(HeadphoneEQ.onKey, $0) })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(t("Коррекция")).sonarFont(.body).foregroundStyle(Theme.text)
                    Text(t("Выключена: модель помнится, звук ровный")).sonarFont(.meta).foregroundStyle(Theme.textTertiary)
                }
            }
            .tint(Theme.accent)
            Text(holding ? t("Сейчас без коррекции") : t("Удержи, чтобы послушать без коррекции"))
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.text)
                .frame(maxWidth: .infinity, minHeight: Ctl.m)
                .background(holding ? Theme.cardPressed : Theme.card, in: Capsule())
                .scaleEffect(holding ? 0.98 : 1)
                .opacity(on ? 1 : 0.5)
                .animation(Motion.quick, value: holding)
                .onLongPressGesture(minimumDuration: HoldGate.delay, maximumDistance: 24, perform: {
                    if let action = gate.fired() { hold(action) }
                }, onPressingChanged: { pressing in
                    if let action = gate.pressChanged(pressing) { hold(action) }
                })
                .allowsHitTesting(on)
                .accessibilityAddTraits(.isButton)
            HStack(spacing: Sp.s2) {
                secondary(t("Другая модель")) { picking = true }
                secondary(t("Убрать")) { settings.set(HeadphoneEQ.key, .string("")) }
            }
        }
    }

    private func caption(_ p: HeadphoneProfile) -> String {
        let base = t(HeadphoneEQ.caption, ["source": p.source])
        guard let form = HeadphoneEQ.formTitle(p.form) else { return base }
        return base + " · " + t(form)
    }

    /// Удержание: без коррекции, пока палец на кнопке; отпустил — как в настройке.
    private func hold(_ action: HoldGate.Action) {
        holding = action == .begin
        AudioTap.params.updateHeadphones(profile, on: on && !holding)
    }

    // MARK: поиск

    private var search: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            Text(t("Модель наушников")).sonarFont(.body).foregroundStyle(Theme.text)
            TextField(t("Например, «HD 650» или «AirPods Pro»"), text: $query)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .sonarFont(.body)
                .padding(.horizontal, Sp.s4)
                .frame(minHeight: Ctl.l)
                .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                .disabled(offline.isOn)
            if offline.isOn {
                note(t("В офлайне база наушников недоступна"), bad: false)
            } else if let error {
                note(t(error), bad: true)
            } else if query.trimmingCharacters(in: .whitespaces).count >= 2, !searching, hits.isEmpty {
                note(t("Такой модели в AutoEq нет. Попробуй короче, без цвета и года"), bad: false)
            }
            LazyVStack(spacing: 2) {
                ForEach(Array(hits.enumerated()), id: \.element.id) { i, hit in
                    Button { Task { await choose(hit) } } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(hit.name).sonarFont(.body).foregroundStyle(Theme.text).lineLimit(1)
                                Text([hit.source, HeadphoneEQ.formTitle(hit.form).map { t($0) }].compactMap { $0 }.joined(separator: " · "))
                                    .sonarFont(.meta).foregroundStyle(Theme.textTertiary)
                            }
                            Spacer(minLength: Sp.s2)
                            if choosing == hit.id { ProgressView().tint(Theme.textSecondary) }
                        }
                        .padding(.vertical, Sp.s2)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PressableStyle(scale: 0.99, haptic: false))
                    .disabled(choosing != nil)
                    .cascade(i)
                }
            }
            if let profile {
                secondary(t("Оставить «{name}»", ["name": profile.name])) {
                    picking = false
                    query = ""
                }
            }
        }
    }

    private func runSearch() async {
        let q = query.trimmingCharacters(in: .whitespaces)
        error = nil
        guard q.count >= 2, !offline.isOn, let client else {
            hits = []
            searching = false
            return
        }
        searching = true
        // печатаешь — запрос уходит после паузы 300 мс (новая буква отменяет задачу)
        try? await Task.sleep(for: .milliseconds(300))
        guard !Task.isCancelled else { return }
        do {
            let found = try await client.search(q)
            guard !Task.isCancelled else { return }
            withAnimation(Motion.spring) { hits = found }
        } catch {
            guard !Task.isCancelled else { return }
            self.error = (error as? ServiceError)?.message ?? "Сервер Sonar не отвечает. Попробуй позже"
        }
        searching = false
    }

    private func choose(_ hit: HeadphoneHit) async {
        guard let client else { return }
        choosing = hit.id
        defer { choosing = nil }
        do {
            let p = try await client.profile(hit.id)
            settings.set(HeadphoneEQ.key, .string(HeadphoneEQ.encode(p)))
            settings.set(HeadphoneEQ.onKey, true)
            withAnimation(Motion.spring) {
                picking = false
                query = ""
            }
        } catch {
            self.error = (error as? ServiceError)?.message ?? "Сервер Sonar не отвечает. Попробуй позже"
        }
    }

    private func note(_ text: String, bad: Bool) -> some View {
        Text(text)
            .sonarFont(.meta)
            .foregroundStyle(bad ? Theme.danger : Theme.textTertiary)
            .transition(.opacity)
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

/// График АЧХ коррекции: ось частот — логарифм 20 Гц…20 кГц, ±12 дБ вокруг середины; кривая меняется плавно.
struct HeadphoneCurve: View {
    let profile: HeadphoneProfile
    var active = true
    private static let freqs = HeadphoneEQ.logFreqs(96)
    private static let range = 12.0

    var body: some View {
        let db = HeadphoneEQ.responseDb(profile, freqs: Self.freqs)
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            let y = { (v: Double) in h / 2 * (1 - CGFloat(max(-Self.range, min(Self.range, v)) / Self.range)) }
            ZStack {
                Path { p in
                    p.move(to: CGPoint(x: 0, y: h / 2))
                    p.addLine(to: CGPoint(x: w, y: h / 2))
                }
                .stroke(Theme.line, lineWidth: 1)
                Path { p in
                    for (i, v) in db.enumerated() {
                        let point = CGPoint(x: w * CGFloat(i) / CGFloat(max(db.count - 1, 1)), y: y(v))
                        if i == 0 { p.move(to: point) } else { p.addLine(to: point) }
                    }
                }
                .stroke(Theme.accent, style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
                .opacity(active ? 1 : 0.35)
            }
        }
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .animation(Motion.spring, value: active)
        .accessibilityLabel(t("АЧХ коррекции"))
    }
}
