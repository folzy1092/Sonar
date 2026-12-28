import SwiftUI

/// Быстрый доступ к настройкам аудио, оценке перехода и сету.
struct BlendSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @State private var showAudioSettings = false
    /// «Отправить журнал сведения»: лог с телефона после кривого перехода (жалоба владельца 2026-12-07 — без него
    /// «лесенку» не поймать: окно отчёта появляется только после вылета).
    @State private var logSend: LogSend = .idle

    enum LogSend: Equatable { case idle, sending, sent, failed }

    private var party: BlendPartyStore { .shared }

    var body: some View {
        ScrollView {
            VStack(spacing: 18) {
                audioSettingsLink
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
        .sheet(isPresented: $showAudioSettings) {
            SettingsDestination(pane: .audio)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationBackground(Theme.background)
        }
    }

    /// Сведение отключено дистанционно: переключатель неактивен, сохранённая настройка не меняется.
    private var blendOff: Bool { RemoteFlags.shared.isOff(RemoteFlags.blend) }

    /// Сведение — функция Sonar Deep (`SonarDeep.mine`, с режимом тестирования Free); волна в фиксированном темпе — нет.
    private var blendLocked: Bool { SonarDeep.locked(SonarDeep.mine()) }

    @ViewBuilder
    private var details: some View {
        if BlendRatings.shared.ask != nil {
            BlendRateRow()
                .transition(.opacity.combined(with: .move(edge: .top)))
        }
        partyButton
        if engine.blendOn { logButton }
        // HLS играет мимо `AudioTap`: из перехода слышна только громкость (BLEND §13). Склеенный файл
        // SoundCloud играет как файл (`isHLS` = false) — тогда подсказки нет
        if engine.blendOn, engine.current != nil, !engine.isHLS { PlaybackRouteHint() }
        if engine.blendOn, engine.isHLS {
            HintCard(icon: .info, text: t("Этот трек идёт потоком HLS: в переходе слышна только громкость, без фильтров и эха"))
                .transition(.opacity)
        }
    }

    private var audioSettingsLink: some View {
        PlayerCard {
            PlayerPickRow(title: t("Аудио"), value: "", icon: .sliders) { showAudioSettings = true }
        }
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
