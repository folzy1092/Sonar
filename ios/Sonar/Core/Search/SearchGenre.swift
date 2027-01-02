import Foundation

/// Название на плитке переводится, ключ жанра для каталога от языка интерфейса не зависит.
enum SearchGenre: String, CaseIterable, Sendable {
    case pop = "Поп", rock = "Рок", electronic = "Электроника"
    case hiphop = "Рэп и хип-хоп", jazz = "Джаз", classical = "Классика"

    var chartKey: String {
        switch self {
        case .pop: "pop"
        case .rock: "rock"
        case .electronic: "electronic"
        case .hiphop: "hiphoprap"
        case .jazz: "jazzblues"
        case .classical: "classical"
        }
    }

    var playlistSeed: String {
        switch self {
        case .hiphop: "Hip Hop"
        case .jazz: "Jazz"
        default: chartKey
        }
    }

    // Сравниваем полные метки. Например, «rap» не должен совпадать с «grape».
    private static let aliases: [SearchGenre: Set<String>] = [
        .pop: ["pop", "popmusic", "поп", "попмузыка", "dancepop", "synthpop", "indiepop", "electropop",
               "kpop", "jpop", "hyperpop", "dreampop", "artpop", "russianpop", "ruspop", "русскаяпопмузыка", "попрок", "poprock"],
        .rock: ["rock", "рок", "rockmusic", "rockroll", "rocknroll", "rockandroll", "рокнролл", "alternativerock", "alternativerockmusic",
                "indierock", "hardrock", "classicrock", "progressiverock", "punkrock", "punk", "grunge", "postrock",
                "psychedelicrock", "russianrock", "rusrock", "русскийрок", "альтернативныйрок", "индирок", "попрок", "poprock"],
        .electronic: ["electronic", "electronica", "electronics", "электроника", "электроннаямузыка", "electronicmusic",
                      "edm", "danceedm", "dance", "house", "techhouse", "deephouse", "progressivehouse", "electrohouse",
                      "electro", "techno", "trance", "dubstep", "drumandbass", "drumbass", "dnb", "breakbeat",
                      "hardstyle", "futurebass", "synthwave", "idm", "ambient", "хаус", "техно", "драмнбейс", "дабстеп"],
        .hiphop: ["hiphop", "hiphoprap", "hiphopandrap", "rapandhiphop", "raphiphop", "rap", "рэп", "реп", "хипхоп", "рэпихипхоп", "хипхопирэп",
                  "русскийрэп", "русскийхипхоп", "russianrap", "rusrap", "russianhiphop", "foreignrap", "trap", "трэп",
                  "drill", "ukdrill", "boombap", "cloudrap", "gangstarap", "conscioushiphop", "alternativerap"],
        .jazz: ["jazz", "джаз", "jazzblues", "jazzandblues", "jazzfusion", "vocaljazz", "smoothjazz", "bebop",
                "cooljazz", "freejazz", "latinjazz", "jazzfunk", "traditionaljazz", "вокальныйджаз"],
        .classical: ["classical", "classicalmusic", "classicalpiano", "классика", "классическаямузыка", "неоклассика",
                     "neoclassical", "modernclassical", "orchestral", "baroque", "opera", "chambermusic", "symphony"]
    ]

    private static func key(_ text: String) -> String {
        text.lowercased().filter { $0.isLetter || $0.isNumber }
    }

    /// При явно указанном жанре другого раздела рекламные теги его не переопределяют.
    func matches(primary: String?, tags: String? = nil) -> Bool {
        let label = Self.key(primary ?? "")
        let accepted = Self.aliases[self] ?? []
        if accepted.contains(label) { return true }
        if Self.aliases.values.contains(where: { $0.contains(label) }) { return false }
        guard let tags else { return false }
        // SoundCloud заключает составные теги в кавычки, например "hip hop".
        for (index, part) in tags.components(separatedBy: "\"").enumerated() {
            if !index.isMultiple(of: 2) {
                if accepted.contains(Self.key(part)) { return true }
            } else if part.split(whereSeparator: { $0.isWhitespace || $0 == "," || $0 == "#" })
                .contains(where: { accepted.contains(Self.key(String($0))) }) { return true }
        }
        return false
    }
}
