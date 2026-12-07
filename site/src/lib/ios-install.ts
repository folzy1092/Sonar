// Как поставить Sonar на iPhone: четыре шага. Один текст на главной (`components/home/Download.astro`) и во
// вкладке «Скачать» кабинета (`components/account/DownloadPanel.astro`) — менять только здесь.
type Translate = (key: string) => string

export function iosInstallSteps(t: Translate): string[] {
  return [
    t('Скачай Sonar.ipa по кнопке выше.'),
    t('Подпиши его своим сертификатом: файл .p12 и профиль .mobileprovision — в любом приложении для подписи IPA.'),
    t('Установи и разреши запуск: Настройки → Основные → VPN и управление устройством → «Доверять».'),
    t('Дальше Sonar обновляется сам: сертификат укажи один раз в «Система → Обновления».'),
  ]
}
