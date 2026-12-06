// Причины, почему трек или плейлист не загрузился (`Core/Providers/ServiceErrorText.swift`). Те же формулировки — на ПК
// (`windows/src/lib/service-error.ts`, словари `i18n/<язык>/service-error.ts`).
// Ключ — русская строка; `{code}` — код HTTP, `{reason}` — описание ошибки. Название сервиса ставится впереди кодом.

extension I18n {
    static let errorsEN: [String: String] = [
        "Нет сети": "No connection",
        "Сервис не ответил вовремя": "The service didn’t respond in time",
        "Не найдено: удалено или закрыто": "Not found: removed or closed",
        "удалено — возможно, по жалобе правообладателя (HTTP 404)": "removed, possibly after a rights holder complaint (HTTP 404)",
        "токен не подошёл или устарел (HTTP 401)": "the token is invalid or expired (HTTP 401)",
        "Нет доступа (HTTP {code})": "No access (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "The service requires a subscription (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "The service is limiting requests (HTTP 429), try again later",
        "Сервис недоступен (HTTP {code})": "Service unavailable (HTTP {code})",
        "недоступно в твоей стране (HTTP 451)": "not available in your country (HTTP 451)",
        "Ошибка: {reason}": "Error: {reason}",
    ]
    static let errorsUK: [String: String] = [
        "Нет сети": "Немає мережі",
        "Сервис не ответил вовремя": "Сервіс не відповів вчасно",
        "Не найдено: удалено или закрыто": "Не знайдено: видалено або закрито",
        "удалено — возможно, по жалобе правообладателя (HTTP 404)": "видалено, можливо, за скаргою правовласника (HTTP 404)",
        "токен не подошёл или устарел (HTTP 401)": "токен не підійшов або застарів (HTTP 401)",
        "Нет доступа (HTTP {code})": "Немає доступу (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "Потрібна передплата сервісу (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "Сервіс обмежив запити (HTTP 429), спробуй пізніше",
        "Сервис недоступен (HTTP {code})": "Сервіс недоступний (HTTP {code})",
        "недоступно в твоей стране (HTTP 451)": "недоступно у твоїй країні (HTTP 451)",
        "Ошибка: {reason}": "Помилка: {reason}",
    ]
    static let errorsES: [String: String] = [
        "Нет сети": "Sin conexión",
        "Сервис не ответил вовремя": "El servicio no respondió a tiempo",
        "Не найдено: удалено или закрыто": "No encontrado: eliminado o cerrado",
        "удалено — возможно, по жалобе правообладателя (HTTP 404)": "eliminado, quizá por una queja del titular de los derechos (HTTP 404)",
        "токен не подошёл или устарел (HTTP 401)": "el token no es válido o caducó (HTTP 401)",
        "Нет доступа (HTTP {code})": "Sin acceso (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "El servicio requiere suscripción (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "El servicio limitó las solicitudes (HTTP 429), inténtalo más tarde",
        "Сервис недоступен (HTTP {code})": "Servicio no disponible (HTTP {code})",
        "недоступно в твоей стране (HTTP 451)": "no disponible en tu país (HTTP 451)",
        "Ошибка: {reason}": "Error: {reason}",
    ]
    static let errorsDE: [String: String] = [
        "Нет сети": "Kein Netz",
        "Сервис не ответил вовремя": "Der Dienst hat nicht rechtzeitig geantwortet",
        "Не найдено: удалено или закрыто": "Nicht gefunden: gelöscht oder gesperrt",
        "удалено — возможно, по жалобе правообладателя (HTTP 404)": "gelöscht, möglicherweise wegen einer Beschwerde des Rechteinhabers (HTTP 404)",
        "токен не подошёл или устарел (HTTP 401)": "der Token ist ungültig oder abgelaufen (HTTP 401)",
        "Нет доступа (HTTP {code})": "Kein Zugriff (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "Der Dienst erfordert ein Abo (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "Der Dienst begrenzt Anfragen (HTTP 429), versuch es später noch einmal",
        "Сервис недоступен (HTTP {code})": "Dienst nicht verfügbar (HTTP {code})",
        "недоступно в твоей стране (HTTP 451)": "in deinem Land nicht verfügbar (HTTP 451)",
        "Ошибка: {reason}": "Fehler: {reason}",
    ]
    static let errorsPL: [String: String] = [
        "Нет сети": "Brak sieci",
        "Сервис не ответил вовремя": "Usługa nie odpowiedziała na czas",
        "Не найдено: удалено или закрыто": "Nie znaleziono: usunięto lub zamknięto",
        "удалено — возможно, по жалобе правообладателя (HTTP 404)": "usunięto, możliwe że po skardze właściciela praw (HTTP 404)",
        "токен не подошёл или устарел (HTTP 401)": "token jest nieprawidłowy lub wygasł (HTTP 401)",
        "Нет доступа (HTTP {code})": "Brak dostępu (HTTP {code})",
        "Нужна подписка сервиса (HTTP 402)": "Usługa wymaga subskrypcji (HTTP 402)",
        "Сервис ограничил запросы (HTTP 429), попробуй позже": "Usługa ogranicza liczbę żądań (HTTP 429), spróbuj później",
        "Сервис недоступен (HTTP {code})": "Usługa niedostępna (HTTP {code})",
        "недоступно в твоей стране (HTTP 451)": "niedostępne w twoim kraju (HTTP 451)",
        "Ошибка: {reason}": "Błąd: {reason}",
    ]
}
