import AVFoundation
import SwiftUI

struct BlendPreviewEditor: View {
    let binding: BlendPreviewBinding
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @State private var clip = TransitionClipSession()
    @State private var draft = BlendPreview.Draft()
    @State private var recipeVisible = false
    @State private var text = ""
    @State private var message = ""
    @State private var stored: Data?
    @State private var confirmOverwrite = false
    @State private var operation: Task<Void, Never>?
    @FocusState private var typing: Bool

    private var tool: BlendPreview { binding.tool }
    private var valid: Bool { binding.valid(engine) }
    private var proposed: BlendPreview.Marks? {
        guard let value = draft.state.marks, tool.clip(value) != nil else { return nil }
        return value
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text(t("Настроить пробу")).font(.title3.bold()).accessibilityAddTraits(.isHeader)
                    Spacer()
                    Button(t("Готово")) { close() }
                        .frame(minWidth: 44, minHeight: 44)
                        .keyboardShortcut(.cancelAction)
                }
                if valid {
                    content
                }
            }
            .foregroundStyle(Theme.text)
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
        }
        .scrollDismissesKeyboard(.interactively)
        .onAppear {
            do { stored = try binding.store.snapshot() }
            catch { message = t("Не удалось открыть пробу.") }
        }
        .onChange(of: valid, initial: true) { _, ok in if !ok { close() } }
        .onChange(of: scene) { _, state in
            if state != .active { stop() }
            else if !binding.valid(engine, files: true) { close() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in stop() }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification)) { _ in
            if clip.playing { clip.stop() }
        }
        .onDisappear { stop() }
        .confirmationDialog(t("Сохранить пробу"), isPresented: $confirmOverwrite, titleVisibility: .visible) {
            Button(t("Заменить"), role: .destructive) { transfer(.save) }
            Button(t("Отмена"), role: .cancel) {}
        }
    }

    @ViewBuilder private var content: some View {
        if tool.editable {
            hint(t("Меняется только вариант B. Очередь и настройки сохраняются."))
        }
        let candidate = proposed
        let active = clip.selected == 0 ? nil : candidate
        if let lanes = BlendPreviewLanes(tool, marks: active, a: binding.vocalA, b: binding.vocalB) {
            BlendPreviewGraph(lanes: lanes, titleA: binding.titleA, titleB: binding.titleB)
        }
        if clip.loading { hint(t("Загрузка…")) }
        else if clip.failed || (clip.playing && clip.unavailable != nil && candidate != nil) {
            hint(t("Не удалось подготовить фрагменты. Проверь длину и доступность файлов."))
        } else if case .muted = engine.stereoCheckAccess { hint(t("Звук выключен")) }
        else if engine.transitionReplayVolume == nil { hint(t("Поставь плеер на паузу для сравнения.")) }
        if draft.state.marks != nil && candidate == nil { hint(t("Для этих границ не хватает записи.")) }
        PreviewButtons {
            listen(0, enabled: true)
            if tool.editable { listen(1, enabled: candidate != nil && !(clip.playing && clip.unavailable != nil)) }
        }
        if tool.editable {
            BlendPreviewAdjustment(tool: tool, draft: draft, typing: typing, change: change)
            PreviewButtons {
                PreviewAction(t("Отмена"), enabled: draft.previous != nil) { change { $0.undo() } }
                PreviewAction(t("Как было"), enabled: draft.state.marks != nil) { change { $0.replace(nil, snap: true) } }
            }
            PreviewButtons {
                PreviewAction(t("Сохранить пробу"), selected: candidate != nil, enabled: candidate != nil && operation == nil) {
                    if stored == nil { transfer(.save) } else { confirmOverwrite = true }
                }
                PreviewAction(t("Рецепт перехода"), selected: recipeVisible) {
                    stop()
                    recipeVisible.toggle()
                    text = ""
                    message = ""
                }
            }
            if stored != nil {
                PreviewAction(t("Открыть пробу"), enabled: operation == nil) { transfer(.load) }
            }
            if recipeVisible { recipe }
            if operation != nil { hint(t("считается…")) }
            else if !message.isEmpty { hint(message).accessibilityAddTraits(.updatesFrequently) }
        }
    }

    private func hint(_ value: String) -> some View {
        Text(value).font(.footnote).foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
    }

    private var recipe: some View {
        VStack(alignment: .leading, spacing: 12) {
            hint(t("Нужны те же файлы в том же порядке. В рецепте нет музыки, ссылок и имён."))
            PreviewAction(t("Копировать рецепт"), enabled: operation == nil && (draft.state.marks == nil || proposed != nil)) {
                transfer(.copy)
            }
            TextField(t("Вставь рецепт"), text: $text)
                .font(.footnote.monospaced())
                .padding(12)
                .frame(minHeight: 44)
                .background(Theme.card, in: RoundedRectangle(cornerRadius: 12))
                .focused($typing)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .disabled(operation != nil)
                .onSubmit { if canApply { transfer(.apply) } }
            if text.utf16.count > BlendRecipe.maxLength { hint(t("Проверь версию рецепта и границы перехода.")) }
            PreviewAction(t("Применить к пробе B"), enabled: canApply) { transfer(.apply) }
        }
    }

    private var canApply: Bool {
        operation == nil && text.utf16.count <= BlendRecipe.maxLength &&
            !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private func listen(_ index: Int, enabled: Bool) -> some View {
        let selected = clip.selected == index
        let title = (index == 0 ? "A" : "B") + " · " + (selected ? t("Остановить") : t("Слушать"))
        return PreviewAction(title, selected: selected, enabled: enabled && (selected || engine.transitionReplayVolume != nil)) {
            if selected { clip.stop(); return }
            guard scene == .active, binding.valid(engine, files: true), let volume = engine.transitionReplayVolume
            else { clip.stop(); return }
            if clip.loading || clip.playing { clip.choose(index); return }
            let tool = self.tool, marks = proposed
            guard index == 0 || marks != nil else { return }
            clip.start(from: binding.next.from, to: binding.next.to, index: index,
                       volume: volume, alternate: marks == nil ? nil : tool.plan, clip: { alternative in
                guard let value = tool.clip(alternative == nil ? nil : marks) else { throw TransitionClip.Failure.length }
                return value
            }, valid: {
                scene == .active && valid && (engine.transitionReplayVolume ?? 0) >= volume
            })
        }
    }

    private func stop() {
        operation?.cancel()
        operation = nil
        clip.stop()
    }

    private func close() {
        stop()
        dismiss()
    }

    private func change(_ edit: (inout BlendPreview.Draft) -> Void) {
        stop()
        message = ""
        edit(&draft)
    }

    private enum Request { case save, load, copy, apply }

    private func transfer(_ request: Request) {
        guard operation == nil, scene == .active, valid else { return }
        let expected = stored, code = text, value = draft.state.marks
        typing = false
        message = ""
        clip.stop()
        operation = Task { @MainActor in
            defer { if !Task.isCancelled { operation = nil } }
            do {
                let incoming = try request == .apply ? BlendRecipe.Import(code, tool: tool) : nil
                guard binding.valid(engine, files: true) else { throw BlendRecipe.Failure.missing }
                let edition = try await binding.edition(engine)
                try Task.checkCancellation()
                guard scene == .active, binding.valid(engine, files: true), draft.state.marks == value else { return }
                switch request {
                case .load, .save:
                    if request == .save && value == nil { return }
                    let restored = try binding.store.change(tool, edition: edition, expected: expected,
                                                            save: request == .save ? value : nil)
                    if request == .load {
                        clip.stop()
                        draft.replace(restored, snap: restored.whole)
                    } else {
                        stored = try binding.store.snapshot()
                        message = t("Проба сохранена на этом устройстве.")
                    }
                case .copy:
                    let recipe = try BlendRecipe.export(tool, marks: value ?? tool.original, edition: edition)
                    UIPasteboard.general.string = recipe
                    message = t("Скопировано")
                case .apply:
                    guard let incoming else { return }
                    let result = try incoming.checked(edition: edition)
                    clip.stop()
                    draft.replace(result, snap: result.whole)
                    text = ""
                    message = t("Рецепт применён к пробе B.")
                }
            } catch {
                guard !Task.isCancelled, valid else { return }
                switch error {
                case BlendRecipe.Failure.changed: message = t("Запись или переход изменились.")
                case BlendRecipe.Failure.missing: message = t("Для рецепта нужны обе записи на этом устройстве.")
                case BlendRecipe.Failure.format: message = t("Проверь версию рецепта и границы перехода.")
                default: message = t("Не удалось открыть пробу.")
                }
            }
        }
    }
}
