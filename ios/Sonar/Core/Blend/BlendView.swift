import Foundation

// Ключи перевода для настроек сведения и подписи диагностики.

struct BlendKindText: Hashable, Sendable {
    let short: String
    let name: String
    let about: String
}

enum BlendView {
    static func kindText(_ type: BlendType) -> BlendKindText {
        switch type {
        case .auto: BlendKindText(short: "Авто", name: "Авто", about: "Сам выбирает вид под пару треков")
        case .bass: BlendKindText(short: "Бас", name: "Бас-свап", about: "Басы меняются местами на сильную долю")
        case .filter: BlendKindText(short: "Фильтр", name: "Фильтр",
                                    about: "Трек уходит в фильтр, следующий раскрывается из глухого")
        case .echo: BlendKindText(short: "Эхо", name: "Эхо", about: "Трек тонет в эхо, следующий входит на «раз»")
        case .smooth: BlendKindText(short: "Сведение::Плавно", name: "Плавный", about: "Длинное наложение без резких мест")
        case .drop: BlendKindText(short: "Дроп", name: "На дроп", about: "Короткий разгон и сразу дроп следующего")
        }
    }

    static func kindText(_ kind: BlendKind) -> BlendKindText {
        kindText(BlendType(rawValue: kind.rawValue) ?? .auto)
    }

    /// Подпись на самой кнопке: включено — короткое имя вида, иначе пусто (значок).
    static func buttonLabel(on: Bool, type: BlendType) -> String {
        on ? kindText(type).short : ""
    }

    /// Фаза контроллера для отладочной карточки (`debug-view.ts` `PHASE_TEXT`).
    static func phaseText(_ phase: BlendPhase) -> String {
        switch phase {
        case .idle: "Отладка::нет"
        case .planned: "Отладка::готов"
        case .prerolling: "Отладка::прогрев"
        case .running: "Отладка::идёт"
        case .promoting: "Отладка::доводка"
        case .fallback: "Отладка::кроссфейд"
        }
    }

    /// «128.0 BPM · 0.91 · 8A · 0.34 · −9.8 LUFS» — одни числа, переводить нечего.
    static func analysisLine(_ a: BlendAnalysis) -> String {
        let key = a.key == nil ? "—" : "\(BlendCamelot.name(a.key)) · \(fixed(a.keyConf, 2))"
        return "\(fixed(a.bpm, 1)) BPM · \(fixed(a.bpmConf, 2)) · \(key) · \(minus(a.loudness, 1)) LUFS"
    }

    /// Число с настоящим минусом: «−9.8» (минус у нуля не пишем).
    static func minus(_ v: Double, _ digits: Int = 0) -> String {
        let s = fixed(abs(v), digits)
        return v < 0 && Double(s) != 0 ? "−\(s)" : s
    }

    private static func fixed(_ v: Double, _ digits: Int) -> String {
        String(format: "%.\(digits)f", locale: Locale(identifier: "en_US_POSIX"), v)
    }
}
