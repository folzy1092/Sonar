import { lang } from '../i18n.svelte'

// Desktop-only clip chooser copy. Keep the shared cross-platform dictionary unchanged.
const copy = {
  "Официальный клип": { en: "Official music video", uk: "Офіційний кліп", es: "Videoclip oficial", de: "Offizielles Musikvideo", pl: "Oficjalny teledysk" },
  "Поиск клипа": { en: "Clip search", uk: "Пошук кліпу", es: "Buscar un videoclip", de: "Musikvideo suchen", pl: "Szukaj teledysku" },
  "Прямая ссылка": { en: "Direct link", uk: "Пряме посилання", es: "Enlace directo", de: "Direktlink", pl: "Link bezpośredni" },
  "Ссылка на YouTube": { en: "YouTube video link", uk: "Посилання на YouTube", es: "Enlace al vídeo de YouTube", de: "YouTube-Videolink", pl: "Link do filmu w YouTube" },
  "Включить в плеере": { en: "Play in Sonar", uk: "Увімкнути в плеєрі", es: "Reproducir en Sonar", de: "In Sonar abspielen", pl: "Odtwórz w Sonar" },
  "Артист и название трека": { en: "Artist and track title", uk: "Виконавець і назва треку", es: "Artista y título de la canción", de: "Interpret und Titel", pl: "Wykonawca i tytuł utworu" },
  "Результаты YouTube": { en: "YouTube results", uk: "Результати YouTube", es: "Resultados de YouTube", de: "YouTube-Ergebnisse", pl: "Wyniki YouTube" },
  "Во весь экран — кнопкой в плеере YouTube": { en: "For fullscreen, use the button in the YouTube player", uk: "На весь екран — кнопкою в плеєрі YouTube", es: "Usa el botón del reproductor de YouTube para ver a pantalla completa", de: "Nutze die Vollbildschaltfläche im YouTube-Player", pl: "Użyj przycisku pełnego ekranu w odtwarzaczu YouTube" },
} as const

export function windowsClipText(key: keyof typeof copy): string {
  const locale = lang()
  return locale === 'ru' ? key : copy[key][locale]
}
