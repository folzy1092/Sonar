import SwiftUI
import UIKit

/// Меню текста (`IMG_6787`, `IMG_6788`): круг размера (S → M → L → XL) и «По словам / По строкам», Стиль
/// текста и Анимация (тап — следующее значение, как в ПК-клиенте), смещение линейкой ±2 с (двойной тап —
/// сброс), «Перевод», «Найти заново».
struct LyricsMenuSheet: View {
    let track: Track
    /// «Карточка со строками» (PACK_2 §5): закрыть меню и выбрать строки в тексте. nil — кнопки нет.
    var onCard: (() -> Void)? = nil
    /// Что показывает переключатель «По словам / По строкам» — капсула едет сразу, а текст за листом
    /// перестраивается после неё (иначе тяжёлая перекладка текста дёргает анимацию). nil — как в настройке.
    @State private var shownWords: Bool?

    private var store: LyricsStore { LyricsStore.shared }
    private var look: LyricsLook { LyricsLook.current() }
    private var offset: Double { store.offset(for: track.ref) }

    var body: some View {
        ScrollView(.vertical) {
            controls
                .padding(.bottom, 16)
        }
    }

    private var controls: some View {
        VStack(alignment: .leading, spacing: 0) {
            if let onCard, store.trackRef == track.ref,
               store.lyrics?.lines.contains(where: LyricPick.eligible) == true {
                Button(action: onCard) {
                    HStack(spacing: 10) {
                        SonarIcon(.imagePlus, size: 21)
                        Text(t("Карточка со строками"))
                            .font(.system(size: 16, weight: .semibold))
                    }
                    .foregroundStyle(Theme.text)
                    .frame(maxWidth: .infinity)
                    .frame(height: 50)
                    .overlay(Capsule().strokeBorder(Theme.text.opacity(0.18), lineWidth: 1.2))
                    .contentShape(Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.97))
                .padding(.bottom, 18)
            }

            HStack(spacing: 12) {
                Button {
                    let all = LyricsSize.allCases
                    let next = all[((all.firstIndex(of: look.size) ?? 0) + 1) % all.count]
                    store.size = next
                    Haptics.select()
                } label: {
                    Text(look.size.rawValue)
                        .font(.system(size: 16, weight: .bold))
                        .foregroundStyle(Theme.text)
                        .contentTransition(.numericText())
                        .frame(width: 52, height: 52)
                        .background(Theme.raised, in: Circle())
                }
                .buttonStyle(PressableStyle(scale: 0.9))
                .accessibilityLabel("Размер текста \(look.size.rawValue)")
                syncSwitch
            }

            VStack(spacing: 0) {
                cycleRow("Стиль текста", look.style.title) {
                    let all = LyricsTextStyle.allCases
                    let next = all[((all.firstIndex(of: look.style) ?? 0) + 1) % all.count]
                    store.style = next
                }
                cycleRow("Анимация", look.animation.title) {
                    let all = LyricsAnimation.allCases
                    let next = all[((all.firstIndex(of: look.animation) ?? 0) + 1) % all.count]
                    store.animation = next
                }
            }
            .padding(.top, 18)

            offsetRuler
                .padding(.top, 22)
            if store.trackRef == track.ref, let source = store.original, source.synced {
                LyricsDriftControls(ref: track.ref, source: source)
                    .id(LyricsDrift.key(owner: AccountStore.shared.user?.id, ref: track.ref, source: source))
                    .padding(.top, 10)
            }

            Button {
                Task {
                    if store.translationLanguage == nil { await store.translate(to: currentLang().rawValue) } else { store.clearTranslation() }
                }
            } label: {
                HStack(spacing: 10) {
                    SonarIcon(.translate, size: 21)
                    Text(t(store.translationLanguage == nil ? "Перевести" : "Без перевода"))
                        .font(.system(size: 16, weight: .semibold))
                }
                .foregroundStyle(Theme.text)
                .frame(maxWidth: .infinity)
                .frame(height: 50)
                .overlay(Capsule().strokeBorder(Theme.text.opacity(0.18), lineWidth: 1.2))
                .contentShape(Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.97))
            .padding(.top, 26)

            if !store.transliteration.isEmpty {
                Button {
                    store.translitOn.toggle()
                } label: {
                    Text(t(store.translitOn ? "Без транслитерации" : "Транслитерация"))
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(store.translitOn ? Theme.accentInk : Theme.text)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .background(store.translitOn ? AnyShapeStyle(Theme.text) : AnyShapeStyle(Color.clear), in: Capsule())
                        .overlay(Capsule().strokeBorder(Theme.text.opacity(0.18), lineWidth: 1.2))
                        .contentShape(Capsule())
                }
                .buttonStyle(PressableStyle(scale: 0.97))
                .padding(.top, 10)
                .transition(.opacity.combined(with: .move(edge: .top)))
            }


            if !track.ref.hasPrefix("local:"), store.trackRef == track.ref {
                LyricVersions(track: track, store: store, file: store.editionFile(track.ref))
                    .id(store.editionFile(track.ref))
            }
            if store.manual == nil && !OfflineMode.shared.isOn {
                Button {
                    Task { await store.reload(for: track) }
                } label: {
                    Text("Найти текст заново")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(Theme.textSecondary)
                        .frame(maxWidth: .infinity)
                        .frame(height: 40)
                }
                .buttonStyle(PressableStyle())
                .padding(.top, 8)
            }

            if store.lyrics?.source == LyricsServer.source, store.trackRef == track.ref {
                Text(t("Текст добавлен в Sonar"))
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.textSecondary)
                    .frame(maxWidth: .infinity)
                    .padding(.top, 4)
            }
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.top, 30)
        .animation(Motion.spring, value: look)
        .animation(Motion.spring, value: store.translationLanguage == nil)
        .animation(Motion.spring, value: store.transliteration.isEmpty)
        .animation(Motion.spring, value: store.translitOn)
    }

    /// По словам / По строкам; без пословного времени «По словам» приглушено (закраска — по длительности строки).
    private var syncSwitch: some View {
        let words = shownWords ?? look.words
        return HStack(spacing: 0) {
            ForEach([true, false], id: \.self) { option in
                let on = words == option
                Button {
                    guard option != words else { return }
                    Haptics.select()
                    withAnimation(Motion.spring) { shownWords = option }
                    // текст перестраивается, когда капсула доехала — анимация не дёргается
                    Task {
                        try? await Task.sleep(for: .milliseconds(280))
                        guard shownWords == option else { return }
                        store.mode = option ? .words : .lines
                    }
                } label: {
                    Text(option ? "По словам" : "По строкам")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(on ? Theme.background : Theme.textSecondary)
                        .contentTransition(.opacity)
                        .frame(maxWidth: .infinity)
                        .frame(height: 40)
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
            }
        }
        // капсула — одна, едет сдвигом (дешевле matchedGeometryEffect, не перестраивает кнопки)
        .background(alignment: .leading) {
            GeometryReader { proxy in
                Capsule()
                    .fill(Theme.text)
                    .frame(width: proxy.size.width / 2)
                    .offset(x: words ? 0 : proxy.size.width / 2)
            }
        }
        .padding(6)
        .background(Theme.raised, in: Capsule())
    }

    private func cycleRow(_ title: String, _ value: String, action: @escaping @MainActor () -> Void) -> some View {
        Button {
            action()
            Haptics.select()
        } label: {
            HStack {
                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                        .font(.system(size: 16))
                        .foregroundStyle(Theme.text)
                    Text(value)
                        .font(.system(size: 13.5))
                        .foregroundStyle(Theme.textSecondary)
                        .contentTransition(.opacity)
                }
                Spacer()
                SonarIcon(.chevronRight, size: 22).foregroundStyle(Theme.textTertiary)
            }
            .padding(.horizontal, 6)
            .frame(height: 60)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.99))
    }

    /// Линейка смещения — «барабан», как на ПК (`DrumRuler`): тянешь вбок — текст раньше / позже, до ±2 с, шаг
    /// 10 мс; деление каждые 10 мс, среднее — каждые 100 мс, длинное с подписью — каждую секунду. Двойной тап — к нулю.
    private var offsetRuler: some View {
        HStack(spacing: 14) {
            DrumRuler(value: offset, range: -2 ... 2, step: 0.01, medium: 10, major: 100,
                      label: { seconds in
                          let s = Int(seconds.rounded())
                          return s == 0 ? "0" : (s > 0 ? "+" : "−") + "\(abs(s)) с"
                      }, live: true) { store.setOffset($0, for: track.ref) }
                .accessibilityLabel(t("Сдвиг текста"))
            Text(Self.label(offset))
                .font(.system(size: 16, weight: .medium).monospacedDigit())
                .foregroundStyle(Theme.text)
                .frame(minWidth: 70, alignment: .trailing)
                .contentTransition(.numericText())
        }
    }

    static func label(_ seconds: Double) -> String {
        let ms = Int((seconds * 1000).rounded())
        if ms == 0 { return "0 мс" }
        return (ms > 0 ? "+" : "−") + "\(abs(ms)) мс"
    }
}

private struct LyricsDriftControls: View {
    let ref: String
    let source: Lyrics
    @State private var selection: Int?
    @State private var first: LyricMark?
    @State private var error = ""
    private var store: LyricsStore { .shared }

    var body: some View {
        let rows = source.lines.filter { !$0.isBackground && !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        if let start = rows.first, let end = rows.last, end.start - start.start >= 5 {
            VStack(alignment: .leading, spacing: 8) {
                if store.lyrics != source {
                    SecondaryButton(title: t("Вернуть исходное время строк")) {
                        if store.calibrate(nil, for: ref, expected: source) { clear() }
                        else { error = t("Не удалось сохранить") }
                    }
                } else if let index = selection, rows.indices.contains(index) {
                    let row = rows[index]
                    Text(t("Выбери строку и нажми в момент её начала."))
                        .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    HStack {
                        CircleButton(icon: .chevronRight, size: 44, iconSize: 18, label: t("Предыдущая строка")) {
                            selection = index - 1
                            error = ""
                        }
                        .rotationEffect(.degrees(180))
                        .disabled(index == 0 || (first.map { rows[index - 1].start < source.lines[$0.line].start + 5 } ?? false))
                        Text(verbatim: row.text).sonarFont(.body).foregroundStyle(Theme.text)
                            .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                        CircleButton(icon: .chevronRight, size: 44, iconSize: 18, label: t("Следующая строка")) {
                            selection = index + 1
                            error = ""
                        }.disabled(index == rows.count - 1)
                    }
                    SecondaryButton(title: first == nil ? t("Первая отметка") : t("Вторая отметка")) {
                        let point = LyricMark(line: row.id, at: PlaybackEngine.shared.position)
                        if let first {
                            if store.calibrate(.init(first: first, last: point), for: ref, expected: source) { clear() }
                            else { error = t("Не удалось применить отметки. Проверь строки и время.") }
                        } else if let next = rows.firstIndex(where: { $0.start >= row.start + 5 }) {
                            first = point
                            selection = next
                            error = ""
                        } else { error = t("Для первой отметки выбери строку ближе к началу.") }
                    }
                    Button(t("Отмена"), action: clear)
                        .frame(maxWidth: .infinity, minHeight: 44).foregroundStyle(Theme.textSecondary)
                } else {
                    SecondaryButton(title: t("Настроить по двум отметкам")) {
                        let time = PlaybackEngine.shared.position + store.offset(for: ref)
                        selection = rows.firstIndex(where: { $0.start >= time }) ?? (rows.count - 1)
                    }
                }
                if !error.isEmpty { Text(error).sonarFont(.small).foregroundStyle(Theme.textSecondary) }
            }
        }
    }

    private func clear() {
        first = nil
        selection = nil
        error = ""
    }
}

private struct LyricVersions: View {
    let track: Track
    let store: LyricsStore
    let file: URL
    @State private var rows: [Lrclib.Edition] = []
    @State private var busy = false
    @State private var notice = ""

    var body: some View {
        VStack(spacing: 6) {
            if let chosen = store.manual {
                Text(t("Версия текста") + " · " + chosen.title)
                Button(t("Автовыбор")) { apply(nil) }.frame(minHeight: 44)
            }
            if OfflineMode.shared.isOn {
                Text(t("Нет сети для поиска текста"))
            } else if busy {
                Text(t("Ищу текст…")).frame(minHeight: 44)
            } else if rows.isEmpty {
                Button(t("Найти другие версии текста")) { search() }.frame(minHeight: 44)
            } else {
                ForEach(rows.indices, id: \.self) { index in
                    let row = rows[index]
                    Button { apply(row) } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(row.title + (row.duration.map { String(format: " · %.0f ", $0) + t("с") } ?? ""))
                            Text(row.warnings.map { t($0) }.joined(separator: " · ") +
                                (row.warnings.isEmpty ? "" : "\n") +
                                (row.lyrics.lines.first { !$0.isPause }?.text ?? ""))
                                .font(.footnote).foregroundStyle(Theme.textSecondary)
                        }.frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    }
                }
            }
            if !notice.isEmpty { Text(t(notice)).font(.footnote) }
        }
        .buttonStyle(PressableStyle())
        .font(.subheadline)
        .foregroundStyle(Theme.text)
        .disabled(busy)
    }

    private func apply(_ choice: Lrclib.Edition?) {
        busy = true
        notice = ""
        Task {
            defer { busy = false }
            if await store.choose(choice, for: track, file: file) { rows = [] }
            else { notice = "Не удалось сохранить" }
        }
    }

    private func search() {
        busy = true
        notice = ""
        Task {
            defer { busy = false }
            guard !OfflineFlag.isOn else { return }
            let session = URLSession(configuration: Net.configuration(.ephemeral))
            defer { session.finishTasksAndInvalidate() }
            let source = Lrclib(transport: URLSessionLyricsTransport(session: session))
            do {
                let choices = try await source.alternatives(LyricsQuery(track), offset: store.offset(for: track.ref))
                guard !OfflineFlag.isOn, file == store.editionFile(track.ref), store.trackRef == track.ref else { return }
                rows = choices.filter { $0.lyrics != store.manual?.lyrics }
                if rows.isEmpty { notice = "Другой текст не найден" }
            } catch { notice = "Не удалось проверить" }
        }
    }
}
