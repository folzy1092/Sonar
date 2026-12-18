// «Играть из» в меню трека (lib/track-source.ts, app/TrackMenu.svelte, плашка в плеере).
export default {
  'Играть из': 'Reproducir desde',
  'как решит Sonar': 'lo decide Sonar',
  'Ищем трек в других сервисах…': 'Buscando la canción en otros servicios…',
  'В других сервисах этот трек не нашёлся': 'Esta canción no está en otros servicios',
  'Другие сервисы не ответили — попробуй ещё раз': 'Los otros servicios no respondieron — inténtalo otra vez',
  'Трек снова играет как решит Sonar': 'Sonar vuelve a elegir de dónde suena esta canción',
  'Играть из: {service}': 'Reproducir desde: {service}',
  'Не получилось сохранить выбор': 'No se pudo guardar la elección',
  'Выбрано в меню трека: «Играть из»': 'Elegido en el menú de la canción: «Reproducir desde»',
} satisfies Record<string, string>
