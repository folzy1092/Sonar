import Foundation

/// «Скачать обложку» / «Скачать аватар» из меню (`docs/COVER_SAVE.md`): картинка — в «Фото», итог — всплывашкой.
@MainActor
enum CoverSaveAction {
    /// url считается уже после закрытия меню: аватар может понадобиться взять со страницы исполнителя.
    /// Уже качаем — второй тап не шлёт вторую копию в «Фото».
    private static var busy = false

    static func run(_ url: @escaping @MainActor () async -> String?, say: @escaping @MainActor (String) -> Void) {
        guard !busy else { return }
        busy = true
        say(t("Качаю картинку…"))
        Task { @MainActor in
            defer { busy = false }
            let link = await url()
            say(message(await CoverSave.saveToPhotos(link)))
        }
    }

    static func message(_ outcome: CoverSave.Outcome) -> String {
        switch outcome {
        case .saved: t("Сохранено в «Фото»")
        case .noPicture: t("У этого нет картинки")
        case .failed: t("Не удалось скачать картинку")
        case .denied: t("Разреши Sonar добавлять фото в Настройках")
        }
    }

    /// Аватар исполнителя: известен из трека — сразу, иначе — со страницы исполнителя.
    static func avatarURL(_ artist: ArtistRef) async -> String? {
        if let known = artist.avatarURL, !known.isEmpty { return known }
        return try? await MusicCore.shared.artist(artist.ref).artist.avatarURL
    }

    /// Есть ли что скачивать (и есть ли сеть).
    static func available(_ url: String?) -> Bool {
        !OfflineFlag.isOn && !CoverSave.candidates(url).isEmpty
    }
}
