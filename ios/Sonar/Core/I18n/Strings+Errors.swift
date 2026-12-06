// Причины, почему трек или плейлист не загрузился (`Core/Providers/ServiceErrorText.swift`). Те же формулировки — на ПК.
// Ключ — русская строка; `{code}` — код HTTP, `{reason}` — описание ошибки.

extension I18n {
    static let errorsEN: [String: String] = [
        "Нет сети": "No connection",
        "Сервис не ответил вовремя": "The service didn’t respond in time",
        "Не найдено (HTTP 404): трек или плейлист удалён или закрыт": "Not found (HTTP 404): the track or playlist was removed or is private",
        "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя": "Not found (HTTP 404): the track was removed, possibly after a rights holder complaint",
        "Нет доступа (HTTP {code})": "No access (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "The service requires a subscription (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "The service is limiting requests (HTTP 429), try again later",
        "Сервис недоступен (HTTP {code})": "Service unavailable (HTTP {code})",
        "Недоступно в твоей стране (HTTP 451)": "Not available in your country (HTTP 451)",
        "Ошибка: {reason}": "Error: {reason}",
    ]
    static let errorsUK: [String: String] = [
        "Нет сети": "Немає мережі",
        "Сервис не ответил вовремя": "Сервіс не відповів вчасно",
        "Не найдено (HTTP 404): трек или плейлист удалён или закрыт": "Не знайдено (HTTP 404): трек або плейлист видалено чи закрито",
        "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя": "Не знайдено (HTTP 404): трек видалено, можливо, за скаргою правовласника",
        "Нет доступа (HTTP {code})": "Немає доступу (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "Потрібна передплата сервісу (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "Сервіс обмежив запити (HTTP 429), спробуй пізніше",
        "Сервис недоступен (HTTP {code})": "Сервіс недоступний (HTTP {code})",
        "Недоступно в твоей стране (HTTP 451)": "Недоступно у твоїй країні (HTTP 451)",
        "Ошибка: {reason}": "Помилка: {reason}",
    ]
    static let errorsES: [String: String] = [
        "Нет сети": "Sin conexión",
        "Сервис не ответил вовремя": "El servicio no respondió a tiempo",
        "Не найдено (HTTP 404): трек или плейлист удалён или закрыт": "No encontrado (HTTP 404): la pista o la lista se eliminó o está cerrada",
        "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя": "No encontrado (HTTP 404): la pista se eliminó, quizá por una queja del titular de los derechos",
        "Нет доступа (HTTP {code})": "Sin acceso (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "El servicio requiere suscripción (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "El servicio limitó las solicitudes (HTTP 429), inténtalo más tarde",
        "Сервис недоступен (HTTP {code})": "Servicio no disponible (HTTP {code})",
        "Недоступно в твоей стране (HTTP 451)": "No disponible en tu país (HTTP 451)",
        "Ошибка: {reason}": "Error: {reason}",
    ]
    static let errorsDE: [String: String] = [
        "Нет сети": "Kein Netz",
        "Сервис не ответил вовремя": "Der Dienst hat nicht rechtzeitig geantwortet",
        "Не найдено (HTTP 404): трек или плейлист удалён или закрыт": "Nicht gefunden (HTTP 404): Titel oder Playlist wurde gelöscht oder ist gesperrt",
        "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя": "Nicht gefunden (HTTP 404): Titel wurde gelöscht, möglicherweise wegen einer Beschwerde des Rechteinhabers",
        "Нет доступа (HTTP {code})": "Kein Zugriff (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "Der Dienst erfordert ein Abo (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "Der Dienst begrenzt Anfragen (HTTP 429), versuch es später noch einmal",
        "Сервис недоступен (HTTP {code})": "Dienst nicht verfügbar (HTTP {code})",
        "Недоступно в твоей стране (HTTP 451)": "In deinem Land nicht verfügbar (HTTP 451)",
        "Ошибка: {reason}": "Fehler: {reason}",
    ]
    static let errorsPL: [String: String] = [
        "Нет сети": "Brak sieci",
        "Сервис не ответил вовремя": "Usługa nie odpowiedziała na czas",
        "Не найдено (HTTP 404): трек или плейлист удалён или закрыт": "Nie znaleziono (HTTP 404): utwór lub playlista została usunięta albo zamknięta",
        "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя": "Nie znaleziono (HTTP 404): utwór usunięto, możliwe że po skardze właściciela praw",
        "Нет доступа (HTTP {code})": "Brak dostępu (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "Usługa wymaga subskrypcji (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "Usługa ogranicza liczbę żądań (HTTP 429), spróbuj później",
        "Сервис недоступен (HTTP {code})": "Usługa niedostępna (HTTP {code})",
        "Недоступно в твоей стране (HTTP 451)": "Niedostępne w twoim kraju (HTTP 451)",
        "Ошибка: {reason}": "Błąd: {reason}",
    ]
}
