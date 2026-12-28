import AVFoundation
import SwiftUI

struct SetTransitionSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @Environment(PlaybackEngine.self) private var engine
    @State private var owner = ListeningSession.current
    @State private var mark = PrivateSession.shared.mark
    @State private var saved: [SetTransition] = []
    @State private var deletion: SetTransition?
    @State private var action: Action? = .load
    @State private var failed = false
    @State private var clip = TransitionClipSession()
    @State private var preview: UUID?

    private enum Action: Equatable { case load, save(SetTransition), remove(SetTransition) }

    private var current: Bool {
        owner == .current && PrivateSession.shared.publicSince(mark) && !RemoteControl.shared.isActive &&
            !RemoteFlags.shared.isOff(RemoteFlags.blend) && !SonarDeep.locked(SonarDeep.mine())
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: Sp.s3) {
                    if current {
                        if failed {
                            Text(t("Не удалось сохранить изменения на этом устройстве")).foregroundStyle(Theme.danger)
                        }
                        if !engine.playedTransitions.isEmpty {
                            Text(t("Сыгранные пары")).sonarFont(.sub, weight: .semibold)
                            ForEach(engine.playedTransitions) { pair in row(pair, saved: false) }
                        }
                        Text(t("Сохранённые пары")).sonarFont(.sub, weight: .semibold)
                        if action == .load { ProgressView() }
                        else if saved.isEmpty { Text(t("Пока пусто")).foregroundStyle(Theme.textSecondary) }
                        ForEach(saved) { pair in row(pair, saved: true) }
                    }
                }
                .foregroundStyle(Theme.text)
                .padding(Theme.gutter)
            }
            .background(Theme.background)
            .navigationTitle(t("Переходы сета"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    CircleButton(icon: .close, label: t("Закрыть")) { dismiss() }.keyboardShortcut(.cancelAction)
                }
            }
        }
        .onChange(of: current && scene == .active ? engine.finishedSet : nil, initial: true) { _, id in
            if let id { engine.shownSetTransitions(id) }
        }
        .onChange(of: current, initial: true) { _, ok in
            if !ok { clip.stop(); saved = []; dismiss() }
        }
        .onChange(of: scene) { _, phase in if phase != .active { clip.stop() } }
        .onChange(of: engine.isPlaying || engine.isLoading) { _, active in if active { clip.stop() } }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in clip.stop() }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification)) { _ in clip.stop() }
        .onDisappear { clip.stop() }
        .alert(item: $deletion) { pair in
            Alert(title: Text(t("Убрать из сохранённых пар?")),
                  primaryButton: .destructive(Text(t("Удалить"))) { action = .remove(pair) },
                  secondaryButton: .cancel(Text(t("Отмена"))))
        }
        .task(id: action) {
            guard let request = action, current, let folder = owner.owner.directory(in: ListeningOwner.root) else { return }
            defer { if !Task.isCancelled { action = nil } }
            failed = false
            let archive = SetTransitionArchive(directory: folder)
            do {
                let items = try await Self.apply(request, to: archive)
                guard !Task.isCancelled, current else { return }
                saved = items
            } catch {
                if !Task.isCancelled, current { failed = true }
            }
        }
    }

    nonisolated private static func apply(_ action: Action, to archive: SetTransitionArchive) async throws -> [SetTransition] {
        switch action {
        case .load: return try archive.read()
        case let .save(pair): return try archive.change(pair, save: true)
        case let .remove(pair): return try archive.change(pair, save: false)
        }
    }

    private func available(_ pair: SetTransition) -> Bool {
        guard pair.playable, !RemovedTracks.shared.refs.contains(pair.a.ref),
              !RemovedTracks.shared.refs.contains(pair.b.ref) else { return false }
        guard let source = pair.source else { return true }
        guard source.hasPrefix("sonar:"), let colon = source.lastIndex(of: ":"),
              let created = Int(source[source.index(after: colon)...]),
              let list = PlaylistStore.shared.playlist(String(source[..<colon].dropFirst(6))),
              list.createdAt == created else { return false }
        let ids = PlaylistVersion.keys(list)
        let allowed = list.allowedIndices(limit: SonarDeep.freeQuotasLive || DeepAccess.shared.testOwnerID != nil
                                          ? SonarDeep.myPlaylistLimit : nil)
        for slot in [pair.a, pair.b] {
            guard let key = slot.itemID, let row = ids.firstIndex(of: key), allowed?.contains(row) != false,
                  list.tracks[row].ref == slot.sourceRef, list.tracks[row].available else { return false }
        }
        return true
    }

    private func start(_ pair: SetTransition) {
        guard current, scene == .active, available(pair), let level = engine.transitionReplayVolume else { return }
        preview = pair.id
        let generation = engine.roomQueueGeneration, position = engine.position, revision = PlaylistStore.shared.playbackRevision
        clip.start(from: pair.a.ref, to: pair.b.ref, volume: level, clip: { _ in
            try TransitionClip(pair.plan, curves: pair.curves, bpmA: pair.first.bpm, bpmB: pair.second.bpm,
                               barA: pair.first.barMs, barB: pair.second.barMs, directReturn: pair.directReturn == true)
        }, valid: {
            current && scene == .active && engine.roomQueueGeneration == generation && engine.position == position &&
                PlaylistStore.shared.playbackRevision == revision && (engine.transitionReplayVolume ?? 0) >= level
        })
    }

    private func row(_ pair: SetTransition, saved stored: Bool) -> some View {
        let active = preview == pair.id && (clip.loading || clip.playing)
        let paused = !engine.isLoading && !engine.isPlaying
        let local = available(pair) && TransitionClipSession.file(pair.a.ref) != nil && TransitionClipSession.file(pair.b.ref) != nil
        let canPlay = paused && local && engine.transitionReplayVolume != nil
        let canSave = !saved.contains { $0.id == pair.id }
        return VStack(alignment: .leading, spacing: Sp.s2) {
            Text(t(BlendView.kindText(pair.plan.kind).name)).sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.textSecondary)
            title(pair.a, at: pair.plan.outMs)
            title(pair.b, at: pair.plan.inMs)
            if !active && !canPlay {
                Text(t(local ? "Поставь музыку на паузу, чтобы повторить переход."
                             : "Для повтора нужны два доступных файла до 10 минут каждый."))
                    .sonarFont(.small).foregroundStyle(Theme.textSecondary)
            } else if preview == pair.id && clip.failed {
                Text(t("Не удалось подготовить фрагменты. Проверь длину и доступность файлов."))
                    .sonarFont(.small).foregroundStyle(Theme.danger)
            }
            HStack(spacing: Sp.s3) {
                Button(t(active ? "Остановить" : "Повторить переход")) {
                    if active { clip.stop() } else { start(pair) }
                }
                .disabled(!active && !canPlay)
                .opacity(!active && !canPlay ? 0.5 : 1)
                Spacer(minLength: 0)
                if stored {
                    CircleButton(icon: .trash, iconSize: 18, label: t("Удалить")) {
                        if active { clip.stop() }
                        deletion = pair
                    }
                    .disabled(action != nil)
                } else if canSave {
                    Button(t("Сохранить пару")) { action = .save(pair) }
                        .disabled(action != nil)
                } else {
                    SonarIcon(.check, size: 18).accessibilityLabel(t("Сохранённые пары"))
                }
            }
            .sonarFont(.small, weight: .semibold)
            .frame(minHeight: 44)
            .buttonStyle(PressableStyle())
        }
        .padding(Sp.s3)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius))
    }

    private func title(_ slot: SetTransition.Slot, at ms: Double) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: Sp.s2) {
            Text(String(slot.index + 1)).foregroundStyle(Theme.textSecondary)
            Text(verbatim: slot.artist.isEmpty ? slot.title : slot.title + " · " + slot.artist)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            Text(verbatim: String(format: "%d:%02d", Int(ms / 60_000), Int(ms / 1000) % 60)).monospacedDigit()
        }
        .sonarFont(.body)
    }
}
