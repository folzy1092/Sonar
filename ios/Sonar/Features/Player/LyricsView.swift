import SwiftUI
import UIKit

/// Вид текста — из `LyricsStore` (ключи `lyrics.mode` / `size` / `style` / `animation`, SETTINGS.md,
/// общие с ПК-клиентом).
struct LyricsLook: Equatable {
    var words: Bool
    var size: LyricsSize
    var style: LyricsTextStyle
    var animation: LyricsAnimation

    @MainActor
    static func current() -> LyricsLook {
        let store = LyricsStore.shared
        return LyricsLook(words: store.mode == .words, size: store.size, style: store.style, animation: store.animation)
    }
}

/// Позиция трека между тиками плеера (они раз в 0,25 с): последняя известная + сколько прошло, если играет.
/// Нужна караоке — слова закрашиваются плавно, без ступенек.
@MainActor
@Observable
final class SmoothClock {
    private var base: Double?
    private var at = Date()
    private var running = false
    private var rate: Double = 1
    @ObservationIgnored private var lastPresented: (date: Date, position: Double)?

    func sync(position: Double, playing: Bool, rate: Float, at instant: Date = Date(), reset: Bool = false) {
        // Запоздалый замер не возвращает текст назад. Кадр, рассчитанный позже
        // момента нового замера, не ограничивает часы после этого замера.
        if reset || lastPresented.map({ $0.date > instant }) == true
            || base.map({ $0 - position > LyricsPlaybackClock.hardSync }) == true {
            lastPresented = nil
        }
        base = position
        at = instant
        running = playing
        self.rate = Double(rate)
    }

    func suspend() { running = false }

    func time(at date: Date, fallback: Double = 0) -> Double {
        guard let base else { return fallback }
        let projected = running ? base + max(0, date.timeIntervalSince(at)) * rate : base
        let presented = max(projected, lastPresented?.position ?? projected)
        lastPresented = (max(date, lastPresented?.date ?? date), presented)
        return presented
    }
}

/// Текст песни (`IMG_6787..6790`): крупные строки по центру (PLAYER_D4 §3.2), текущая — яркая и чёткая, остальные — тише и
/// размыты по расстоянию (формулы `LyricsMotion` = motion.ts ПК-клиента). По словам — слова текущей строки
/// закрашиваются по мере пения; в паузах — три точки. Текущая строка едет к ~40 % высоты. Тап по строке —
/// перемотка к ней; любое касание сообщает `onTouch` (полный плеер показывает кнопки).
struct LyricsView: View {
    let lyrics: Lyrics
    let offset: Double
    let look: LyricsLook
    let translation: [Int: String]
    @Binding var tools: Bool
    /// Сверху и снизу — место под кнопки плеера, чтобы первая и последняя строки не прятались.
    var topInset: CGFloat = 120
    var bottomInset: CGFloat = 260
    let onSeek: @MainActor (Double) -> Void
    let onTouch: @MainActor () -> Void

    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var clock = SmoothClock()
    @State private var manual = false
    @State private var scrolling = false
    @State private var reading = LyricsReading()
    @State private var selecting = false
    @State private var query = ""
    @State private var scrollY: CGFloat = 0
    @State private var returnY: CGFloat = 0
    @State private var scroll = ScrollPosition(idType: Int.self)
    @FocusState private var typing: Bool

    private var browsing: Bool { tools || manual }
    private var range: Range<Double>? { reading.interval(in: lyrics, offset: offset, duration: engine.duration) }

    private struct Sample: Equatable {
        let position: Double
        let playing: Bool
        let rate: Float
        let seekRevision: Int
    }

    // Скрытый текст и текст без синхронизации не подписываются на тики деки.
    private var sample: Sample? {
        guard scenePhase == .active, lyrics.synced else { return nil }
        return Sample(position: engine.position, playing: engine.lyricsAreAdvancing, rate: engine.heardRate,
                      seekRevision: engine.lyricsSeekRevision)
    }

    private func find() {
        reading.search(query, in: lyrics, layers: [translation, LyricsStore.shared.shownTransliteration])
        if let found = reading.found { scroll.scrollTo(id: found, anchor: .center) }
    }

    private func follow() {
        typing = false
        manual = false
        selecting = false
        query = ""
        reading = LyricsReading()
        if lyrics.synced {
            let position = clock.time(at: Date(), fallback: engine.position)
            let now = LyricsClock.activeLine(lyrics.lines, at: position + offset) ?? 0
            scroll.scrollTo(id: now, anchor: UnitPoint(x: 0.5, y: LyricsMotion.anchor))
        } else {
            scroll.scrollTo(y: returnY)
        }
    }

    private func moveHit(_ step: Int) {
        reading.move(step)
        if let found = reading.found { scroll.scrollTo(id: found, anchor: .center) }
    }

    @ViewBuilder private var readingBar: some View {
        if tools {
            VStack(spacing: 4) {
                if selecting {
                    Text(reading.selection == nil ? t("Выбери строку или границы фрагмента") :
                            range == nil || !engine.canLoopLyrics ? t("Фрагмент недоступен") : t("Повтор фрагмента"))
                        .font(.subheadline).multilineTextAlignment(.center)
                    HStack {
                        Button(t("Найти в тексте")) {
                            selecting = false
                            reading = LyricsReading()
                            typing = true
                        }
                        Spacer()
                        Button(t("Повторять")) {
                            if let range, engine.startLyricLoop(range) { tools = false }
                        }
                        .disabled(range == nil || !engine.canLoopLyrics)
                    }.frame(minHeight: 44)
                } else {
                    HStack(spacing: 2) {
                        TextField(t("Найти в тексте"), text: $query)
                            .focused($typing).autocorrectionDisabled().submitLabel(.search)
                            .onSubmit { moveHit(1) }
                            .onChange(of: query) { _, _ in find() }
                            .onChange(of: translation) { _, _ in find() }
                            .onChange(of: LyricsStore.shared.shownTransliteration) { _, _ in find() }
                        if !reading.matches.isEmpty {
                            Text("\(reading.ordinal)/\(reading.matches.count)").font(.caption.monospacedDigit())
                        }
                        ForEach([-1, 1], id: \.self) { step in
                            Button { moveHit(step) } label: {
                                SonarIcon(.chevronDown, size: 20).rotationEffect(.degrees(step < 0 ? 180 : 0))
                                    .frame(width: 44, height: 44).contentShape(Rectangle())
                            }
                            .accessibilityLabel(step < 0 ? t("Предыдущее совпадение") : t("Следующее совпадение"))
                            .disabled(reading.matches.count < 2)
                        }
                    }
                    if !query.isEmpty && reading.matches.isEmpty { Text(t("Не найдено")).font(.caption) }
                    HStack {
                        Button(t("Вернуться к чтению")) { tools = false }
                        if lyrics.synced, engine.canLoopLyrics || engine.lyricLoop != nil {
                            Spacer()
                            Button(engine.lyricLoop != nil ? t("Остановить повтор") : t("Повтор фрагмента")) {
                                if engine.lyricLoop != nil { engine.stopLyricLoop() }
                                else {
                                    typing = false
                                    selecting = true
                                    query = ""
                                    reading = LyricsReading()
                                }
                            }
                        }
                    }.frame(minHeight: 44)
                }
            }
            .font(.subheadline.weight(.semibold))
            .tint(.white)
            .padding(.horizontal, 14).padding(.vertical, 6)
            .background { PlayerSurfaceFill(shape: RoundedRectangle(cornerRadius: 22), role: .lyrics) }
        } else if engine.lyricLoop != nil {
            HStack {
                if engine.lyricLoop != nil {
                    Button(t("Остановить повтор")) { engine.stopLyricLoop() }
                }
            }
            .font(.subheadline.weight(.semibold)).tint(.white)
            .padding(.horizontal, 16).frame(minHeight: 44)
            .background { PlayerSurfaceFill(shape: Capsule(), role: .lyrics) }
        }
    }

    var body: some View {
        let value = sample
        TimelineView(.animation(minimumInterval: 1 / 30, paused: value?.playing != true)) { context in
            let t = clock.time(at: context.date, fallback: value?.position ?? 0) + offset
            let current = lyrics.synced ? LyricsClock.activeLine(lyrics.lines, at: t) : nil
            let gap = lyrics.synced && LyricsClock.isGap(lyrics.lines, at: t)
            let gapProgress = gap ? LyricsClock.gapProgress(lyrics.lines, at: t) : 0
            GeometryReader { geo in
            let width = geo.size.width
            ScrollViewReader { proxy in
                ScrollView(.vertical) {
                    LazyVStack(alignment: .center, spacing: PlayerMetrics.LyricsField.lineSpacing) {
                        ForEach(lyrics.lines) { line in
                            let index = line.id
                            // вступление: «• • •» над первой строкой, пока она не началась
                            if gap, current == nil, index == 0 {
                                GapDots(progress: gapProgress, time: t)
                                    .transition(.opacity.combined(with: .scale(scale: 0.8, anchor: .center)))
                            }
                            lineView(line, index: index, current: current, t: t)
                                .id(index)
                        }
                    }
                    .scrollTargetLayout()
                    .padding(.horizontal, PlayerMetrics.LyricsField.sideInset)
                    .frame(width: width, alignment: .center)
                    .padding(.top, topInset + (tools ? 130 : 0))
                    .padding(.bottom, bottomInset)
                }
                .scrollIndicators(.hidden)
                .scrollPosition($scroll)
                .scrollDismissesKeyboard(.immediately)
                .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y } action: { _, y in
                    if !lyrics.synced && !tools { scrollY = y }
                }
                .onScrollPhaseChange { _, phase in
                    scrolling = phase != .idle
                    if phase == .interacting && !LyricPick.shared.on {
                        if lyrics.synced { manual = true }
                        onTouch()
                    }
                }
                .task(id: manual && !scrolling && !tools && !LyricPick.shared.on) {
                    guard manual, !scrolling, !tools, !LyricPick.shared.on else { return }
                    do { try await Task.sleep(for: .seconds(3)) } catch { return }
                    guard !Task.isCancelled, !scrolling, !tools, !LyricPick.shared.on else { return }
                    follow()
                }
                .overlay(alignment: .top) {
                    if !LyricPick.shared.on {
                        readingBar.foregroundStyle(.white).padding(.horizontal, 14).padding(.top, max(98, topInset))
                    }
                }
                .onChange(of: tools) { _, open in
                    if open {
                        returnY = scrollY
                        typing = true
                    } else { follow() }
                }
                .onChange(of: current) { old, line in
                    guard scenePhase == .active else { return }
                    // выбирают строки для карточки — список не уезжает из-под пальца
                    guard let line, !browsing, !LyricPick.shared.on else { return }
                    let anchor = UnitPoint(x: 0.5, y: LyricsMotion.anchor)
                    // открыли плеер на середине трека или пришёл текст — сразу на строку, без пути с самого верха
                    guard LyricsClock.scrollsSmoothly(from: old, to: line) else {
                        var plain = Transaction()
                        plain.disablesAnimations = true
                        withTransaction(plain) { proxy.scrollTo(line, anchor: anchor) }
                        return
                    }
                    withAnimation(reduceMotion ? .easeInOut(duration: 0.3) : .spring(response: 0.75, dampingFraction: 0.92)) {
                        proxy.scrollTo(line, anchor: anchor)
                    }
                }
                .onAppear {
                    if let current { proxy.scrollTo(current, anchor: UnitPoint(x: 0.5, y: LyricsMotion.anchor)) }
                }
            }
            }
        }
        .onChange(of: value, initial: true) { previous, latest in
            guard let latest else { clock.suspend(); return }
            clock.sync(position: latest.position, playing: latest.playing, rate: latest.rate,
                       reset: previous?.seekRevision != latest.seekRevision)
        }
        .onChange(of: lyrics) {
            manual = false
            reading = LyricsReading()
            if tools && !selecting { find() }
        }
        .onDisappear { engine.stopLyricLoop() }
    }

    @ViewBuilder
    private func lineView(_ line: LyricLine, index: Int, current: Int?, t time: Double) -> some View {
        let delta = current.map { LyricsClock.lineDistance(lyrics.lines, index: index, current: $0) } ?? (lyrics.synced ? index + 1 : 0)
        let m = LyricsMotion.lineLook(style: look.style, animation: look.animation, delta: delta,
                                      synced: lyrics.synced, reduced: reduceMotion)
        let isCurrent = delta == 0 && lyrics.synced
        let picking = LyricPick.shared.on
        let picked = picking ? LyricPick.shared.picked.contains(index) :
            (selecting ? reading.selection?.contains(index) == true : reading.found == index)
        let reply = line.agent == "v2" || (line.isBackground && line.agent != "v1")
        let lead = line.agent == "v1"
        let side: HorizontalAlignment = reply ? .trailing : lead ? .leading : .center
        let textSide: TextAlignment = reply ? .trailing : lead ? .leading : .center
        VStack(alignment: side, spacing: 6) {
            Group {
                if line.isPause, lyrics.synced {
                    // проигрыш: три точки наливаются, пока он идёт
                    GapDots(progress: isCurrent ? LyricsClock.gapProgress(lyrics.lines, at: time) : 0, time: isCurrent ? time : 0)
                } else if line.text.isEmpty {
                    HStack {
                        SonarIcon(.music, size: look.size.points)
                            .foregroundStyle(Color.white)
                    }
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(t("Проигрыш"))
                } else if isCurrent, look.words, !tools {
                    karaoke(line, t: time)
                } else {
                    Text(line.text)
                        .foregroundStyle(Color.white)
                }
            }
            .font(.system(size: look.size.points * (line.isBackground ? 0.84 : 1), weight: line.isBackground ? .medium : .bold))
            .tracking(m.letterSpacing * look.size.points)
            .multilineTextAlignment(textSide)
            .fixedSize(horizontal: false, vertical: true)
            // транслитерация с сервера Sonar (PACK_2 §3) — как читается строка, под ней перевод
            if let spelled = LyricsStore.shared.shownTransliteration[line.id], !spelled.isEmpty {
                Text(spelled)
                    .font(.system(size: look.size.points * 0.5, weight: .medium).italic())
                    .foregroundStyle(Color.white.opacity(0.6))
                    .multilineTextAlignment(textSide)
                    .transition(.opacity)
            }
            if let translated = translation[line.id], !translated.isEmpty {
                Text(translated)
                    .font(.system(size: look.size.points * 0.55, weight: .semibold))
                    .foregroundStyle(Color.white.opacity(0.7))
                    .multilineTextAlignment(textSide)
                    .transition(.opacity)
            }
        }
        .frame(maxWidth: .infinity, alignment: Alignment(horizontal: side, vertical: .center))
        .background {
            // выбранная для карточки строка — подложкой, без сдвига разметки
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color.white.opacity(picked ? 0.14 : 0))
                .padding(.horizontal, -10)
                .padding(.vertical, -6)
                .animation(Motion.spring, value: picked)
        }
        .opacity(picking ? (picked ? 1 : 0.4) : browsing ? 1 : m.opacity)
        .blur(radius: picking || browsing ? 0 : m.blur)
        .scaleEffect(browsing ? 1 : m.scale, anchor: .center)
        .rotation3DEffect(.degrees(browsing ? 0 : m.rotateX), axis: (x: 1, y: 0, z: 0), anchor: .center, perspective: 0.6)
        .rotationEffect(.degrees(browsing ? 0 : m.rotateZ), anchor: .center)
        .offset(x: browsing ? 0 : m.dx, y: browsing ? 0 : m.dy)
        .animation(m.bounce
            ? .spring(response: m.duration, dampingFraction: 0.62)
            : .timingCurve(0.22, 1, 0.36, 1, duration: max(0.2, m.duration)), value: delta)
        .contentShape(Rectangle())
        .onTapGesture {
            Haptics.select()
            if picking {
                // проигрыш и пустые строки в карточку не идут
                if LyricPick.eligible(line) {
                    LyricPick.shared.toggle(index)
                }
                return
            }
            if selecting {
                if !line.isPause { reading.pick(index) }
                return
            }
            if lyrics.synced { onSeek(max(0, line.start - offset + 0.01)) }
            onTouch()
        }
    }

    /// Текущая строка по словам: спетые — белые, ещё нет — приглушённые, текущее слово — между.
    private func karaoke(_ line: LyricLine, t: Double) -> Text {
        let words = LyricsClock.words(of: line)
        let progress = LyricsClock.wordProgress(line, at: t)
        var out = Text("")
        for (i, word) in words.enumerated() {
            let p = i < progress.count ? progress[i] : 0
            let text = word.spaceAfter && i < words.count - 1 ? word.text + " " : word.text
            out = out + Text(text).foregroundStyle(Color.white.opacity(0.38 + 0.62 * p))
        }
        return out
    }
}

/// Пауза между строками: три точки наливаются по очереди и чуть дышат.
struct GapDots: View {
    let progress: Double
    /// Время трека — точки дышат волной, пока ждут строку (0 — стоят).
    var time: Double = 0

    var body: some View {
        HStack(spacing: 14) {
            ForEach(0 ..< 3, id: \.self) { i in
                let local = min(1, max(0, progress * 3 - Double(i)))
                let breath = time > 0 ? sin(time * 3.2 - Double(i) * 0.9) : 0
                Circle()
                    .fill(Color.white.opacity(0.3 + 0.7 * local))
                    .frame(width: 15, height: 15)
                    .scaleEffect(0.85 + 0.25 * local + 0.12 * breath)
                    .offset(y: -3 * breath)
            }
        }
        .animation(.easeOut(duration: 0.2), value: progress)
    }
}
