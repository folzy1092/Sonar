import SwiftUI

/// Дополнительные действия в существующей карточке. По умолчанию видны
/// активная кривая и выбор режима, без второго списка полос.
struct EqualizerControls: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(SettingsStore.self) private var settings
    @Environment(\.scenePhase) private var scenePhase
    @Binding var mix: EqualizerBlend?
    let enabled: Bool
    let enabledToEdit: Bool
    let save: ([Double]) -> Void
    @State private var expanded = false
    @State private var device = EqualizerStudio.Device.phones
    @State private var confirmation: Intent?
    @State private var side: EqualizerAudition.Side?
    @State private var noSignal = false

    private struct Intent: Identifiable {
        enum Action { case replace(EqualizerStudio.Device, [Double]), unlink }
        let id = UUID()
        let revision: Int
        let action: Action
    }

    private var studio: EqualizerStudio { engine.equalizer }
    private var normalized: Bool { settings.bool("audio.normalize") }
    private var canMeasure: Bool {
        enabled && engine.canCompareEQ && !Equalizer.isFlat(engine.eqGains) && mix == nil
    }

    private var source: String {
        switch engine.eqLayer {
        case .general: t("Для всех треков")
        case .track: t("Трек")
        case .session: t("Сессия")
        case let .device(id): t(id.title)
        }
    }

    private var current: String {
        guard enabled, !(engine.isHLS && engine.current != nil), side != .dry else { return t("Без эквалайзера") }
        let gains = studio.preview ?? engine.eqGains
        let saved = EqualizerUserPresets.parse(settings.string(EqualizerUserPresets.key))
        let name = saved.first { $0.gains == gains }?.name ?? Equalizer.preset(matching: gains).map { t($0.name) }
        return source + " · " + (name ?? t("Текущая кривая"))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(verbatim: t("Сейчас") + " · " + current)
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.text)
                .fixedSize(horizontal: false, vertical: true)
            if let mix {
                blend(mix)
            } else {
                buttons {
                    chip(t("Сравнить пресеты")) {
                        studio.resetPreview()
                        self.mix = EqualizerBlend(engine.eqGains, name: t("Текущая кривая"), revision: studio.revision)
                    }.disabled(!enabled)
                    chip(t("Профили звука"), on: expanded) {
                        engine.refreshEqualizerScope()
                        device = studio.active ?? .phones
                        expanded.toggle()
                    }
                }
                if expanded { profiles }
                comparison
                Toggle(isOn: Binding(get: { settings.bool(EqualizerPreamp.key) },
                                     set: { studio.resetPreview(); settings.set(EqualizerPreamp.key, $0) })) {
                    Text(t("Компенсация усиления"))
                        .sonarFont(.small, weight: .semibold)
                        .foregroundStyle(Theme.text)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .tint(Theme.accent)
                .disabled(normalized || !enabled)
                if normalized { hint(t("Включена нормализация громкости")) }
            }
            if studio.error { hint(t("Не удалось сохранить профиль на этом устройстве")) }
        }
        .padding(.horizontal, 14)
        .disabled(!enabledToEdit)
        .onDisappear { studio.audition = nil }
        .onChange(of: canMeasure) { _, available in
            if !available { studio.audition = nil }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { studio.audition = nil }
        }
        .onChange(of: studio.revision) { _, _ in
            confirmation = nil
            noSignal = false
        }
        .task(id: studio.audition.map(ObjectIdentifier.init)) {
            side = nil
            guard let audition = studio.audition else { return }
            for _ in 0..<50 {
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                guard studio.audition === audition, !Task.isCancelled else { return }
                if audition.levels != nil { side = .wet; return }
            }
            studio.audition = nil
            noSignal = true
        }
        .alert(item: $confirmation) { intent in
            let title: String, action: String
            switch intent.action {
            case .replace:
                title = t("Заменить профиль?")
                action = t("Заменить")
            case .unlink:
                title = t("Удалить все привязки?")
                action = t("Удалить")
            }
            return Alert(title: Text(title), primaryButton: .destructive(Text(action)) {
                engine.refreshEqualizerScope()
                guard intent.revision == studio.revision else { return }
                switch intent.action {
                case let .replace(id, gains): studio.save(id, gains: gains)
                case .unlink: studio.unlinkAll()
                }
            }, secondaryButton: .cancel(Text(t("Отмена"))))
        }
    }

    @ViewBuilder private var comparison: some View {
        if let audition = studio.audition {
            hint(side == nil ? t("Измеряем громкость…") : t("Сравнение при равной громкости"))
            if side != nil {
                buttons {
                    chip(t("Без эквалайзера"), on: side == .dry) { side = .dry; audition.select(.dry) }
                    chip(t("С эквалайзером"), on: side == .wet) { side = .wet; audition.select(.wet) }
                }
            }
            chip(t("Готово")) { studio.audition = nil }
        } else if enabled && !Equalizer.isFlat(engine.eqGains) {
            chip(t("Сравнение при равной громкости")) {
                guard canMeasure else { return }
                noSignal = false
                studio.audition = EqualizerAudition()
            }
            .disabled(!canMeasure)
            .opacity(canMeasure ? 1 : 0.5)
            if !canMeasure || noSignal { hint(t("Для сравнения нужен звук")) }
        }
    }

    @ViewBuilder private var profiles: some View {
        buttons {
            if engine.hasTrackSound {
                let track = engine.eqLayer == .track
                chip(track ? t("Снять EQ трека") : t("Использовать EQ трека")) { studio.useTrack(!track) }
            }
            chip(studio.session == nil ? t("Использовать до выхода") : t("Снять EQ сессии")) {
                studio.useSession(studio.session == nil ? engine.eqGains : nil)
            }
        }
        hint(t("Сначала действует EQ трека, затем сессии, затем устройства."))
        hint(t("Устройство") + " · " + (studio.active.map { t($0.title) } ?? t("Выключено")))
        if studio.ready {
            buttons {
                ForEach(EqualizerStudio.Device.allCases, id: \.self) { id in
                    chip(t(id.title), on: device == id) { device = id }
                }
            }
            if studio.has(device) {
                let active = studio.active == device
                chip(active ? t("Выключить") : t("Включить")) { studio.select(active ? nil : device) }
            }
            chip(t("Сохранить текущую кривую")) {
                if studio.has(device) {
                    confirmation = Intent(revision: studio.revision, action: .replace(device, engine.eqGains))
                } else {
                    studio.save(device, gains: engine.eqGains)
                }
            }
            if studio.has(device) {
                if let output = studio.output {
                    let linked = studio.bound == device
                    hint(t("При выборе этого выхода профиль включится автоматически. Привязка хранится на этом устройстве."))
                    chip(linked ? t("Отвязать от этого выхода") : t("Привязать к этому выходу")) {
                        engine.refreshEqualizerScope()
                        studio.link(linked ? nil : device, to: output)
                    }
                } else {
                    hint(t("Для привязки выбери конкретный выход в настройках звука."))
                }
            }
            if studio.linkCount > 0 {
                chip(t("Отвязать все выходы ({n})", ["n": "\(studio.linkCount)"])) {
                    confirmation = Intent(revision: studio.revision, action: .unlink)
                }
            }
        } else {
            hint(t("Профиль пока недоступен"))
        }
    }

    @ViewBuilder private func blend(_ state: EqualizerBlend) -> some View {
        hint(t("Выбери A или B, затем пресет"))
        buttons {
            chip("A · " + state.left.name, on: state.side == .a) { mix?.listen(.a) }
            chip("B · " + state.right.name, on: state.side == .b) { mix?.listen(.b) }
        }
        let balance = Int((state.balance * 100).rounded())
        hint(t("Баланс A/B") + " · \(100 - balance)% / \(balance)%")
        Slider(value: Binding(get: { state.balance }, set: { mix?.balance = $0 }), in: 0...1, step: 0.01)
            .tint(Theme.accent)
            .accessibilityLabel(t("Баланс A/B"))
            .accessibilityValue("A \(100 - balance)%, B \(balance)%")
        buttons {
            chip(t("Отмена")) { mix = nil; studio.resetPreview() }.keyboardShortcut(.cancelAction)
            chip(t("Сохранить смесь")) {
                engine.refreshEqualizerScope()
                guard studio.revision == state.revision, state.original == engine.eqGains else {
                    mix = nil
                    studio.resetPreview()
                    return
                }
                save(state.gains)
                mix = nil
            }
                .disabled(state.left.gains == state.right.gains)
        }
    }

    private func hint(_ value: String) -> some View {
        Text(verbatim: value).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
    }

    private func buttons<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 6) { content() }.fixedSize(horizontal: true, vertical: false)
            VStack(alignment: .leading, spacing: 4) { content() }
        }
    }

    private func chip(_ title: String, on: Bool = false, perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            Text(verbatim: title)
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(on ? Theme.accentInk : Theme.text)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .frame(minHeight: 44)
                .background(on ? AnyShapeStyle(Theme.accent) : AnyShapeStyle(Theme.plate), in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}
