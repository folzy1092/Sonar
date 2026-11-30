import SwiftUI
import UIKit

/// «Замер синхронизации комнат» (ROOMS §4.1): телефон по пульту видит, что играет ПК, играет то же сам и минуту считает
/// расхождение. Проводить на треке SoundCloud (HLS) и на треке Яндекса (mp3); отчёт — кнопкой «Скопировать» в
/// docs/ROOMS_MEASURE.md. Ядро — `Core/Rooms/RoomMeasure.swift`.
struct RoomMeasureCard: View {
    @Environment(PlaybackEngine.self) private var engine
    @State private var remote = RemoteControl.shared
    @State private var job: Task<Void, Never>?
    @State private var samples: [RoomMeasure.Sample] = []
    @State private var report: String?

    private var running: Bool { job != nil }
    /// ПК играет (на паузе позиция стоит — телефон уезжал бы на секунду за секунду).
    private var ready: Bool { remote.isConnected && remote.state?.playing == true && remote.state?.track != nil }

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            Text(t("Замер синхронизации комнат")).sonarFont(.sub)
            Text(t("Включи трек на ПК, подключи этот iPhone пультом и нажми «Замерить»: минуту телефон играет то же и считает расхождение."))
                .sonarFont(.small).foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
            if running {
                Text(t("Замеряю… {n} с", ["n": "\(samples.count)"])).sonarFont(.small).monospacedDigit()
            }
            if let report {
                Text(report).sonarFont(.small).textSelection(.enabled)
                Button(t("Скопировать отчёт")) { UIPasteboard.general.string = report }
                    .sonarFont(.small, weight: .semibold)
            }
            Button {
                if running {
                    job?.cancel()
                } else {
                    job = Task { await measure(); job = nil }
                }
            } label: {
                Text(running ? t("Стоп") : t("Замерить")).sonarFont(.body, weight: .semibold)
                    .padding(.horizontal, Sp.s4).frame(height: Ctl.m)
                    .foregroundStyle(Theme.accentInk).background(Theme.accent, in: Capsule())
            }
            .disabled(!running && !ready)
        }
        .padding(Sp.s4)
        .background(Theme.raised, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        // ушли с экрана — замер прекращается (иначе пульт до минуты не пересылал бы воспроизведение на ПК)
        .onDisappear { job?.cancel() }
    }

    private func sleep(_ seconds: Double) async {
        try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
    }

    /// Где ПК сейчас, с.
    private func pcNow() -> Double? {
        remote.state.map { RoomMeasure.pcPosition($0, receivedAt: remote.receivedAt, now: Date(), rttMs: remote.rttMs) }
    }

    /// Телефон и ПК играют тот же трек и связь жива.
    private func together(_ ref: String) -> Bool {
        guard let s = remote.state else { return false }
        return remote.isConnected && s.playing && s.track?.ref == ref && engine.current?.ref == ref && engine.isPlaying
    }

    private func measure() async {
        guard ready, let track = remote.state?.track else { return }
        report = nil
        samples = []
        remote.measuring = true
        defer {
            // телефон замолкает: после замера плеер снова показывает ПК, и остановить звук телефона было бы нечем
            engine.pause()
            remote.measuring = false
        }
        engine.play([track], at: 0, context: t("Замер"))
        // ждём, пока трек правда заиграл (поток загрузился): перемотка до этого теряется
        for _ in 0 ..< 150 where !Task.isCancelled && (engine.isLoading || !engine.isPlaying) { await sleep(0.1) }
        guard !Task.isCancelled, engine.isPlaying, let first = pcNow() else {
            report = t("Мало замеров: трек сменился или связь с ПК пропала")
            return
        }
        engine.seek(to: first)
        // HLS дотягивает сегмент после перемотки — сдвиг от этого убираем второй, поправочной перемоткой
        await sleep(3)
        if !Task.isCancelled, together(track.ref), let pc = pcNow() {
            engine.seek(to: pc)
        }
        let start = Date()
        while Date().timeIntervalSince(start) < RoomMeasure.duration, !Task.isCancelled {
            await sleep(RoomMeasure.sampleEvery)
            guard together(track.ref), let pc = pcNow() else { break }
            samples.append(.init(at: Date().timeIntervalSince(start), driftMs: RoomMeasure.drift(phone: engine.exactPosition, pc: pc)))
        }
        if let summary = RoomMeasure.summary(samples) {
            report = RoomMeasure.report(ref: track.ref, title: track.title, rttMs: remote.rttMs, summary: summary)
        } else {
            report = t("Мало замеров: трек сменился или связь с ПК пропала")
        }
    }
}
