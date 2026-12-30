import SwiftUI
import UIKit
import AVFoundation

/// Профиль → Аудио (по ПК `pages/settings/Audio.svelte`, SETTINGS.md «Аудио»): SoundCloud через
/// Яндекс, нормализация, бесшовность, кроссфейд, эквалайзер, что делать после звонка. Всё применяется
/// сразу — `PlaybackEngine` следит за настройками сам.
struct AudioSettingsView: View {
    private enum Pick: String, Identifiable {
        case interruption
        var id: String { rawValue }
    }

    @Environment(SettingsStore.self) private var settings
    @Environment(PlaybackEngine.self) private var engine
    @State private var picker: Pick?
    @State private var showEqualizer = false
    @State private var showHeadphones = false
    @AppStorage(SingleOutputLabLaunch.requestKey) private var labRequested = false

    private func flag(_ key: String) -> Binding<Bool> {
        Binding(get: { settings.bool(key) }, set: { settings.set(key, $0) })
    }

    private var mode: TransitionMode { AudioTransitionControls.mode(in: settings) }

    private var equalizerSummary: String {
        guard settings.bool(Equalizer.enabledKey) else { return "Выключен" }
        let gains = engine.eqGains
        if Equalizer.isFlat(gains) { return "Ровно" }
        let user = EqualizerUserPresets.parse(settings.string(EqualizerUserPresets.key))
        return EqualizerUserPresets.matching(gains, user: user)?.name ?? "Своя кривая"
    }

    var body: some View {
        PlayerSettingsPage(title: t("Аудио"), centeredTitle: true) {
            PlayerCard(footer: "Если тот же трек есть на Яндексе (исполнитель, название и длительность совпадают), "
                + "играть его оттуда, в качестве выше. Иначе SoundCloud.") {
                PlayerToggleRow(icon: .soundcloud, title: "SoundCloud в качестве Яндекса", isOn: flag("audio.sc_via_yandex"))
            }
            .cascade(0)

            FallbackSettingsCard()
                .cascade(1)

            PlayerCard(title: "Громкость и переходы", footer: transitionsFooter) {
                PlayerToggleRow(icon: .volume, title: "Нормализация громкости",
                                subtitle: "Тихие и громкие треки звучат ровно: громкие Яндекса приглушаются по их громкости R128",
                                isOn: flag("audio.normalize"))
                PlayerRowDivider()
                PlayerToggleRow(icon: .link, title: "Бесшовное воспроизведение",
                                subtitle: "Следующий трек подгружается заранее и начинается без паузы",
                                isOn: flag("audio.gapless"))
                PlayerRowDivider()
                AudioTransitionControls()
            }
            .animation(Motion.spring, value: mode)
            .cascade(2)

            if mode == .blend {
                BlendSettingsCard()
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }

            if SonarDeep.amDev {
                BlendDebugCard()
                PlayerCard {
                    PlayerToggleRow(icon: .wave, title: t("Тест единого аудиовыхода"),
                                    subtitle: t("Закрой и снова открой Sonar. Один запуск теста двух скачанных треков, без обычного плеера."),
                                    isOn: $labRequested)
                }
            }

            PlayerCard(title: "Звук") {
                PlayerPickRow(title: "Эквалайзер", value: equalizerSummary, icon: .sliders) { showEqualizer = true }
                PlayerRowDivider()
                PlayerPickRow(title: t("Наушники"), value: headphonesSummary, icon: .headphone) { showHeadphones = true }
                PlayerRowDivider()
                PlayerPickRow(title: t("При прерывании"), value: InterruptionMode.current(settings).title,
                              icon: InterruptionMode.current(settings).icon) { picker = .interruption }
            }
            .cascade(3)

            Text("Звонок, Siri и будильник ставят музыку на паузу сами: так устроен iPhone. Здесь выбираешь, что делать, когда они закончатся.")
                .sonarFont(.meta)
                .foregroundStyle(Theme.textTertiary)
                .padding(.horizontal, 6)
                .cascade(4)
            StereoCheckCard()
                .cascade(5)
        }
        .animation(Motion.spring, value: mode)
        .choiceSheet(item: $picker, height: { _ in ChoiceSheet.height(InterruptionMode.allCases.count, subtitles: true) }) { _ in
            ChoiceSheet(title: t("При прерывании"),
                        items: InterruptionMode.allCases.map { ChoiceItem(id: $0.rawValue, icon: $0.icon, title: $0.title, subtitle: $0.subtitle) },
                        selected: InterruptionMode.current(settings).rawValue) { InterruptionMode.from($0).save(settings) }
        }
        .sheet(isPresented: $showHeadphones) {
            HeadphonesSheet()
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showEqualizer) {
            EqualizerSheet(initialGains: engine.eqGains)
                .soundPanelPresentation()
        }
    }

    /// Модель наушников с коррекцией AutoEq или «Не выбраны» (`HeadphoneEQ`).
    private var headphonesSummary: String {
        guard let p = HeadphoneEQ.stored(settings.string(HeadphoneEQ.key)) else { return t("Не выбраны") }
        return settings.bool(HeadphoneEQ.onKey) ? p.name : t("{name} · выключена", ["name": p.name])
    }

    private var transitionsFooter: String {
        t("Сведение слушает доли и тональность треков; у потоков HLS в переходе работает только громкость, фильтры и эхо только у файлов.")
    }

}

/// Одни и те же элементы в «Аудио» и быстрой шторке «Сведение». Без своего состояния настроек:
/// выбор из любого экрана записывает общий профиль и применяется плеером сразу.
struct AudioTransitionControls: View {
    @Environment(SettingsStore.self) private var settings

    @MainActor static func mode(in settings: SettingsStore) -> TransitionMode {
        BlendPrefs.transitionMode(blend: settings.bool("audio.blend"), crossfadeSec: Double(PlayerPrefs.crossfade(settings)))
    }

    private var crossfade: Int { PlayerPrefs.crossfade(settings) }
    private var mode: TransitionMode { Self.mode(in: settings) }

    /// Выбор сведения временно недоступен, но сохранённый режим сам не меняется.
    private var blendOff: Bool { RemoteFlags.shared.isOff(RemoteFlags.blend) }
    private var blendLocked: Bool { SonarDeep.locked(SonarDeep.mine()) }

    var body: some View {
        VStack(spacing: 0) {
            transitionPicker
            if mode == .crossfade {
                crossfadeSlider
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }
        }
        .animation(Motion.spring, value: mode)
    }

    private var transitionPicker: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(t("Переход между треками"))
                .sonarFont(.body)
                .foregroundStyle(Theme.text)
            ChoiceTiles(items: [
                ChoiceItem(id: TransitionMode.normal.rawValue, icon: .music, title: t("Обычный")),
                ChoiceItem(id: TransitionMode.crossfade.rawValue, icon: .crossfade, title: t("Кроссфейд")),
                ChoiceItem(id: TransitionMode.blend.rawValue, icon: .disc, title: t("Сведение"), disabled: blendOff || blendLocked),
            ], selected: mode.rawValue, height: 84) { raw in
                guard let picked = TransitionMode(rawValue: raw), !(picked == .blend && blendOff) else { return }
                if picked == .blend, blendLocked { return DeepAccess.shared.refuse(SonarDeep.deepReason) }
                let next = BlendPrefs.applyMode(picked, crossfadeSec: Double(crossfade))
                settings.set("audio.blend", next.blend)
                settings.set("audio.crossfade", .int(Int(next.crossfade)))
                if !next.blend, BlendPartyStore.shared.isActive { BlendPartyStore.shared.end() }
            }
            Text(blendOff
                ? t("Сведение временно отключено. Ваша настройка сохранится.")
                : blendLocked
                ? (SonarDeep.testFreeOn ? t("Режим тестирования Free: сведение не звучит, настройка сохранится")
                                        : t("Сведение — только с Sonar Deep. Настройка сохранится"))
                : t("Обычный: трек за треком. Кроссфейд: затухание. Сведение: переход по долям, как у диджея"))
                .sonarFont(.meta)
                .foregroundStyle(Theme.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 12)
    }

    private var crossfadeSlider: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("Длительность")
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                Spacer()
                Text("\(crossfade) с")
                    .font(.system(size: 15, weight: .semibold).monospacedDigit())
                    .foregroundStyle(Theme.text)
                    .contentTransition(.numericText(value: Double(crossfade)))
            }
            Slider(value: Binding(get: { Double(crossfade) },
                                  set: { settings.set("audio.crossfade", .int(Int($0.rounded()))) }),
                   in: 1 ... Double(Fades.maxCrossfade), step: 1)
                .tint(Theme.accent)
        }
        .padding(.horizontal, 22)
        .padding(.bottom, 12)
        .animation(Motion.spring, value: crossfade)
    }

}

/// Проверку включаем только при открытой панели на активном экране.
struct PlaybackRouteHint: View {
    var reportRate: ((Double) -> Void)? = nil
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.scenePhase) private var scenePhase
    @State private var route: PlaybackRoute?

    var body: some View {
        VStack(spacing: 0) {
            if let route { HintCard(icon: .info, text: text(route)) }
        }
        .task(id: scenePhase) {
            route = nil
            guard scenePhase == .active else { return }
            var monitor = PlaybackRoute.Monitor()
            while !Task.isCancelled {
                reportRate?(engine.equalizerSampleRate)
                let next = engine.processingRoute(&monitor)
                if next != route { route = next }
                do { try await Task.sleep(for: .milliseconds(400)) } catch { return }
            }
        }
    }

    private func text(_ route: PlaybackRoute) -> String {
        let name = switch route.family {
        case .wired: t("Проводные наушники")
        case .bluetooth: "Bluetooth"
        case .airPlay: "AirPlay"
        case .speaker: t("Динамик")
        case .other: t("Другой выход")
        }
        let status = switch route.processing {
        case .confirmed: t("Обработка звука подтверждена")
        case .unknown: t("Обработка звука не подтверждена")
        case .hls: t("Этот поток HLS идёт мимо эквалайзера")
        }
        return name + " · " + status
    }
}

/// Эквалайзер (как на ПК, `EqButton.svelte`): 12 полос ±12 дБ — тянуть пальцем вверх-вниз, звучит сразу;
/// сверху — кривая (настоящая АЧХ фильтров), затем пресеты сообщества и личные `audio.eq_presets`.
/// «+» открывает каталог. Сохранение личной кривой — отдельное действие. Кривая одна на
/// все треки, а у трека со своим звуком («Для этого трека» в листе скорости) — его (`PlaybackEngine.saveEq`).
/// Сейчас играет поток HLS — подсказка, что на нём эквалайзер не слышен.
struct EqualizerSheet: View {
    private let embeddedInSoundPanel: Bool

    @Environment(SettingsStore.self) private var settings
    @Environment(PlaybackEngine.self) private var engine
    @State private var sampleRate = EqualizerCurve.sampleRate
    @State private var gains: [Double]
    @State private var dragging: Int?
    @State private var naming = false
    @State private var newName = ""
    @State private var account = AccountStore.shared
    @State private var communityPresets = CommunityEQSnapshots.shared
    @State private var showCommunityEQ = false
    @State private var editorOpened = false
    @State private var editorOwner: CommunityEQOwner?
    @State private var publicationDraft: CommunityEQDraft?
    /// Встроенный пресет, который держат пальцем: пока держат — звучит и рисуется он, `gains` не трогаем.
    @State private var peek: Equalizer.Preset?
    @State private var gate = HoldGate()
    @State private var pressed: String?
    @State private var mix: EqualizerBlend?
    @Environment(\.scenePhase) private var phase

    init(initialGains: [Double], embeddedInSoundPanel: Bool = false) {
        self._gains = State(initialValue: initialGains)
        self.embeddedInSoundPanel = embeddedInSoundPanel
    }

    private var enabled: Bool { settings.bool(Equalizer.enabledKey) }
    /// Что рисуем: предпросмотр, пока он звучит, иначе рабочая кривая.
    private var shown: [Double] { EqualizerPeek.shown(peek: peek?.gains, working: mix?.gains ?? gains) }
    private var userPresets: [Equalizer.Preset] { EqualizerUserPresets.parse(settings.string(EqualizerUserPresets.key)) }

    var body: some View {
        // Обе шторки открываются не на весь экран. Прокручивается весь EQ, иначе подсказки могут закрыть полосы.
        ScrollView {
            contents
        }
        .scrollIndicators(.hidden)
        .scrollDisabled(dragging != nil)
        .onChange(of: engine.equalizer.revision) { _, _ in cancelEditing() }
        .onChange(of: engine.eqGains) { _, _ in cancelEditing() }
        .onChange(of: enabled) { _, _ in cancelEditing() }
        .onChange(of: settings.bool("audio.normalize")) { _, _ in engine.equalizer.audition = nil }
        .onChange(of: phase) { _, next in if next != .active { cancelEditing() } }
        .onChange(of: mix?.gains) { _, curve in
            if let curve, mix?.revision == engine.equalizer.revision { push(curve) }
        }
        .onChange(of: engine.current?.ref, initial: true) { old, new in
            if old != new { cancelEditing() }
            updateRate(engine.equalizerSampleRate)
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification).receive(on: RunLoop.main)) { _ in
            cancelEditing()
            updateRate(engine.equalizerSampleRate)
        }
        .animation(Motion.spring, value: enabled)
        .onAppear {
            engine.refreshEqualizerScope()
            gains = engine.eqGains
            if !editorOpened {
                editorOwner = CommunityEQSettingsView.owner(account)
                editorOpened = true
            }
        }
        .onDisappear { cancelEditing() }
        .sheet(isPresented: $showCommunityEQ) {
            CommunityEQSettingsView(fromEqualizer: true, draft: publicationDraft)
                .presentationDetents([.large])
                .presentationDragIndicator(.visible)
        }
        .alert(t("Сохранить текущий"), isPresented: $naming) {
            TextField(t("Название"), text: $newName)
            Button(t("Отмена"), role: .cancel) { newName = "" }
            Button(t("Сохранить")) {
                let list = EqualizerUserPresets.adding(newName, gains: gains, to: userPresets)
                settings.set(EqualizerUserPresets.key, .string(EqualizerUserPresets.encode(list)))
                newName = ""
                Haptics.select()
            }
        } message: {
            Text(t("Подвигай полосы и сохрани кривую, и она появится здесь"))
        }
    }

    private func cancelEditing() {
        dragging = nil
        pressed = nil
        _ = gate.cancel()
        peek = nil
        mix = nil
        engine.equalizer.resetPreview()
        gains = engine.eqGains
    }

    private var contents: some View {
        // Отложить полосы ниже видимой области: шторка не должна ждать их раскладки.
        LazyVStack(alignment: .leading, spacing: 12) {
            profileCard

            if engine.eqLayer == .track {
                HintCard(icon: .sliders, text: t("У этого трека свой звук: кривая сохранится только для него"))
            }

            if engine.current != nil { PlaybackRouteHint(reportRate: updateRate) }

            bands.disabled(mix != nil)
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.top, embeddedInSoundPanel ? 16 : 22)
        .padding(.bottom, 24)
    }

    private var profileCard: some View {
        VStack(spacing: 8) {
            Toggle(isOn: Binding(get: { enabled }, set: { value in
                withAnimation(Motion.spring) { settings.set(Equalizer.enabledKey, value) }
                Haptics.select()
            })) {
                Text(t("Эквалайзер"))
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(Theme.text)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .tint(Theme.accent)
            .padding(.horizontal, 14)

            Divider()
                .overlay(Theme.line)
                .padding(.horizontal, 14)

            EqualizerCurveView(gains: shown, active: dragging, enabled: enabled, sampleRate: sampleRate, showSummary: true)
                .padding(.horizontal, 14)

            EqualizerControls(mix: $mix, enabled: enabled, enabledToEdit: dragging == nil && peek == nil) { curve in
                gains = curve
                save()
            }
            communityPresetRow
            presets
                .opacity(enabled ? 1 : 0.4)
                .disabled(!enabled)
        }
        .padding(.vertical, 14)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
    }

    /// Полосы сверху вниз (владелец, 2026-11-17): у каждой частоты — строка с горизонтальным ползунком,
    /// слева частота, справа дБ; середина — 0 дБ, влево — тише, вправо — громче.
    private var bands: some View {
        VStack(spacing: 4) {
            Text(t("Полосы эквалайзера"))
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.text)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.bottom, 4)
            ForEach(0 ..< Equalizer.frequencies.count, id: \.self) { i in
                row(i)
            }
        }
        .padding(.vertical, 10)
        .padding(.horizontal, 14)
        .opacity(enabled ? 1 : 0.4)
        .disabled(!enabled)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
    }

    private func updateRate(_ rate: Double) {
        guard rate != sampleRate else { return }
        if let dragging, !Equalizer.supports(Equalizer.frequencies[dragging], sampleRate: rate) {
            // Полоса исчезла посреди жеста. Не записываем незавершённую правку.
            self.dragging = nil
            gains = engine.eqGains
            engine.equalizer.resetPreview()
        }
        sampleRate = rate
    }

    private func row(_ i: Int) -> some View {
        let available = Equalizer.supports(Equalizer.frequencies[i], sampleRate: sampleRate)
        let gain = i < shown.count ? shown[i] : 0
        let active = dragging == i
        return HStack(spacing: 12) {
            Text(Equalizer.label(Equalizer.frequencies[i]))
                .font(.system(size: 14, weight: .semibold).monospacedDigit())
                .foregroundStyle(active ? Theme.text : Theme.textSecondary)
                .frame(width: 40, alignment: .leading)
            GeometryReader { proxy in
                let w = proxy.size.width
                let x: (Double) -> CGFloat = { db in w * CGFloat((db + Equalizer.maxDb) / (2 * Equalizer.maxDb)) }
                ZStack(alignment: .leading) {
                    Capsule().fill(Theme.text.opacity(0.16)).frame(height: 4)
                    // заливка от нуля к значению
                    Capsule()
                        .fill(Theme.accent.opacity(0.7))
                        .frame(width: abs(x(gain) - x(0)), height: 4)
                        .offset(x: min(x(gain), x(0)))
                    Rectangle().fill(Theme.textSecondary.opacity(0.5)).frame(width: 1, height: 14).offset(x: x(0))
                    Circle()
                        .fill(active ? Theme.accent : Theme.text)
                        .frame(width: active ? 24 : 18, height: active ? 24 : 18)
                        .shadow(color: .black.opacity(0.3), radius: 3, y: 1)
                        .offset(x: x(gain) - (active ? 12 : 9))
                }
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { drag in
                            guard Equalizer.supports(Equalizer.frequencies[i], sampleRate: sampleRate) else { return }
                            if dragging != i {
                                dragging = i
                                Haptics.select()
                            }
                            let part = Double(drag.location.x / max(1, w))
                            let db = Equalizer.clamp(part * 2 * Equalizer.maxDb - Equalizer.maxDb)
                            // шаг 0.5 дБ — пальцем точнее не нужно
                            let stepped = (db * 2).rounded() / 2
                            guard stepped != gains[i] else { return }
                            gains[i] = stepped
                            // звучит сразу, сохраняется, когда отпустил
                            push(gains)
                        }
                        .onEnded { _ in
                            guard dragging == i else { return }
                            withAnimation(Motion.spring) { dragging = nil }
                            save()
                        }
                )
            }
            .frame(height: 36)
            Text(!available ? "—" : gain == 0 ? "0" : String(format: "%+.1f", gain))
                .font(.system(size: 14, weight: .semibold).monospacedDigit())
                .foregroundStyle(active ? Theme.text : Theme.textSecondary)
                .contentTransition(.numericText(value: gain))
                .frame(width: 44, alignment: .trailing)
        }
        .animation(Motion.quick, value: active)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(t("{f} Гц", ["f": String(Int(Equalizer.frequencies[i]))]))
        .accessibilityValue(available ? t("{gain} дБ", ["gain": gain.formatted(.number.precision(.fractionLength(0...1)))]) : t("Недоступные полосы"))
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: adjust(i, step: 1)
            case .decrement: adjust(i, step: -1)
            @unknown default: break
            }
        }
        .accessibilityAction(named: t("Сбросить")) { adjust(i, step: 0) }
        .disabled(!enabled || peek != nil || !available)
        .allowsHitTesting(available)
        .opacity(available ? 1 : 0.45)
    }

    private func adjust(_ index: Int, step: Int) {
        guard Equalizer.supports(Equalizer.frequencies[index], sampleRate: sampleRate),
              let updated = VoiceOverEditing.adjust(gains, band: index, step: step, enabled: enabled,
                                                   busy: peek != nil || dragging != nil || mix != nil) else { return }
        gains = updated
        save()
        Haptics.select()
    }

    private var communityPresetRow: some View {
        let scope = CommunityEQSettingsView.scope(account)
        let snapshots = communityPresets.list(scope: scope)
        let active = snapshots.first { item in
            gains.count == item.gains.count && zip(gains, item.gains).allSatisfy { abs($0 - $1) < 0.05 }
        }?.id
        return VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(t("Из сообщества"))
                    .sonarFont(.small, weight: .semibold)
                    .foregroundStyle(Theme.textSecondary)
                Spacer()
                Button {
                    cancelEditing()
                    if let editorOwner, editorOwner == CommunityEQSettingsView.owner(account) {
                        publicationDraft = CommunityEQDraft(owner: editorOwner, gains: gains)
                    } else {
                        publicationDraft = nil
                    }
                    showCommunityEQ = true
                } label: {
                    SonarIcon(.plus, size: 18)
                        .foregroundStyle(Theme.text)
                        .frame(width: 44, height: 44)
                        .background(Theme.plate, in: Circle())
                }
                .buttonStyle(PressableStyle(scale: 0.9))
                .accessibilityLabel(t("Открыть каталог эквалайзера"))
            }
            if !snapshots.isEmpty {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 130), spacing: 6)], spacing: 6) {
                    ForEach(snapshots) { snapshot in
                        let selected = active == snapshot.id
                        Button {
                            guard CommunityEQSettingsView.scope(account) == scope else { return }
                            apply(Equalizer.Preset(name: snapshot.name, gains: snapshot.gains))
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(snapshot.name).sonarFont(.small, weight: .semibold)
                                Text(snapshot.authorDisplayName).sonarFont(.meta)
                            }
                            .multilineTextAlignment(.leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                            .foregroundStyle(selected ? Theme.background : Theme.text)
                            .background(selected ? Theme.accent : Theme.plate, in: Capsule())
                        }
                        .buttonStyle(PressableStyle(scale: 0.95))
                        .accessibilityAddTraits(selected ? .isSelected : [])
                        .contextMenu {
                            Button(t("Удалить из добавленных"), role: .destructive) {
                                guard CommunityEQSettingsView.scope(account) == scope else { return }
                                communityPresets.remove(snapshot.id, scope: scope)
                            }
                        }
                    }
                }
                .disabled(!enabled)
                .opacity(enabled ? 1 : 0.4)
            }
        }
        .padding(.horizontal, 14)
    }

    private var presets: some View {
        let mine = userPresets
        let current = EqualizerUserPresets.matching(shown, user: mine)?.name
        return VStack(spacing: 8) {
            // Complete chips wrap into rows; never leave a cut-off action at the
            // trailing edge. The first three stock presets remain easy to reach.
            presetGrid {
                ForEach(Array(Equalizer.presets.prefix(3))) { preset in
                    presetChip(preset, on: preset.name == current, builtin: true)
                }
            }
            if mix == nil {
                Button {
                    newName = ""
                    naming = true
                } label: {
                    Text(t("Сохранить текущий"))
                        .sonarFont(.small, weight: .semibold)
                        .foregroundStyle(Theme.text)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .background(Theme.plate, in: Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.9))
            }
            presetGrid {
                ForEach(mine) { preset in
                    presetChip(preset, on: preset.name == current, builtin: false)
                        .contextMenu {
                            Button(t("Удалить"), role: .destructive) {
                                let list = EqualizerUserPresets.removing(preset.name, from: mine)
                                settings.set(EqualizerUserPresets.key, .string(EqualizerUserPresets.encode(list)))
                            }
                        }
                }
                ForEach(Array(Equalizer.presets.dropFirst(3))) { preset in
                    presetChip(preset, on: preset.name == current, builtin: true)
                }
            }
        }
        .padding(.horizontal, 14)
        .animation(Motion.spring, value: current)
        .animation(Motion.spring, value: mine.map(\.name))
    }

    private func presetGrid<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 94), spacing: 6)], spacing: 6, content: content)
    }

    /// Встроенные пресеты — «удержи, чтобы послушать» (как на ПК, `hold-preview.ts`), короткое касание применяет.
    /// Свои держать нельзя: долгое нажатие на них уже открывает меню «Удалить».
    @ViewBuilder
    private func presetChip(_ preset: Equalizer.Preset, on: Bool, builtin: Bool) -> some View {
        if mix != nil {
            Button {
                let name = builtin ? t(preset.name) : preset.name
                mix?.pick(.init(name: name, gains: preset.gains))
                Haptics.select()
            } label: { chipLabel(preset, on: on, builtin: builtin) }
            .buttonStyle(PressableStyle(scale: 0.94))
        } else if builtin {
            chipLabel(preset, on: on, builtin: true)
                .overlay {
                    if peek?.name == preset.name {
                        Capsule().strokeBorder(Theme.accent, lineWidth: 2)
                            .transition(.opacity)
                    }
                }
                .scaleEffect(pressed == preset.name ? 0.94 : 1)
                .animation(Motion.quick, value: pressed)
                .contentShape(Capsule())
                .onTapGesture {
                    if !gate.consumeTap() { apply(preset) }
                }
                .onLongPressGesture(minimumDuration: HoldGate.delay, maximumDistance: 12, perform: {
                    handle(gate.fired(), preset)
                }, onPressingChanged: { pressing in
                    pressed = pressing ? preset.name : nil
                    handle(gate.pressChanged(pressing), preset)
                })
                .onDisappear {
                    // Прокрутка ленивого ряда может убрать чип до отпускания пальца.
                    guard pressed == preset.name || peek?.name == preset.name else { return }
                    pressed = nil
                    handle(gate.cancel(), nil)
                }
                .accessibilityAddTraits(.isButton)
                .accessibilityHint(t("Удерживай, чтобы послушать, не применяя"))
        } else {
            Button { apply(preset) } label: { chipLabel(preset, on: on, builtin: false) }
                .buttonStyle(PressableStyle(scale: 0.94))
        }
    }

    private func chipLabel(_ preset: Equalizer.Preset, on: Bool, builtin: Bool) -> some View {
        Text(builtin ? t(preset.name) : preset.name)
            .sonarFont(.small, weight: .semibold)
            .foregroundStyle(on ? Theme.accentInk : Theme.text)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 8)
            .padding(.vertical, 8)
            .frame(maxWidth: .infinity, minHeight: 44)
            .fixedSize(horizontal: false, vertical: true)
            .background(on ? AnyShapeStyle(Theme.accent) : AnyShapeStyle(Theme.plate), in: Capsule())
    }

    private func apply(_ preset: Equalizer.Preset) {
        if mix != nil { mix?.pick(preset); return }
        withAnimation(Motion.spring) { gains = preset.gains }
        save()
        Haptics.select()
    }

    /// Включить предпросмотр или вернуть рабочую кривую. Звук — только в тап (`AudioTap`), настройки не пишем.
    private func handle(_ action: HoldGate.Action?, _ preset: Equalizer.Preset?) {
        switch action {
        case .begin:
            guard let preset else { return }
            withAnimation(Motion.spring) { peek = preset }
            push(preset.gains)
            Haptics.select()
        case .end:
            withAnimation(Motion.spring) { peek = nil }
            engine.equalizer.resetPreview()
        case nil:
            break
        }
    }

    private func push(_ curve: [Double]) {
        engine.equalizer.audition = nil
        engine.equalizer.preview = curve
    }

    private func save() {
        if !engine.saveEq(gains) { gains = engine.eqGains }
    }
}


private struct StereoCheckCard: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.scenePhase) private var scenePhase
    @State private var outputVolume = AVAudioSession.sharedInstance().outputVolume

    private var check: StereoCheckPlayer { engine.stereoCheck }
    private var access: StereoCheck.Access { outputVolume > 0 ? engine.stereoCheckAccess : .muted }

    private var hint: String {
        if check.running { return t("Два тихих сигнала за 2 секунды. Сначала слева, затем справа.") }
        switch access {
        case .busy: return t("Приостанови воспроизведение перед проверкой.")
        case .muted: return t("Звук выключен")
        case .ready:
            return check.failed ? t("Не удалось проверить каналы") : t("Два тихих сигнала за 2 секунды. Сначала слева, затем справа.")
        }
    }

    var body: some View {
        PlayerCard(title: t("Проверка стереоканалов"), footer: hint) {
            HStack {
                marker(.left, t("Левый канал"))
                marker(.right, t("Правый канал"))
            }
            .padding(.horizontal, Sp.s3)
            .padding(.vertical, Sp.s2)
            SecondaryButton(title: check.running ? t("Остановить") : t("Проверить")) {
                if check.running { check.stop() }
                else if scenePhase == .active { engine.startStereoCheck() }
            }
            .disabled(!check.running && (access == .busy || access == .muted))
            .padding(.horizontal, Sp.s2)
        }
        .onDisappear { check.stop() }
        .onChange(of: scenePhase) { _, phase in if phase != .active { check.stop() } }
        .onReceive(AVAudioSession.sharedInstance().publisher(for: \.outputVolume).receive(on: RunLoop.main)) { level in
            outputVolume = level
            if level <= 0 { check.stop() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification).receive(on: RunLoop.main)) { _ in check.stop() }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification).receive(on: RunLoop.main)) { _ in check.stop() }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.mediaServicesWereLostNotification).receive(on: RunLoop.main)) { _ in check.stop() }
    }

    private func marker(_ channel: StereoCheck.Channel, _ title: String) -> some View {
        let active = channel == check.channel
        return HStack(spacing: Sp.s1) {
            SonarIcon(.volume, size: 20).opacity(active ? 1 : 0).accessibilityHidden(true)
            Text(title).sonarFont(.small, weight: .medium).fixedSize(horizontal: false, vertical: true)
        }
        .foregroundStyle(active ? Theme.accent : Theme.textSecondary)
        .frame(maxWidth: .infinity)
        .accessibilityAddTraits(active ? .isSelected : [])
    }
}
