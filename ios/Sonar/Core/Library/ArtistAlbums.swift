import Foundation

/// Релизы на странице исполнителя: без дублей (explicit и clean одного релиза) и синглы / EP отдельно от альбомов.
/// Порт `windows/src/lib/artist-albums.ts` — менять в обоих местах (и в Android `core/model/ArtistAlbums.kt`).
enum ArtistAlbums {
    /// Ключ дубля: заголовок без регистра и пробелов по краям + вид + год + число треков.
    /// Без вида (`kind`) или без числа треков (YouTube Music отдаёт 0) релизы не сравнить — ключа нет, склеивать нельзя.
    private static func dupKey(_ album: Album) -> String? {
        guard let kind = album.kind, !kind.isEmpty, album.trackCount > 0 else { return nil }
        let title = album.title.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return "\(title)|\(kind)|\(album.year.map(String.init) ?? "")|\(album.trackCount)"
    }

    /// Сначала убирает дубли (остаётся первый; только релизы с известным видом и числом треков), затем
    /// single / ep → `singles`, остальное → `albums`. Порядок сохраняется.
    static func group(_ albums: [Album]) -> (albums: [Album], singles: [Album]) {
        var seen = Set<String>()
        var out = (albums: [Album](), singles: [Album]())
        for album in albums {
            if let key = dupKey(album), !seen.insert(key).inserted { continue }
            if album.kind == "single" || album.kind == "ep" {
                out.singles.append(album)
            } else {
                out.albums.append(album)
            }
        }
        return out
    }
}
