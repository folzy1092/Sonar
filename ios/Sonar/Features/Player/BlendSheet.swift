import SwiftUI

/// Выбор перехода и его характера прямо в плеере, оценка и сет.
struct BlendSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    /// «Отправить журнал сведения»: лог с телефона после кривого перехода (жалоба владельца 2026-12-07 — без него
    /// «лесенку» не поймать: окно отчёта появляется только после вылета).
    @State private var logSend: LogSend = .idle

    enum LogSend: Equatable { case idle, sending, sent, failed }

    private var party: BlendPartyStore { .shared }
    private var mode: TransitionMode { AudioTransitionControls.mode(in: settings) }

    var body: some View {
        ScrollView {
            VStack(spacing: 10) {
                PlayerCard { AudioTransitionControls() }
                // Недоступное сведение поясняется в общем переключателе; обычный переход и
                // кроссфейд остаются доступны. Сет и диагностика по-прежнему защищены.
                if !blendOff, !blendLocked {
                    details
                }
            }
            .padding(.horizontal, 18)
            .padding(.top, 14)
            .padding(.bottom, 24)
            .animation(Motion.spring, value: mode)
            .animation(Motion.spring, value: engine.blendOn)
            .animation(Motion.spring, value: blendOff)
            .animation(Motion.spring, value: BlendRatings.shared.ask)
        }
        .scrollIndicators(.hidden)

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
        if mode == .blend {
            if engine.blendOn { nextCard }
            BlendSettingsCard(inline: true)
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

    // MARK: - Следующий переход

    private var hub: BlendAnalysisHub { .shared }

    private var nextCard: some View {
        let a = engine.current, b = engine.upNext.first
        let planned = engine.blend.next
        return VStack(alignment: .leading, spacing: 8) {
            Text(t("Следующий переход"))
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.textSecondary)
            if a == nil {
                message("Ничего не играет")
            } else if engine.repeatMode == .one {
                message("Повтор трека: сведение не работает")
            } else if let a, let b {
                if let reason = engine.blend.plainTransitionHint(a.ref, b.ref) {
                    message(reason)
                } else if engine.blend.failedFor(a.ref, b.ref) ||
                            (engine.duration > 0 && engine.duration * 1000 < BlendController.minTrackMs) {
                    message("Не удалось подготовить переход")
                } else if let planned, planned.from == a.ref, planned.to == b.ref {
                    planLines(planned, a: a, b: b)
                    let selection = engine.manualBlendSelection(planned)
                    let actions = engine.manualBlendActions(selection)
                    HStack(spacing: 8) {
                        momentButton("Другой момент", enabled: actions.another) {
                            _ = engine.chooseBlendMoment(selection)
                        }
                        momentButton("К переходу", enabled: actions.preview) {
                            engine.seekToBlendMoment(selection)
                        }
                    }
                    if !actions.preview || !actions.another {
                        Text(t(actions.preview ? "Других подходящих моментов нет." : "Выбор момента доступен до начала подготовки перехода во время воспроизведения."))
                            .sonarFont(.meta)
                            .foregroundStyle(Theme.textSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                } else {
                    let from = hub.state(a.ref), to = hub.state(b.ref)
                    if from == .failed || to == .failed {
                        message("Нет анализа для сведения")
                    } else if from != .ready || to != .ready {
                        message("Считаю следующий трек…")
                    } else {
                        message("Подбираю момент…")
                    }
                }
            } else {
                message("Последний трек, перехода не будет")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
    }

    private func message(_ key: String) -> some View {
        Text(t(key))
            .sonarFont(.small)
            .foregroundStyle(Theme.text)
            .fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder
    private func planLines(_ next: BlendNext, a: Track, b: Track) -> some View {
        let p = next.plan
        let duration = next.durationMs.map { t("{n} с", ["n": ($0 / 1000).formatted(.number.precision(.fractionLength(1)))]) }
        Text([t(BlendView.kindText(p.kind).name), p.sync ? t("бит в бит") : t("без бита"),
              duration, t("момент {rank} из {total}", ["rank": "\(next.rank)", "total": "\(next.total)"])]
            .compactMap { $0 }.joined(separator: " · "))
            .sonarFont(.small, weight: .semibold)
            .foregroundStyle(Theme.text)
            .fixedSize(horizontal: false, vertical: true)
        let spanA = FullPlayerView.time(p.outMs / 1000) + "–" + FullPlayerView.time(p.endAMs / 1000)
        let startB = t("с {time}", ["time": FullPlayerView.time(p.inMs / 1000)])
        Text("\(a.title): \(spanA)\n\(b.title): \(startB)")
            .sonarFont(.meta)
            .foregroundStyle(Theme.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
        if let overlap = next.overlapMs, overlap > 0 {
            Text(t("Звучат вместе") + ": " + t("{n} с", ["n": (overlap / 1000).formatted(.number.precision(.fractionLength(1)))]))
                .sonarFont(.small)
                .foregroundStyle(Theme.text)
        }
        if p.tempoA > 0, p.tempoB > 0 {
            Text(t("Темп треков") + ": \(Int(p.tempoA.rounded())) / \(Int(p.tempoB.rounded())) BPM")
                .sonarFont(.meta)
                .foregroundStyle(Theme.textSecondary)
                .monospacedDigit()
        }
    }

    private func momentButton(_ title: String, enabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(t(title))
                .sonarFont(.small, weight: .semibold)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
                .frame(maxWidth: .infinity, minHeight: 44)
                .foregroundStyle(Theme.text)
                .background(Color.white.opacity(0.08), in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.94))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.4)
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
