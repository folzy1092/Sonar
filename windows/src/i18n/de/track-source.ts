// «Играть из» в меню трека (lib/track-source.ts, app/TrackMenu.svelte, плашка в плеере).
export default {
  'Играть из': 'Abspielen über',
  'как решит Sonar': 'Sonar entscheidet',
  'Ищем трек в других сервисах…': 'Suche den Titel in anderen Diensten…',
  'В других сервисах этот трек не нашёлся': 'Dieser Titel wurde in anderen Diensten nicht gefunden',
  'Другие сервисы не ответили — попробуй ещё раз': 'Andere Dienste haben nicht geantwortet — versuch es erneut',
  'Трек снова играет как решит Sonar': 'Sonar wählt die Quelle für diesen Titel wieder selbst',
  'Играть из: {service}': 'Abspielen über: {service}',
  'Не получилось сохранить выбор': 'Auswahl konnte nicht gespeichert werden',
  'Выбрано в меню трека: «Играть из»': 'Im Titelmenü gewählt: „Abspielen über“',
} satisfies Record<string, string>
