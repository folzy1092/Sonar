// Английский словарь (refresh): кнопка «Обновить» и F5 на страницах исполнителя, альбома и плейлиста
// (components/RefreshButton.svelte, docs/COMMUNITY.md Э9).
export default {
  'страница::Обновить': 'Refresh',
  'Без сети не обновить': "Can't refresh offline",
  'Не удалось обновить': "Couldn't refresh",
} satisfies Record<string, string>
