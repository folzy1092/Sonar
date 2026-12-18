import Foundation

enum WaveStyle {
    private static let codes = ["en", "ru", "es", "uk", "de", "pl"]
    private static let words = [
        "the and you that this they their there where when what with from for have has had were was will would could should been being because into between without about again underneath before after every your yours while ourselves through never always something somebody nothing everything still tonight feel heart light night only why away through holding we me my wanted walking mountains streets return take going learning waiting can shall alone home speak lonely",
        "это что чтобы как когда где куда уже ещё если между через потому для меня тебя тебя ему неё нами наших твоих свой мои твой всем только совсем здесь снова никогда всегда почему который которая будет были было даже этого твоё душа сердце ночь домой дороги улицы никто увидеть понять идти люблю помню один сегодня завтра холод тепло небо вместе станем слышу светят сейчас знаю слышишь жду вокруг возле тихо едва разбуди неужели",
        "los las una uno unos unas del para pero porque donde cuando como aunque desde hasta estoy estamos eres tengo tenemos tienes quieren quieren nunca ahora noche calles calles corazón cielo mañana siempre puedo quiero contigo nosotros vuestras nuestros nuestras nosotros aquello sobre nada nadie vida deseo fuera espacio volver siento conocer caminar ciudad mis tus esta este aquí allá ayer quizás mientras alrededor silencio escuchar primero voy canción",
        "що щоб який яка якого коли куди звідки зараз навколо поруч відтоді тому через після проте поки треба мене тебе вони вчора сьогодні завтра ніч світло серце небо мій твій свої їду їй його її цієї цією вже іще ніколи завжди чому люблю пам’ятаю памятаю знаю чую бачу тихенько залишу чекати місто вулиці ходити збираю навіть також разом повертатися хочу тобі дуже немає будь має український",
        "der die das den dem des ein eine einer und ich mich dich sich kein nicht nach doch noch waren wird werden wurde jetzt heute morgen immer nie wegen zwischen deshalb obwohl vielleicht schon einmal zurück zuhause dabei für durch ohne oder sondern dort etwas alles mein deine euch unser seine uns ihr gehen sehen hören bleiben kennen leben leben liebe straße stadt nacht allein leise kalt warm",
        "oraz albo żeby jestem jesteśmy będzie będziemy który która gdzie kiedy tutaj teraz zawsze nigdy tylko jeszcze jednak chociaż przecież dla przez między właśnie także nawet twoje nasze wasze swoje mój twój moje ciebie niego mnie sobie dzisiaj dzisiaj wczoraj jutro noc serce świat miasto domu ulice gdziekolwiek wracać słyszę widzę chcę muszę kocham pamiętam światło ciemność cisza",
    ]
    private static let lexicon: [String: Int] = {
        var index: [String: Int] = [:]
        for (i, row) in words.enumerated() {
            for word in row.split(separator: " ").map(String.init) {
                if let previous = index[word], previous != i { index[word] = -1 }
                else { index[word] = i }
            }
        }
        return index
    }()

    enum Language: Equatable, Sendable {
        case unknown, instrumental
        case primary(Int)
        case mixed([Int], recognized: Int)
    }

    /// Апостроф внутри слова: «пам'ятаю», «пам’ятаю» и «памʼятаю» — одно слово в форме с ’ (как в словаре).
    private static let apostrophes: Set<Unicode.Scalar> = ["\u{27}", "\u{2019}", "\u{2BC}"]
    private static let apostrophe: Unicode.Scalar = "\u{2019}"

    /// Слова строки — одинаково на ПК, iPhone и Android (`wave_style.rs`, `WaveStyle.kt`, общий набор —
    /// docs/fixtures/wave-style.tsv): нижний регистр, буквы по свойству Unicode Alphabetic, апострофы внутри слова
    /// остаются (приводятся к ’), по краям слова — отбрасываются; всё остальное разделяет слова.
    static func tokens(_ text: String) -> [String] {
        var out: [String] = []
        var word: [Unicode.Scalar] = []
        func flush() {
            var from = word.startIndex
            var to = word.endIndex
            while from < to, word[from] == apostrophe { from += 1 }
            while to > from, word[to - 1] == apostrophe { to -= 1 }
            if from < to {
                var view = String.UnicodeScalarView()
                view.append(contentsOf: word[from ..< to])
                out.append(String(view))
            }
            word.removeAll(keepingCapacity: true)
        }
        for scalar in text.lowercased().unicodeScalars {
            if apostrophes.contains(scalar) {
                word.append(apostrophe)
            } else if scalar.properties.isAlphabetic {
                word.append(scalar)
            } else {
                flush()
            }
        }
        flush()
        return out
    }

    static func classify(_ lyrics: [String]) -> Language {
        var counts = Array(repeating: 0, count: codes.count)
        var total = 0
        for line in lyrics.prefix(300) {
            let item = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !item.hasPrefix("["), !item.hasPrefix("http:"), !item.hasPrefix("https:") else { continue }
            let terms = tokens(item).prefix(80)
            total += terms.count
            var hits = Array(repeating: 0, count: codes.count)
            var unique = Set<String>()
            for term in terms {
                if let code = lexicon[term], code >= 0 {
                    hits[code] += 1
                    unique.insert(term)
                }
            }
            let votes = hits.reduce(0, +)
            let top = hits.indices.max { hits[$0] < hits[$1] } ?? 0
            if unique.count >= 2, hits[top] * 4 >= terms.count, hits[top] * 10 >= votes * 8 {
                counts[top] += terms.count - votes + hits[top]
                for i in hits.indices where i != top { counts[i] += hits[i] }
            } else {
                for i in hits.indices { counts[i] += hits[i] }
            }
        }
        let recognized = counts.reduce(0, +)
        guard total >= 20, recognized * 5 >= total * 3 else { return .unknown }
        let top = counts.indices.max { counts[$0] < counts[$1] } ?? 0
        return counts[top] * 5 >= recognized * 3 ? .primary(top) : .mixed(counts, recognized: recognized)
    }

    struct Memo {
        private var entries: [String: (digest: Int, result: Language)] = [:]

        mutating func assess(_ ref: String, _ lines: [String]) -> Language {
            let digest = lines.hashValue
            if let entry = entries[ref], entry.digest == digest { return entry.result }
            let value = WaveStyle.classify(lines)
            if entries.count >= 512 { entries.removeAll() }
            entries[ref] = (digest, value)
            return value
        }
    }

    struct Policy: Equatable, Sendable {
        private let language: Int?
        private let rap: Bool

        init(_ language: String, _ genre: String) {
            self.language = language == "en" ? 0 : language == "ru" ? 1 : nil
            rap = genre == "rap"
        }

        var needsLyrics: Bool { language != nil }
        var active: Bool { needsLyrics || rap }

        /// Меньшее число — более надёжное совпадение. nil — трек не проходит выбранный фильтр.
        func rank(_ ref: String, _ tags: String, _ original: Language) -> Int? {
            let words = WaveStyle.tokens(tags)
            func has(_ terms: String...) -> Bool {
                guard words.count >= terms.count else { return false }
                return (0...(words.count - terms.count)).contains { words[$0..<($0 + terms.count)].elementsEqual(terms) }
            }
            var genre = 0
            if rap {
                let match = has("rap") || has("рэп") || has("рэпа") || has("hiphop") || has("hip", "hop")
                    || has("хип", "хоп") || has("хипхоп") || has("boom", "bap") || has("uk", "drill") || has("trap", "rap")
                let conflict = has("rock") || has("рок") || has("classical") || has("классика")
                    || has("jazz") || has("джаз") || has("techno") || has("tech", "house") || has("country")
                guard match, !conflict else { return nil }
                if ref.hasPrefix("ym:") { genre = 2 }
            }
            guard let wanted = language else { return genre }
            let voiced = codes.indices.filter { i in
                has("vocals", codes[i]) || has("vocal", "language", codes[i]) || has("lyrics", "language", codes[i])
            }
            let evidence: Language
            if original != .unknown { evidence = original }
            else if voiced.count == 1 { evidence = .primary(voiced[0]) }
            else if has("instrumental") || has("no", "vocals") { evidence = .instrumental }
            else { evidence = .unknown }
            switch evidence {
            case .primary(let code): return code == wanted ? genre : nil
            case .instrumental: return nil
            case .mixed(let counts, let recognized):
                return counts[wanted] * 10 >= recognized * 3 ? 3 + genre : nil
            case .unknown:
                let hints = codes.indices.filter { i in
                    has("language", codes[i]) || has("lang", codes[i])
                        || (i == 0 && has("english", "rap"))
                        || (i == 1 && (has("russian", "rap") || has("русский", "рэп")))
                }
                return voiced.count <= 1 && hints == [wanted] ? 6 + genre : nil
            }
        }
    }
}
