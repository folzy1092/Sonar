// Как поставить Sonar на iPhone: четыре шага. Один текст на главной (`components/home/Download.astro`) и во
// вкладке «Скачать» кабинета (`components/account/DownloadPanel.astro`) — менять только здесь.
type Translate = (key: string) => string

export function iosInstallSteps(t: Translate): string[] {
  return [
    t('Скачай файл Sonar.ipa для своего iPhone.'),
    t('На компьютере открой файл в Sideloadly. Если у тебя уже настроен другой способ подписи, используй его.'),
    t('Запусти установленный Sonar с экрана «Домой».'),
    t('Для обновлений без компьютера можно добавить свой сертификат и профиль в разделе «Обновления» плеера.'),
  ]
}
