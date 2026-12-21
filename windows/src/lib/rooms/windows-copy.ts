import { lang } from '../i18n.svelte'

// Действия с комнатой в меню трека и переписке есть только на ПК.
const copy = {
  'В очередь комнаты': { en: 'Add to room queue', de: 'Zur Raumwarteschlange hinzufügen', uk: 'До черги кімнати', es: 'Añadir a la cola de la sala', pl: 'Dodaj do kolejki pokoju' },
  'Предложить в комнату': { en: 'Suggest to room', de: 'Im Raum vorschlagen', uk: 'Запропонувати в кімнаті', es: 'Proponer en la sala', pl: 'Zaproponuj w pokoju' },
  'Завершить для всех': { en: 'End for everyone', de: 'Für alle beenden', uk: 'Завершити для всіх', es: 'Finalizar para todos', pl: 'Zakończ dla wszystkich' },
  'Завершить комнату для всех?': { en: 'End the room for everyone?', de: 'Raum für alle beenden?', uk: 'Завершити кімнату для всіх?', es: '¿Finalizar la sala para todos?', pl: 'Zakończyć pokój dla wszystkich?' },
  'Ты вышел из комнаты': { en: 'You left the room', de: 'Du hast den Raum verlassen', uk: 'Вихід із кімнати виконано', es: 'Has salido de la sala', pl: 'Opuszczono pokój' },
  'Открыть комнату': { en: 'Open room', de: 'Raum öffnen', uk: 'Відкрити кімнату', es: 'Abrir sala', pl: 'Otwórz pokój' },
  'Слушать вместе': { en: 'Listen together', de: 'Zusammen hören', uk: 'Слухати разом', es: 'Escuchar juntos', pl: 'Słuchaj razem' },
  'Создать и пригласить': { en: 'Create and invite', de: 'Erstellen und einladen', uk: 'Створити й запросити', es: 'Crear e invitar', pl: 'Utwórz i zaproś' },
  'Приглашение отправлено': { en: 'Invitation sent', de: 'Einladung gesendet', uk: 'Запрошення надіслано', es: 'Invitación enviada', pl: 'Wysłano zaproszenie' },
} as const

export function windowsRoomText(key: keyof typeof copy): string {
  const locale = lang()
  return locale === 'ru' ? key : copy[key][locale]
}
