// Строки поиска на iPhone: подсказка-дописывание под полем (`Autocomplete`, чип в `SearchView`), карточка ссылки.
// Отдельным словарём, чтобы не трогать общий сгенерированный Strings+Windows.swift; ключ — русская строка.
// Ключи из общих словарей сюда не повторять: этот словарь сливается последним и перебил бы их.

extension I18n {
    static let searchEN: [String: String] = [
        "Дописать: {text}": "Complete: {text}",
        "Здесь нет треков": "No tracks here",
        "Трек · {artist}": "Track · {artist}",
        "Альбом · {artist}": "Album · {artist}",
        "Плейлист · {owner}": "Playlist · {owner}",
        "Apple Music: перенос плейлиста по ссылке пока только на ПК": "Apple Music: importing a playlist by link is desktop-only for now",
    ]

    static let searchUK: [String: String] = [
        "Дописать: {text}": "Дописати: {text}",
        "Здесь нет треков": "Тут немає треків",
        "Трек · {artist}": "Трек · {artist}",
        "Альбом · {artist}": "Альбом · {artist}",
        "Плейлист · {owner}": "Плейлист · {owner}",
        "Apple Music: перенос плейлиста по ссылке пока только на ПК": "Apple Music: перенесення плейлиста за посиланням поки лише на ПК",
    ]
}
