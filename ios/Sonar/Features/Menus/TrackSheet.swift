import SwiftUI
import UIKit

/// Лист трека (`IMG_6774`): сверху обложка во всю ширину, растворяется в фон, на ней название,
/// исполнитель и знак сервиса; капсула ♥ · + · в очередь · поделиться; ниже — Следующим, Волна по
/// треку, Перейти к артисту, Открыть альбом, Скачать (в Sonar, играет без сети — «Скачанные»), у играющего
/// трека — Устройства и Таймер сна (только с настройкой `player.sleep_button`), Копировать
/// название, Настроение трека (свои теги), Не интересно, «Чаще · Реже · Никогда» для артиста, Удалить из плейлиста (если трек в списке). «+» — свои плейлисты Sonar (`AddToPlaylistSheet`).
struct TrackSheet: View {
    let item: TrackMenuItem
    var fromFullPlayer = false
    var onLyricCard: (() -> Void)? = nil
    @Environment(PlaybackEngine.self) private var engine
    @Environment(LibraryStore.self) private var library
    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(SettingsStore.self) private var settings
    @Environment(\.dismiss) private var dismiss
    @State private var addToPlaylist = false
    @State private var removingHere = false
    @State private var showDevices = false
    @State private var showSleep = false
    /// «Сведение» — из «⋯» играющего трека (в плеере внизу только «Т» и «Звук», IOS_COMPACT Э5).
    @State private var showBlend = false
    @State private var preparedFile: (ref: String, url: URL)?
    /// «Играть из» — свой лист: двойники ищутся при открытии.
    @State private var showSource = false
    /// «Настроение трека» — свои теги для волны и умных плейлистов.
    @State private var showMoods = false
    /// «Поделиться»: ищем двойников (≤ 4 с), потом системный лист со ссылкой на сайт.
    @State private var sharing = false
    @State private var shareItem: ShareItem?
    /// «Предложить другу» (PACK_2 §13) — свой лист со списком друзей.
    @State private var suggest = false
    /// «Отменить подбор по темпу» нажали в этом листе: лист не закрываем, итога не будет.
    @State private var tempoCancelledHere = false

    /// Трек в меню — тот, что играет: тогда есть «Устройства» и «Таймер сна».
    private var isCurrent: Bool { engine.current?.ref == track.ref }
    /// Подбор «В темпе трека» идёт (живёт в движке, а не в листе) — в меню любого трека вместо запуска «Отменить», как на ПК.
    private var tempoSearching: Bool { engine.tempoSearchRef != nil }

    private var track: Track { item.track }

    private func permitted() -> Bool {
        if let reason = item.occurrence?.blockedReason {
            done(reason)
            return false
        }
        return true
    }

    /// Главный артист (у совместного трека — первый) — для «Чаще · Реже · Никогда».
    private var mainArtistName: String {
        (track.artists.first?.name ?? track.artist).trimmingCharacters(in: .whitespacesAndNewlines)
    }
    private var downloads: DownloadStore { DownloadStore.shared }
    /// «Играть из» — у треков сервисов (не файлов с телефона) и не в офлайне: там ничего не найти.
    private var canPickSource: Bool {
        !OfflineFlag.isOn && ServiceRegistry.service(of: track.ref).map { $0 != .local } == true
    }
    /// «Предложить другу» — с аккаунтом, не в офлайне и не файл с телефона (у друга его нет).
    private var canSuggest: Bool { canPickSource && FriendsStore.shared.available }
    /// Что выбрано: «Авто» или сервис.
    private var sourceSubtitle: String {
        guard let id = library.source(for: track.ref) else { return t("Авто") + " · " + t("как решит Sonar") }
        return t(ServiceRegistry.info(id).name)
    }

    /// Выбранные теги через запятую; тегов нет — зачем они.
    private var moodsSubtitle: String {
        let keys = library.moods(for: track.ref)
        guard !keys.isEmpty else { return t("Sonar Mix и умные плейлисты верят тегу сильнее жанра") }
        return keys.map(TrackMoods.label).joined(separator: ", ")
    }

    /// Это формат текущего потока, а не выбор качества. Строка не нажимается.
    @State private var showsSignal = false
    @State private var signalRows = [PlaybackSignalRow]()

    @ViewBuilder
    private func playbackQualityRow(_ quality: String) -> some View {
        SheetMenuRow(icon: .waveLine, title: t("Качество аудио"), subtitle: quality) {
            showsSignal.toggle()
        }
        if showsSignal {
            VStack(alignment: .leading, spacing: Sp.s3) {
                if signalRows.isEmpty {
                    Text(t("Сведения появятся после начала воспроизведения"))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                }
                ForEach(signalRows) { row in
                    VStack(alignment: .leading, spacing: Sp.s1) {
                        Text(t(row.id)).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                        Text(verbatim: row.value).sonarFont(.small).foregroundStyle(Theme.text)
                    }
                    .accessibilityElement(children: .combine)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, Sp.s4)
            .padding(.bottom, Sp.s3)
            .task(id: quality) {
                signalRows = []
                while !Task.isCancelled {
                    let rows = await engine.audioSignalRows(for: track.ref)
                    guard !Task.isCancelled else { return }
                    signalRows = rows
                    do { try await Task.sleep(for: .seconds(1)) } catch { return }
                }
            }
            .onDisappear { signalRows = [] }
        }
    }

    private var roomTrackRow: some View {
        let live = RoomLive.shared
        return Group {
            if !PrivateSession.shared.active, !RemovedTracks.shared.refs.contains(track.ref),
               let action = live.trackAction(track) {
                SheetMenuRow(icon: .queue, title: action.edit ? t("В очередь комнаты") : t("Предложить в комнату")) {
                    guard permitted(), !PrivateSession.shared.active, !RemovedTracks.shared.refs.contains(track.ref),
                          live.submitTrack(track, using: action) else { return }
                    done(nil)
                }
            }
        }
    }

    /// Only in the playing track's overflow. Keep the sheet open so a second tap can timestamp
    /// recovery without seeking, restarting, switching the audio route, or sending the log.
    @ViewBuilder
    private var outputMarkerRows: some View {
        if let marker = engine.currentOutputMarker {
            Text(t("Метка сохранена в журнале. Изменился звук?"))
                .sonarFont(.meta)
                .foregroundStyle(Theme.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            SheetMenuRow(icon: .volume, title: t("Звук вернулся")) {
                guard isCurrent, marker == engine.currentOutputMarker else { return }
                engine.reportMarkedOutput(heard: true)
            }
            SheetMenuRow(icon: .volumeOff, title: t("Все еще тихо")) {
                guard isCurrent, marker == engine.currentOutputMarker else { return }
                engine.reportMarkedOutput(heard: false)
            }
        } else {
            SheetMenuRow(icon: .waveLine, title: t("Нет звука"),
                         subtitle: t("Отметить момент в журнале, не меняя воспроизведение")) {
                guard isCurrent, engine.currentOutputMarker == nil else { return }
                if !engine.markMissingSound() { router.say(t("Сначала выбери трек")) }
            }
        }
    }

    var body: some View {
        scrollingMenu {
            VStack(alignment: .leading, spacing: 0) {
                if VisualBeta.enabled {
                    VisualSongHeader(track: track)
                        .padding(.horizontal, Sp.gutter)
                        .padding(.top, Sp.s5)
                } else { banner }
                VStack(alignment: .leading, spacing: 0) {
                    capsule
                        .padding(.top, VisualBeta.enabled ? Sp.s2 : 22)
                    if VisualBeta.enabled { Divider() }
                    if let reason = engine.waveWhy(for: track) {
                        whyNote(reason)
                            .padding(.top, 12)
                    }
                    VStack(spacing: 4) {
                        if fromFullPlayer, isCurrent { outputMarkerRows }
                        roomTrackRow
                        if engine.canReduceWave(track) {
                            SheetMenuRow(icon: .minusCircle, title: t("Меньше такого"),
                                         subtitle: t("В этом миксе будет меньше треков этого артиста.")) {
                                guard permitted(), let undo = engine.reduceWave(track) else { return }
                                dismiss()
                                router.say(t("В этом миксе будет меньше треков этого артиста."), seconds: 8, actions: [
                                    Router.ToastAction(label: t("Отменить")) { [engine] in engine.undoReduceWave(undo) }
                                ])
                            }
                        }
                        SheetMenuRow(icon: .next, title: t("Следующим"), subtitle: VisualBeta.enabled ? engine.repeatHint : (engine.repeatHint ?? t("Сыграет после текущего"))) {
                            guard permitted() else { return }
                            engine.enqueue(track, next: true, occurrence: item.occurrence)
                            done(engine.repeatHint ?? t("Сыграет следующим"))
                        }
                        if engine.canPlanQueue, track.available, !RemovedTracks.shared.refs.contains(track.ref),
                           OfflineMode.shared.filter.isAvailable(track.ref) {
                            planRow(.album, title: t("После этого альбома"))
                            planRow(.manual, title: t("После ручных"))
                        }
                        if fromFullPlayer, isCurrent, engine.quality != nil {
                            playbackQualityRow(PlayerPlaybackQualityLabel.display(engine.quality) ?? (engine.isHLS ? "HLS" : t("Что реально играет")))
                        }
                        if VisualBeta.enabled { Divider().padding(.leading, 40) }
                        SheetMenuRow(icon: .wave, title: t("Sonar Mix по треку"), subtitle: VisualBeta.enabled ? nil : t("Подборка похожего")) {
                            guard permitted() else { return }
                            engine.playWave(from: track)
                            done(nil)
                        }
                        if engine.fixedTempoActive {
                            SheetMenuRow(icon: .wave, title: t("Выйти из режима темпа"),
                                         subtitle: engine.fixedTempoBpm.map { t("От {bpm} BPM", ["bpm": String(Int($0.rounded()))]) } ?? t("Подбор по звучанию")) {
                                engine.endFixedTempo()
                                done(nil)
                            }
                        }
                        if !engine.fixedTempoActive || !isCurrent || tempoSearching {
                            SheetMenuRow(icon: .wave, title: t(tempoSearching ? "Отменить подбор по темпу" : "В темпе трека"),
                                         subtitle: tempoSearching ? t("Ищу треки в этом темпе…") : t("Подбор по звучанию")) {
                                if tempoSearching {
                                    // отмена кнопкой этого листа: итога не будет, закрывать по нему лист не нужно
                                    tempoCancelledHere = true
                                    engine.cancelFixedTempo()
                                } else {
                                    guard permitted() else { return }
                                    engine.startFixedTempo(from: track, occurrence: item.occurrence)
                                }
                            }
                        }
                        if VisualBeta.enabled { Divider().padding(.leading, 40) }
                        if let artist = track.artists.first {
                            SheetMenuRow(icon: .user, title: "Перейти к артисту", subtitle: artist.name) {
                                let route = Route.artist(ref: artist.ref, name: artist.name)
                                dismiss()
                                router.push(route, on: chrome.tab, chrome: chrome)
                            }
                        }
                        if let album = track.album {
                            SheetMenuRow(icon: .album, title: "Открыть альбом", subtitle: album.title) {
                                let route = Route.album(ref: album.ref, title: album.title)
                                dismiss()
                                router.push(route, on: chrome.tab, chrome: chrome)
                            }
                        }
                        downloadRow
                            .task(id: track.ref) { await readPreparedFile(track.ref) }
                        coverRows
                        SheetMenuRow(icon: .sparkles, title: t("Настроение трека"), subtitle: VisualBeta.enabled && library.moods(for: track.ref).isEmpty ? nil : moodsSubtitle) {
                            showMoods = true
                        }
                        if VisualBeta.enabled { Divider().padding(.leading, 40) }
                        if canPickSource {
                            SheetMenuRow(icon: .transfer, title: t("Играть из"), subtitle: sourceSubtitle) {
                                guard permitted() else { return }
                                showSource = true
                            }
                        }
                        SheetMenuRow(icon: .search, title: t("Найти другие версии"),
                                     subtitle: OfflineFlag.isOn ? t("Недоступно в офлайн-режиме") :
                                        (SearchSeed.versionQuery(track) == nil ? t("Нет подходящих данных для поиска") : nil),
                                     enabled: !OfflineFlag.isOn && SearchSeed.versionQuery(track) != nil &&
                                        item.lookupOwner == RemoteLibraryScope.ownerKey) {
                            guard permitted(), router.requestTrackVersions(item) else { return }
                            dismiss()
                            router.playerOpen = false
                            router.popToRoot(.search)
                            chrome.select(.search)
                        }
                        if isCurrent {
                            if let onLyricCard {
                                SheetMenuRow(icon: .imagePlus, title: t("Карточка со строками")) {
                                    guard permitted(), isCurrent else { return }
                                    onLyricCard()
                                }
                            }
                            SheetMenuRow(icon: .computer, title: t("Устройства"), subtitle: VisualBeta.enabled ? nil : t("Выбрать, где играет музыка")) {
                                showDevices = true
                            }
                            SheetMenuRow(icon: .crossfade, title: t("Сведение"), subtitle: VisualBeta.enabled ? nil : t("Сведение и сет")) {
                                showBlend = true
                            }
                            if settings.bool("player.sleep_button") {
                                SheetMenuRow(icon: .moon, title: t("Таймер сна"),
                                             subtitle: engine.sleep == nil ? t("Остановить музыку через заданное время")
                                                 : t("Включён — нажми, чтобы изменить")) {
                                    showSleep = true
                                }
                            }
                        }
                        if let url = track.url, let service = ServiceRegistry.service(of: track.ref) {
                            SheetMenuRow(icon: .link, title: t("Ссылка на {service}", ["service": t(ServiceRegistry.info(service).name)]),
                                         subtitle: url) {
                                UIPasteboard.general.string = url
                                done(t("Ссылка скопирована"))
                            }
                        }
                        SheetMenuRow(icon: .copy, title: t("Копировать название"), subtitle: CopyText.track(track)) {
                            UIPasteboard.general.string = CopyText.track(track)
                            done(t("Название скопировано"))
                        }
                        if canSuggest {
                            SheetMenuRow(icon: .userHeart, title: t("Предложить другу")) {
                                suggest = true
                            }
                        }
                        SheetMenuRow(icon: .dislike, title: library.isDisliked(track.ref) ? "Снова интересно" : "Не интересно",
                                     subtitle: library.isDisliked(track.ref) ? "Вернётся в подборки" : "Не попадётся в подборках") {
                            let was = library.isDisliked(track.ref)
                            // 👎 через плеер: если трек играет — сразу следующий
                            if was { library.toggleDislike(track) } else { engine.dislike(track) }
                            done(was ? "Трек вернётся в подборки" : "Больше не попадётся в подборках")
                        }
                        if !ArtistPrefs.key(mainArtistName).isEmpty {
                            artistTaste(mainArtistName)
                        }
                        if let remove = item.remove {
                            SheetMenuRow(icon: .minusCircle, title: "Удалить из плейлиста", tint: Theme.danger) {
                                removingHere = true
                                dismiss()
                                remove()
                            }
                        }
                    }
                    .padding(.top, VisualBeta.enabled ? Sp.s1 : 20)
                    .padding(.horizontal, VisualBeta.enabled ? 0 : 6)
                }
                .padding(.horizontal, Theme.gutter)
            }
            .padding(.bottom, 30)
        }
        .onChange(of: item.occurrence?.blockedReason, initial: true) { _, reason in
            if let reason, !removingHere { done(reason) }
        }
        .onChange(of: engine.tempoSearchRef) { old, new in
            // идущий подбор кончился (любой трек: лист B показывал подбор, запущенный из листа A): тост приложения лежит
            // под листом, поэтому лист закрываем; отмена кнопкой этого же листа — оставляем
            guard old != nil, new == nil else { return }
            if tempoCancelledHere { tempoCancelledHere = false } else { dismiss() }
        }
        .onDisappear {
            // меню закрыли, а подбор идёт: он живёт в движке и не обрывается, итог придёт тостом
            if engine.tempoSearchRef == track.ref { engine.message = t("Ищу треки в этом темпе…") }
        }
        .presentationDetents([.fraction(0.86), .large])
        .presentationDragIndicator(.hidden)
        .presentationCornerRadius(30)
        .presentationBackground(.clear)
        .sheet(item: $shareItem) { item in
            VStack(spacing: 0) {
                if let note = item.note {
                    Text(note)
                        .font(.system(size: 13.5))
                        .foregroundStyle(Theme.textSecondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, Theme.gutter)
                        .padding(.top, 16)
                        .padding(.bottom, 8)
                }
                ActivitySheet(items: [CopyText.track(track), item.url]) { _ in }
            }
            .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showDevices) {
            DevicePickerSheet()
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showSource) {
            TrackSourceSheet(track: track) { message in
                showSource = false
                if !message.isEmpty { done(message) }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.top, 28)
            .frame(maxHeight: .infinity, alignment: .top)
            .presentationDetents([.height(360)])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showMoods) {
            TrackMoodsSheet(track: track)
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 28)
                .frame(maxHeight: .infinity, alignment: .top)
                .presentationDetents([.height(240)])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $suggest) {
            SuggestToFriendSheet(track: track) { message in
                suggest = false
                done(message)
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.top, 28)
            .frame(maxHeight: .infinity, alignment: .top)
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $showBlend) {
            BlendSheet()
                .presentationDetents([.fraction(0.8), .large])
                .presentationBackground(.ultraThinMaterial)
        }
        .sheet(isPresented: $showSleep) {
            SleepTimerSection()
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 28)
                .frame(maxHeight: .infinity, alignment: .top)
                .presentationDetents([.height(390)])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
        .sheet(isPresented: $addToPlaylist) {
            AddToPlaylistSheet(tracks: [track], stillCurrent: { item.occurrence?.blockedReason == nil }) { message in
                // закрыть оба листа разом (вложенный и лист трека) и показать плашку; dismiss, а не
                // router.trackMenu — лист открывается и из полного плеера, своим `sheet`
                addToPlaylist = false
                dismiss()
                router.say(message)
            }
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
        }
    }

    private func scrollingMenu<Content: View>(@ViewBuilder content: @escaping () -> Content) -> some View {
        GeometryReader { viewport in
            ScrollView {
                content()
                    .trackSheetContentBacking(Theme.background, viewportHeight: viewport.size.height)
            }
            .scrollIndicators(.hidden)
            .scrollBounceBehavior(.basedOnSize)
        }
    }

    /// «Чаще · Реже · Никогда» для главного артиста (`ArtistPrefs`, как в меню трека на ПК).
    private func artistTaste(_ name: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(t("{name} в Sonar Mix", ["name": name]))
                .font(.system(size: 13.5))
                .foregroundStyle(Theme.textSecondary)
                .lineLimit(1)
            ArtistTasteChips(name: name) { level in
                let message: String = switch level {
                case .more?: t("Будем ставить {name} чаще", ["name": name])
                case .less?: t("Будем ставить {name} реже", ["name": name])
                case .never?: t("{name} больше не попадёт в Sonar Mix и похожие", ["name": name])
                case nil: t("{name} — снова как обычно", ["name": name])
                }
                done(message)
            }
        }
        .padding(.vertical, 8)
    }

    private var banner: some View {
        ZStack(alignment: .bottomLeading) {
            CoverImage(url: track.coverURL, cornerRadius: 0)
                .frame(height: 170)
                .frame(maxWidth: .infinity)
                .clipped()
                .overlay(
                    LinearGradient(colors: [.clear, Theme.background.opacity(0.55), Theme.background],
                                   startPoint: .init(x: 0.5, y: 0.25), endPoint: .bottom)
                )
            HStack(alignment: .bottom) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(track.title)
                        .font(.system(size: 26, weight: .bold))
                        .foregroundStyle(Theme.text)
                        .lineLimit(2)
                        .textSelection(.enabled)
                    Text(track.artist)
                        .font(.system(size: 17))
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(1)
                        .textSelection(.enabled)
                }
                Spacer(minLength: 12)
                if let id = ServiceRegistry.service(of: track.ref), id != .local {
                    SonarIcon(LibraryServices.icon(id), size: 30)
                        .foregroundStyle(Theme.text)
                        .accessibilityLabel(t(ServiceRegistry.info(id).name))
                }
            }
            .padding(.horizontal, Theme.gutter)
            .padding(.bottom, 4)
        }
    }

    /// «Почему этот трек» — у треков Sonar Mix: откуда он пришёл.
    private func whyNote(_ reason: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            SonarIcon(.info, size: 16)
                .foregroundStyle(Theme.accent)
            VStack(alignment: .leading, spacing: 2) {
                Text(t("Почему этот трек"))
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(Theme.textSecondary)
                Text(reason)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .background(Theme.accent.opacity(0.1), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .accessibilityElement(children: .combine)
    }

    private var capsule: some View {
        let liked = library.isLiked(track)
        return HStack(spacing: 0) {
            capsuleButton(.heart, filled: liked, tint: liked ? Theme.accent : nil, label: liked ? "Убрать из Любимых" : "В Любимые") {
                withAnimation(Motion.spring) { library.toggleLike(track) }
            }
            capsuleButton(.plus, label: t("Добавить в плейлист")) {
                guard permitted() else { return }
                addToPlaylist = true
            }
            capsuleButton(.queue, label: "В очередь") {
                guard permitted() else { return }
                engine.enqueue(track, next: false, occurrence: item.occurrence)
                done("Добавлено в очередь")
            }
            if ShareLinkCodec.canShare(track) {
                Button(action: share) {
                    ZStack {
                        SonarIcon(.share, size: 24).opacity(sharing ? 0 : 1)
                        if sharing { ProgressView().tint(Theme.text) }
                    }
                    .foregroundStyle(Theme.text)
                    .frame(maxWidth: .infinity, minHeight: VisualBeta.enabled ? 48 : 56)
                    .contentShape(Rectangle())
                    .animation(Motion.spring, value: sharing)
                }
                .buttonStyle(.plain)
                .disabled(sharing)
                .accessibilityLabel(t("Поделиться"))
            }
        }
        .background(VisualBeta.enabled ? Color.clear : Theme.raised.opacity(0.7), in: Capsule())
    }

    private func capsuleButton(_ icon: IconName, filled: Bool = false, tint: Color? = nil, label: String,
                               action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            SonarIcon(icon, filled: filled, size: 24)
                .foregroundStyle(tint ?? Theme.text)
                .frame(maxWidth: .infinity, minHeight: VisualBeta.enabled ? 48 : 56)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.85))
        .accessibilityLabel(label)
    }

    /// Название состояния относится к файлу для сведения, а не к одному расчёту темпа.
    /// Каталог склеек и результаты анализа читаем вне главного потока, без нового запроса к сервису.
    private func readPreparedFile(_ ref: String) async {
        preparedFile = nil
        guard ServiceRegistry.service(of: ref) == .sc else { return }
        let known = BlendAnalysisHub.shared.peek(ref) != nil
        let result = await Task.detached(priority: .utility) { () -> URL? in
            guard let file = BlendStitchCache.shared.localURL(ref),
                  known || BlendAnalysisFiles.read([ref], in: BlendAnalysisFiles.directory)[ref] != nil else { return nil }
            return file
        }.value
        guard !Task.isCancelled, let result, ref == track.ref else { return }
        preparedFile = (ref, result)
    }

    private var storedAudio: StoredAudio {
        let ref = track.ref
        return StoredAudio.status(downloaded: downloads.localURL(ref),
                                  temporary: [WaveCache.shared.localURL(ref), TrackCache.shared.localURL(ref),
                                              RecentCache.shared.localURL(ref)],
                                  prepared: preparedFile?.ref == ref ? preparedFile?.url : nil)
    }

    /// Скачивание: у файла с телефона строки нет — он и так на устройстве (как на ПК, `TrackMenu.svelte`). В офлайне
    /// строка остаётся: «Удалить загрузку» нужна и без сети.
    @ViewBuilder
    private var downloadRow: some View {
        if ServiceRegistry.service(of: track.ref) == .local {
            EmptyView()
        } else if let progress = downloads.progress[track.ref] {
            SheetMenuRow(icon: .download, title: t("Скачивается…"), subtitle: "\(Int(progress * 100)) %", enabled: false) {}
        } else {
            let audio = storedAudio
            let label = t(audio.rawValue)
            if audio == .downloaded {
                SheetMenuRow(icon: .trash, title: t("Удалить загрузку"), subtitle: label) {
                    downloads.remove(track.ref)
                    done("Загрузка удалена")
                }
            } else if OfflineMode.shared.isOn {
                SheetMenuRow(icon: .download, title: t("Скачать") + " · " + t("Офлайн"), subtitle: label, enabled: false) {}
            } else if !track.available {
                SheetMenuRow(icon: .download, title: t("Этот трек нельзя скачать"), subtitle: audio == .online ? nil : label,
                             enabled: false) {}
            } else {
                SheetMenuRow(icon: .download, title: t("Скачать"), subtitle: label) {
                    guard permitted() else { return }
                    downloads.download(track)
                    done(t("Скачиваю «{title}»", ["title": Self.unwrapQuotes(track.title)]))
                }
            }
        }
    }

    /// Название целиком в кавычках («Название», "Name", „Name“) — без крайних: тост ставит свои, иначе выйдет «««Название»».
    /// Кавычка только с одной стороны (`"Heroes" (Remastered)`) или внутри (`"Heroes" / "V-2 Schneider"`) — часть названия, не трогаем.
    /// **Менять в обоих местах: iOS и Android** (`DownloadMenuLogic.unwrapQuotes`).
    nonisolated static func unwrapQuotes(_ title: String) -> String {
        let quotes: Set<Character> = ["«", "»", "\"", "\u{201C}", "\u{201D}", "\u{201E}", "\u{201F}",
                                      "\u{2018}", "\u{2019}", "\u{201A}", "\u{2039}", "\u{203A}"]
        let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2, let first = trimmed.first, let last = trimmed.last,
              quotes.contains(first), quotes.contains(last) else { return title }
        let inner = String(trimmed.dropFirst().dropLast()).trimmingCharacters(in: .whitespacesAndNewlines)
        if inner.contains(where: { quotes.contains($0) }) { return title }
        return inner.isEmpty ? title : inner
    }

    /// Ссылка на страницу трека `try-sonar.ru/t/<код>` или `/t/#…` (docs/SPACE_SHARE_PROMPT.md §3, PACK_1 §2). Как на ПК
    /// (`quickShareLink`): лист открывается сразу по данным самого трека — код у сервера ≤ 1,5 с (повтор — из кэша),
    /// не вышло — длинная ссылка с честной подписью. Двойников (YouTube, SoundCloud, Яндекс — `MusicCore+Share.swift`)
    /// ищем уже после открытия и дописываем на сервер: код тот же, страница ссылки получает новые сервисы.
    private func share() {
        sharing = true
        let track = track
        let lang = currentLang().rawValue
        let by = AccountStore.shared.signedIn ? AccountStore.shared.user?.username : nil
        Task {
            guard let base = ShareLinkCodec.data(track, by: by) else {
                sharing = false
                return
            }
            // короткая `try-sonar.ru/t/<код>` от сервера; не вышло — длинная с данными в хэше
            let quick = await ShareLinkClient.quickCode(for: base)
            sharing = false
            guard let url = ShareLinkCodec.link(base, lang: lang, code: quick.code) else { return }
            // подпись внутри листа: тост роутера рисуется под листом трека и системным «Поделиться»
            let note = quick.failed ? t("Короткую ссылку получить не удалось — отправляю длинную") : nil
            shareItem = ShareItem(url: url, note: note)
            // не вошёл или офлайн — дописывать двойников на сервер некуда
            guard quick.asked else { return }
            let twins = await MusicCore.shared.shareTwins(for: track)
            guard let full = ShareLinkCodec.data(track, refs: twins.refs, urls: twins.urls, scFull: twins.scFull, by: by),
                  full != base else { return }
            await ShareLinkClient.enrich(full)
        }
    }

    /// «Скачать обложку» и аватары исполнителей (до трёх) — в «Фото» (`docs/COVER_SAVE.md`); в офлайне — нет.
    @ViewBuilder
    private var coverRows: some View {
        if CoverSaveAction.available(track.coverURL) {
            SheetMenuRow(icon: .pic, title: t("Скачать обложку"), subtitle: t("В «Фото»")) {
                let url = track.coverURL
                saveImage { url }
            }
        }
        if !OfflineFlag.isOn {
            let artists = Array(track.artists.filter { !$0.ref.isEmpty }.prefix(3))
            ForEach(artists, id: \.ref) { artist in
                SheetMenuRow(icon: .user,
                             title: artists.count > 1 ? t("Скачать аватар: {name}", ["name": artist.name]) : t("Скачать аватар исполнителя"),
                             subtitle: t("В «Фото»")) {
                    saveImage { await CoverSaveAction.avatarURL(artist) }
                }
            }
        }
    }

    private func saveImage(_ url: @escaping @MainActor () async -> String?) {
        let router = self.router
        dismiss()
        CoverSaveAction.run(url) { router.say($0) }
    }

    @ViewBuilder private func planRow(_ placement: QueuePlan.Placement, title: String) -> some View {
        if engine.plan(placement) != nil {
            SheetMenuRow(icon: .queue, title: title, subtitle: engine.repeatHint) {
                guard permitted(), engine.plan(placement) != nil else { return }
                engine.enqueue(track, next: false, occurrence: item.occurrence, placement: placement)
                done(engine.repeatHint ?? title)
            }
        }
    }

    private func done(_ message: String?) {
        dismiss()
        if let message { router.say(message) }
    }
}

/// Ссылка для системного листа «Поделиться».
private struct ShareItem: Identifiable {
    let url: URL
    /// Подпись над системным листом (например, «короткую получить не удалось»).
    let note: String?
    var id: String { url.absoluteString }
}

extension View {
    /// Заливка едет вместе с содержимым, не закрывая плеер/список в просвете сверху.
    /// Дополнительная высота снизу заполняет лист, даже когда его содержимое короткое.
    func trackSheetContentBacking(_ fill: Color, viewportHeight: CGFloat) -> some View {
        background {
            GeometryReader { content in
                fill.frame(width: content.size.width, height: content.size.height + viewportHeight)
            }
            .allowsHitTesting(false)
        }
    }
}
