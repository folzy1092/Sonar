import AVFoundation
import SwiftUI

/// Шторка «Сведение» у полноэкранного плеера (docs/BLEND.md §10.1) — зеркало `BlendButton.svelte`: включить,
/// оценить прошлый переход, вид, длина, срез, тональность, «Следующий переход», сет и отладка для Dev.
/// Что показать в карточке — `BlendView.card`; строки — те же русские ключи `t()`, что на ПК.
struct BlendSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    /// «Можно срезать» под пальцем — пока тянешь, настройка не пишется (запишется при отпускании).
    @State private var clip = TransitionClipSession()
    @State private var showSetMap = false
    @State private var editor: BlendPreviewBinding?
    @State private var editorFailed = false
    @Environment(\.scenePhase) private var scenePhase
    @State private var cutDrag: Double?
    /// «Отправить журнал сведения»: лог с телефона после кривого перехода (жалоба владельца 2026-12-07 — без него
    /// «лесенку» не поймать: окно отчёта появляется только после вылета).
    @State private var logSend: LogSend = .idle

    enum LogSend: Equatable { case idle, sending, sent, failed }

    private var hub: BlendAnalysisHub { .shared }
    private var party: BlendPartyStore { .shared }

    var body: some View {
        ScrollView {
            VStack(spacing: 18) {
                mainCard
                if blendOff {
                    // отключено дистанционно (`RemoteFlags`): настройки не меняются и ниже не показываются
                    HintCard(icon: .info, text: t("Сведение временно отключено. Ваша настройка сохранится."))
                        .transition(.opacity)
                } else if blendLocked {
                    // Sonar Deep: без подписки при включённых пределах (и в тесте Free) — не звучит, настройка цела
                    HintCard(icon: .lock, text: SonarDeep.testFreeOn ? t("Режим тестирования Free: сведение не звучит, настройка сохранится")
                                                                     : t("Сведение — только с Sonar Deep. Настройка сохранится"))
                        .transition(.opacity)
                } else {
                    details
                }
            }
            .padding(.horizontal, 18)
            .padding(.top, 22)
            .padding(.bottom, 24)
            .animation(Motion.spring, value: engine.blendOn)
            .animation(Motion.spring, value: blendOff)
            .animation(Motion.spring, value: BlendRatings.shared.ask)
        }
        .scrollIndicators(.hidden)
        .sheet(item: $editor) { binding in
            BlendPreviewEditor(binding: binding)
                .presentationBackground(Theme.background)
                .presentationDragIndicator(.visible)
        }
        .sheet(isPresented: $showSetMap) {
            SetTransitionSheet()
                .presentationBackground(Theme.background)
        }
    }

    /// Сведение отключено дистанционно: переключатель неактивен, сохранённая настройка не меняется.
    private var blendOff: Bool { RemoteFlags.shared.isOff(RemoteFlags.blend) }

    /// Сведение — функция Sonar Deep (`SonarDeep.mine`, с режимом тестирования Free); волна в фиксированном темпе — нет.
    private var blendLocked: Bool { SonarDeep.locked(SonarDeep.mine()) }

    @ViewBuilder
    private var details: some View {
        if !PrivateSession.shared.active, ListeningOwner.current != .unverified {
            Button {
                clip.stop()
                showSetMap = true
            } label: {
                HStack {
                    SonarIcon(.history, size: 20)
                    Text(t("Переходы сета")).sonarFont(.body, weight: .medium)
                    Spacer()
                    SonarIcon(.chevronRight, size: 14)
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle())
        }
        if BlendRatings.shared.ask != nil {
            BlendRateRow()
                .transition(.opacity.combined(with: .move(edge: .top)))
        }
        if engine.blendOn {
            nextCard
                .transition(.opacity.combined(with: .move(edge: .top)))
        }
        optionsCard
        partyButton
        if engine.blendOn { logButton }
        // HLS играет мимо `AudioTap`: из перехода слышна только громкость (BLEND §13). Склеенный файл
        // SoundCloud играет как файл (`isHLS` = false) — тогда подсказки нет
        if engine.blendOn, engine.current != nil, !engine.isHLS { PlaybackRouteHint() }
        if engine.blendOn, engine.isHLS {
            HintCard(icon: .info, text: t("Этот трек идёт потоком HLS: в переходе слышна только громкость, без фильтров и эха"))
                .transition(.opacity)
        }
        if showDebug {
            BlendDebugCard()
                .transition(.opacity)
        }
    }

    @MainActor private var showDebug: Bool {
        engine.blendOn && settings.bool("audio.blend_debug")
            && SonarDeep.amDev
    }

    // MARK: - Включить

    private var mainCard: some View {
        BlendToggleRow(
            title: t("Сведение"),
            subtitle: t("Переход по долям, как у диджея, вместо кроссфейда"),
            isOn: Binding(get: { engine.blendRequested }, set: { on in
                guard !blendOff else { return }
                guard !blendLocked else { return DeepAccess.shared.refuse(SonarDeep.deepReason) }
                settings.set("audio.blend", on)
                if !on, party.isActive { party.end() }
            }),
            disabled: blendOff || blendLocked
        )
        .padding(.horizontal, 14)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    // MARK: - Следующий переход

    private var cardInput: BlendView.CardInput {
        let a = engine.current?.ref
        let b = engine.upNext.first?.ref
        var failed = false
        if let a, let b { failed = engine.blend.failedFor(a, b) }
        return BlendView.CardInput(
            on: engine.blendOn, repeatOne: engine.repeatMode == .one, a: a, b: b,
            stateA: a.map(hub.state) ?? .none, stateB: b.map(hub.state) ?? .none, failed: failed,
            next: engine.blend.next, anA: a.flatMap(hub.peek), anB: b.flatMap(hub.peek), rateA: Double(engine.rate)
        )
    }

    private var nextCard: some View {
        let input = cardInput
        let card = BlendView.card(input)
        let plainHint: String? = if card == .noPlan, let a = input.a, let b = input.b {
            engine.blend.plainTransitionHint(a, b)
        } else { nil }
        let previewMs = engine.blend.previewAtMs()
        return VStack(alignment: .leading, spacing: 10) {
            label(t("Следующий переход"))
            if case .plan(let plan) = card {
                planLines(plan)
            } else if let state = plainHint ?? card.stateText {
                Text(t(state))
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(Theme.text)
                if card == .noAnalysis { failureLines }
            }
            HStack(spacing: 8) {
                if card == .noAnalysis {
                    pill(t("Повторить"), selected: false) { retryAnalysis() }
                } else {
                    pill(t("Другой момент"), selected: false, enabled: Self.canSwap(card)) {
                        _ = engine.blend.another()
                    }
                }
                pill(t("К переходу"), selected: false, enabled: previewMs != nil) {
                    if let ms = engine.blend.previewAtMs() { engine.seek(to: ms / 1000) }
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            if let next = engine.blend.next, engine.blend.phase == .planned, !engine.inRoom,
               next.from == engine.current?.ref, next.to == engine.upNext.first?.ref,
               let a = hub.peek(next.from), let b = hub.peek(next.to) {
                clipControls(next, a, b)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    private func clipControls(_ next: BlendNext, _ a: BlendAnalysis, _ b: BlendAnalysis) -> some View {
        let paused = !engine.isPlaying && !engine.isLoading
        let running = clip.loading || clip.playing
        let alternate = engine.blend.previewAlternative.flatMap { $0 == clip.unavailable ? nil : $0 }
        let owner = RemoteLibraryScope.ownerKey
        let canEdit = paused && !DeviceHandoff.shared.busy && !RemoteControl.shared.isActive &&
            !PrivateSession.shared.active && RoomLive.shared.room?.closed != false && !engine.playbackBlocked
        let available = (1...600_000).contains(a.durationMs) && (1...600_000).contains(b.durationMs) &&
            TransitionClipSession.file(next.from) != nil && TransitionClipSession.file(next.to) != nil
        let hint = !paused ? t("Поставь плеер на паузу для сравнения.") :
            !available ? t("Для сравнения нужны два локальных файла до 10 минут каждый.") :
            editorFailed ? t("Не удалось открыть пробу.") :
            clip.loading ? t("Загрузка…") :
            clip.failed ? t("Не удалось подготовить фрагменты. Проверь длину и доступность файлов.") :
            t("12 с до перехода и 15 с после. Без коррекции высоты тона.")
        return VStack(alignment: .leading, spacing: 8) {
            Text(hint).font(.footnote).foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 8) {
                ForEach(0..<(alternate == nil ? 1 : 2), id: \.self) { i in
                    let title = clip.selected == i ? t("Остановить") : t("Слушать")
                    let label = alternate == nil ? title : (i == 0 ? "A" : "B") + " · " + title
                    pill(label, selected: clip.selected == i, enabled: running || (paused && available)) {
                        if running { clip.choose(i); return }
                        let position = engine.position
                        let queue = engine.roomQueueGeneration, track = engine.roomSelectionGeneration
                        let handoff = DeviceHandoff.shared.generation, room = RoomLive.shared.previewGeneration
                        clip.start(next, alternate: alternate, index: i, a: a, b: b, directReturn: engine.directBlendReturn) {
                            !engine.isPlaying && !engine.isLoading && engine.position == position &&
                                engine.blend.next == next && RemoteLibraryScope.ownerKey == owner && !engine.inRoom &&
                                engine.roomQueueGeneration == queue && engine.roomSelectionGeneration == track &&
                                DeviceHandoff.shared.generation == handoff && !DeviceHandoff.shared.busy &&
                                RoomLive.shared.previewGeneration == room && RoomLive.shared.room?.closed != false
                        }
                    }
                }
            }
            if !PrivateSession.shared.active && !DeviceHandoff.shared.busy && !RemoteControl.shared.isActive {
                pill(t("Настроить пробу"), selected: false, enabled: canEdit && available) {
                    clip.stop()
                    editor = BlendPreviewBinding(engine, next: next, a: a, b: b)
                    editorFailed = editor == nil
                }
                .frame(minHeight: 44)
            }
        }
        .onChange(of: paused) { _, _ in clip.stop() }
        .onChange(of: next) { _, _ in clip.stop(); editorFailed = false }
        .onChange(of: owner) { _, _ in clip.stop() }
        .onChange(of: running ? engine.position : nil) { old, new in if old != nil && new != nil { clip.stop() } }
        .onChange(of: scenePhase) { _, phase in if phase != .active { clip.stop() } }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in clip.stop() }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification)) { _ in
            if clip.playing { clip.stop() }
        }
        .onDisappear { clip.stop() }
    }

    /// Сырые причины сбоя анализа играющего и следующего трека (без повторов).
    private var failures: [String] {
        var out: [String] = []
        for ref in [engine.current?.ref, engine.upNext.first?.ref].compactMap({ $0 }) {
            if let raw = hub.failure(ref), !out.contains(raw) { out.append(raw) }
        }
        return out
    }

    /// Почему нет анализа — человеческими словами; Dev видит и саму ошибку.
    private var failureLines: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(failures, id: \.self) { raw in
                Text(t(BlendView.failureText(raw)))
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.textSecondary)
                if showDebug {
                    Text(raw)
                        .font(.system(size: 11).monospaced())
                        .foregroundStyle(Theme.textSecondary)
                        .textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    /// Забыть сбои и посчитать играющий и следующий заново (сеть вернулась, сервис ожил).
    private func retryAnalysis() {
        hub.forgetFailures()
        for ref in [engine.current?.ref, engine.upNext.first?.ref].compactMap({ $0 }) { hub.request(ref) }
    }

    private static func canSwap(_ card: BlendView.Card) -> Bool {
        if case .plan(let plan) = card { return plan.total >= 2 }
        return false
    }

    @ViewBuilder
    private func planLines(_ plan: BlendView.PlanCard) -> some View {
        let head = [
            t(plan.variant ?? BlendView.kindText(plan.kind).name),
            plan.sync ? t("бит в бит") : t("без бита"),
            t("{n} с", ["n": String(format: "%g", plan.sec)]),
            t("момент {rank} из {total}", ["rank": "\(plan.rank)", "total": "\(plan.total)"]),
        ].joined(separator: " · ")
        Text(head)
            .font(.system(size: 15, weight: .semibold))
            .foregroundStyle(Theme.text)
        let titleA = engine.current?.title ?? ""
        let titleB = engine.upNext.first?.title ?? ""
        let spanA = FullPlayerView.time(plan.outMs / 1000) + "–" + FullPlayerView.time(plan.endAMs / 1000)
        let startB = t("с {time}", ["time": FullPlayerView.time(plan.inMs / 1000)])
        Text("\(titleA): \(spanA)\n\(titleB): \(startB)")
            .font(.system(size: 13)).foregroundStyle(Theme.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
        if let overlap = plan.overlapMs, overlap > 0 {
            Text(t("Звучат вместе") + ": " + t("{n} с", ["n": String(format: "%.1f", overlap / 1000)]))
        }
        if let reason = plan.reason {
            switch reason {
            case .afterVocal: Text(t("После вокала"))
            case .beforeFade: Text(t("До затухания"))
            case .requestedStart: Text(t("По выбранному времени"))
            }
        }
        if plan.tempoA > 0 && plan.tempoB > 0 {
            Text(t("Темп треков") + ": \(plan.tempoA) / \(plan.tempoB) BPM")
                .font(.system(size: 13).monospacedDigit()).foregroundStyle(Theme.textSecondary)
        }
        if let a = plan.keyA, let b = plan.keyB {
            Text(t("Тональности") + ": \(a) / \(b)")
        } else if let key = plan.keyA ?? plan.keyB {
            Text(t("Тональность «{track}»", ["track": plan.keyA == nil ? titleB : titleA]) + ": " + key)
        }
    }

    // MARK: - Вид, длина, срез, тональность

    private var optionsCard: some View {
        let current = engine.settings()
        let timingMode = switch current.timing {
        case .auto: "auto"
        case .cutLimit: "cutLimit"
        case .startBefore: "startBefore"
        }
        return VStack(alignment: .leading, spacing: 12) {
            label(t("Сведение::Вид"))
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 3), spacing: 8) {
                ForEach(BlendPrefs.types, id: \.self) { type in
                    pill(t(BlendView.kindText(type).name), selected: current.type == type) {
                        settings.set("audio.blend_type", .string(type.rawValue))
                    }
                }
            }
            Text(t(BlendView.kindText(current.type).about))
                .font(.system(size: 13))
                .foregroundStyle(Theme.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
            label(t("Длина"))
            HStack(spacing: 8) {
                ForEach(BlendPrefs.lengths, id: \.self) { sec in
                    pill(t(BlendView.lengthText(sec)), selected: current.lengthSec == sec) {
                        settings.set("audio.blend_length", .int(Int(sec)))
                    }
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            label(t("Момент перехода"))
            HStack(spacing: 8) {
                ForEach(Self.timingModes, id: \.self) { mode in
                    pill(timingTitle(mode), selected: timingMode == mode) {
                        cutDrag = nil
                        settings.set("audio.blend_timing", .string(mode))
                    }
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            switch current.timing {
            case .auto: EmptyView()
            case .cutLimit: cutRuler(current.cutSec)
            case .startBefore(let seconds): cutRuler(seconds, manual: true)
            }
            Divider().overlay(Theme.line)
            BlendToggleRow(
                title: t("Подгонять тональность"),
                subtitle: t("Сдвигает тон следующего трека на время перехода, если тональности не дружат"),
                isOn: Binding(get: { engine.settings().keyShift }, set: { settings.set("audio.blend_key", $0) })
            )
        }
        .padding(14)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    /// Значения `audio.blend_timing` и подписи плашек (те же, что на Android).
    private static let timingModes = ["auto", "startBefore", "cutLimit"]

    private func timingTitle(_ mode: String) -> String {
        switch mode {
        case "startBefore": t("Начать за…")
        case "cutLimit": t("Пропустить до…")
        default: t("Авто")
        }
    }

    private func cutRuler(_ stored: Double, manual: Bool = false) -> some View {
        let cut = cutDrag ?? stored
        let recommended = cut == BlendPrefs.cutRecommendedSec
        let n = ["n": "\(Int(cut))"]
        return VStack(alignment: .leading, spacing: 6) {
            HStack {
                label((manual ? t("Начать за {n} с до конца", n) : t("Можно пропустить до {n} с", n)))
                Spacer()
                Text(recommended ? t("{n} с, рекомендуется", n) : t("{n} с", n))
                    .font(.system(size: 14, weight: .semibold).monospacedDigit())
                    .foregroundStyle(recommended ? Theme.accent : Theme.text)
                    .contentTransition(.numericText(value: cut))
            }
            // шаг 1 с, деление каждые 5, подпись каждые 15; двойной тап — рекомендуемые 16 с
            DrumRuler(value: cut, range: (manual ? 1 : 0) ... BlendPrefs.cutMaxSec, step: 1, medium: 5, major: 15,
                      label: { "\(Int($0))" }, reset: BlendPrefs.cutRecommendedSec, height: 50,
                      onPreview: { cutDrag = $0 }) {
                settings.set(manual ? "audio.blend_start_before" : "audio.blend_cut", .int(Int($0.rounded())))
            }
            .accessibilityLabel((manual ? t("Начать за {n} с до конца", n) : t("Можно пропустить до {n} с", n)))
        }
        .animation(Motion.spring, value: cut)
    }

    // MARK: - Сет

    private var partyButton: some View {
        let active = party.isActive
        let enabled = active || (!engine.inRoom && !RemoteControl.shared.isActive && engine.order.count >= 2)
        return Button {
            withAnimation(Motion.spring) {
                if active {
                    party.end()
                } else {
                    let name = engine.contextTitle.isEmpty ? t("Очередь") : engine.contextTitle
                    party.start(engine.order.map { engine.tracks[$0] }, name: name)
                }
            }
        } label: {
            HStack(spacing: 8) {
                SonarIcon(.crossfade, size: 18)
                Text(active ? t("Закончить сет") : t("Свести в сет"))
            }
            .font(.system(size: 15, weight: .semibold))
            .foregroundStyle(active ? Theme.accentInk : Theme.text)
            .frame(maxWidth: .infinity, minHeight: 48)
            .background(active ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Color.white.opacity(0.08)), in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.4)
    }

    // MARK: - Журнал

    private var logButton: some View {
        let title = switch logSend {
        case .idle: t("Отправить журнал сведения")
        case .sending: t("Отправляю журнал…")
        case .sent: t("Журнал отправлен")
        case .failed: t("Журнал не ушёл — нет связи с сервером")
        }
        return Button {
            guard logSend != .sending, logSend != .sent else { return }
            logSend = .sending
            Task { logSend = await Self.sendLog() ? .sent : .failed }
        } label: {
            Text(title)
                .font(.system(size: 14, weight: .medium))
                .foregroundStyle(logSend == .failed ? Theme.danger : Theme.textSecondary)
                .frame(maxWidth: .infinity, minHeight: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
        .accessibilityHint(t("Сразу после неудачного перехода: журнал уйдёт владельцу Sonar"))
    }

    /// Журнал запуска — тем же `POST /reports`, что и отчёт о вылете (`ReportServer`).
    private static func sendLog() async -> Bool {
        guard let server = ReportServer.live else { return false }
        let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "?"
        let stamp = Int(Date().timeIntervalSince1970)
        do {
            try await server.send(caption: "Журнал сведения · iPhone · сборка \(build)",
                                  fileName: "sonar-blend-\(build)-\(stamp).log", text: CrashLog.sessionText())
            return true
        } catch {
            CrashLog.warn("журнал сведения не отправился: \(error)")
            return false
        }
    }

    // MARK: - Общее

    private func label(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13, weight: .semibold))
            .foregroundStyle(Theme.textSecondary)
    }

    private func pill(_ title: String, selected: Bool, enabled: Bool = true, action: @escaping () -> Void) -> some View {
        Button {
            withAnimation(Motion.spring) { action() }
        } label: {
            Text(title)
                .font(.system(size: 14, weight: .semibold))
                .lineLimit(2)
                .multilineTextAlignment(.center)
                .minimumScaleFactor(0.85)
                .fixedSize(horizontal: false, vertical: true)
                .foregroundStyle(selected ? Theme.accentInk : Theme.text)
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
                // одна строка — 38 pt, как была капсула; две — выше, и плашки ряда выравниваются по самой высокой
                .frame(maxWidth: .infinity, minHeight: 38, maxHeight: .infinity)
                .background(
                    selected ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Color.white.opacity(0.08)),
                    in: RoundedRectangle(cornerRadius: 19, style: .continuous)
                )
        }
        .buttonStyle(PressableStyle(scale: 0.92))
        .accessibilityAddTraits(selected ? .isSelected : [])
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.4)
    }
}

/// Переключатель с подписью, как в листе скорости.
private struct BlendToggleRow: View {
    let title: String
    let subtitle: String
    let isOn: Binding<Bool>
    /// Недоступен (дистанционное отключение): не нажимается, значение показывает сохранённую настройку.
    var disabled = false

    var body: some View {
        Toggle(isOn: Binding(get: { isOn.wrappedValue }, set: { value in
            withAnimation(Motion.spring) { isOn.wrappedValue = value }
            Haptics.select()
        })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(Theme.text)
                Text(subtitle)
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .tint(Theme.accent)
        .padding(.vertical, 10)
        .disabled(disabled)
        .opacity(disabled ? 0.4 : 1)
    }
}

/// «Как прошлый переход?» 👍/👎 — минуту после перехода (`BlendRate.svelte`).
private struct BlendRateRow: View {
    private var ratings: BlendRatings { .shared }

    var body: some View {
        if let ask = ratings.ask {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(t("Как прошлый переход?"))
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(Theme.text)
                    Text(t(BlendView.kindText(ask.kind).name))
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.textSecondary)
                }
                Spacer()
                rateButton(score: 1, label: t("Хороший переход"))
                rateButton(score: -1, label: t("Плохой переход"))
            }
            .padding(14)
            .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        }
    }

    private func rateButton(score: Int, label: String) -> some View {
        let chosen = ratings.answer == score
        return Button {
            withAnimation(Motion.spring) { ratings.rate(score) }
        } label: {
            // значка «нравится» нет — тот же палец, перевёрнутый вверх
            SonarIcon(.dislike, filled: chosen, size: 18)
                .scaleEffect(y: score > 0 ? -1 : 1)
                .foregroundStyle(chosen ? Theme.accent : Theme.text)
                .frame(width: 40, height: 40)
                .background(Color.white.opacity(0.08), in: Circle())
        }
        .buttonStyle(PressableStyle(scale: 0.88))
        .disabled(ratings.answer != nil)
        .accessibilityLabel(label)
    }
}

/// Отладочная панель (только Dev, `audio.blend_debug`) — зеркало `BlendDebug.svelte`: анализ играющего и
/// следующего, фаза перехода, память очереди анализа, план.
private struct BlendDebugCard: View {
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
