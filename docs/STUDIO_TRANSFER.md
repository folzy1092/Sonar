# Sonar 1.2.0 · как отделить оформление

Срез 394329aa. Родитель серии 8b7e4c72, его дерево совпадает с c4d8cd14. Состояние main при последующей проверке уже другое. Перенос, публикация и выпуск не выполнялись.

Список ниже упорядочен от старого к новому внутри каждой группы. Для каждого клиента вместе брать связанные тесты. Полный комплект проверок зависит от генератора 1745e029, сценариев студии и двух последних коммитов стенда. Проверки live-устройств и локальный доступ к аудио остаются отдельным этапом.

- Передача дек предшествует проверкам B. Общая логика Авто представлена d5b1bd38, e52899d3 и 1f74e740, затем проба на ПК 18047554 и c18b54c8. Правка A07 b3789e8d расширяет проверки 9e4566b8.
- Очередь на ПК — be6266ef, fd04fff2, переводы 56356bc6, затем 29cef601. iOS — 3b6bd73d. Android — c3edcbe9, ee577f31 и 774b9ee0. Текстовые ключи берутся из pages.ts во всех пяти языках. После выбора правок словарей повторить оба генератора.
- Android 33ddfa6d исправляет восстановление редактора сета после поворота. Серверные выборки 06499874 и 394329aa проверялись поверх 8ff1492f и a2c7e512. Менять настройки сервера для этого не требуется.
- Для нового вида сначала словари и настройка ПК 4315e778, затем dc2bec1a, 6905b50d, 83d61ac0. Стенд сравнения ada49a31 нужен для альбома. Все переключатели по умолчанию выключены. Обычная Классика сохраняется.

## Контрольная сборка без оформления

В отдельном дереве c18b54c8 применены правки функций без пяти коммитов оформления, без нового задания CI и без зависящего от альбома браузерного сценария. В FullPlayerView.swift и QueueSheet.kt совместили источники записей с исходными строками Классики, без largeType и dense. Для 56356bc6 применили исходные переводы и пересобрали мобильные словари. В отдельном индексе на 8b7e4c72 проверены применение локальной разницы classic.patch и совпадение дерева 587ede750d8e17b9c581521fdeff6c0f94b6265a. Архивов и веток выпуска нет.

На функциональном дереве после 1f798cd1 в Helium загрузились App и Вид. Нажатия в плеере дали play и pause на тестовом транспорте, переключение окраски обложки сохранило classic. Два следующих изменения сервера и тестового хоста не затрагивают этот интерфейс. Сборка нативных приложений без оформления на этой копии отдельно не подтверждена.

## Функции, исправления и их проверки

- [9e4566b8](https://github.com/folzy1092/Sonar/commit/9e4566b8eb965c11bea9eb98fa078f107c2191cc) iOS: сравнить передачу и снятие дек в 1533, 2118 и текущем плеере
- [ca0d57e1](https://github.com/folzy1092/Sonar/commit/ca0d57e17f3f8fb58c4d4a68e7efdc6db631181a) iOS: не перезаписывать позицию и не завершать трек старым тиком во время перемотки
- [5e52c714](https://github.com/folzy1092/Sonar/commit/5e52c7143cb523789302fc1f82016f46202cfc18) iOS: показать метки слушателя и цифровые замеры в локальном отчёте по выходам
- [f5abbecd](https://github.com/folzy1092/Sonar/commit/f5abbecd77133bb44c4eb9500e35e25f7ae518cd) iOS: плавно менять скорость по выходным кадрам в локальном графе Dev
- [7fab497d](https://github.com/folzy1092/Sonar/commit/7fab497da9a26e9983d4f3a6f62079cdaecb13d8) iOS: не перезагружать прежний трек по запоздалому статусу после смены деки
- [1d3ca2fc](https://github.com/folzy1092/Sonar/commit/1d3ca2fcc7093319f79284fccadfa2b8bdcf1179) iOS: проверить 100 циклов HLS и локальных файлов на живых AVQueuePlayer
- [e52899d3](https://github.com/folzy1092/Sonar/commit/e52899d3f7dced1814aaf1496e6b18dc01ff0e9e) iOS: учесть голоса обеих записей, плотное вступление и момент передачи баса в Авто
- [58b04bb1](https://github.com/folzy1092/Sonar/commit/58b04bb14a6779b0dc8005d4495d1a33c58709ec) ПК: проверять сессию импорта у границы записи и сохранять плейлист одной транзакцией
- [6075f2cf](https://github.com/folzy1092/Sonar/commit/6075f2cf163ba6c2b938871bfc35ce40899e016b) iOS: проверить передачу одинаковых ref при правках очереди в обоих слотах
- [d5b1bd38](https://github.com/folzy1092/Sonar/commit/d5b1bd38cd99ac2e29fbc20d8fa8ee5a6cd1ce3a) ПК: согласовать вход голосов и баса в Авто, закреплять стык при подготовке второй деки
- [1f65c27d](https://github.com/folzy1092/Sonar/commit/1f65c27de70ab443e824da722b7d47965fc119de) iOS: исключить повторную паузу при потере A2DP во время звонка
- [b7ac48b2](https://github.com/folzy1092/Sonar/commit/b7ac48b2bb1f823d7d88be2759852cb4dc0a6090) iOS: проверить уход эха, ранний конец и цели скорости на 120 переходах
- [10745f39](https://github.com/folzy1092/Sonar/commit/10745f39acdc5b86c01dfc84240d756a05a8fccd) iOS: зафиксировать допуск аудиовыхода и проверки восьми маршрутов
- [fdfdfb88](https://github.com/folzy1092/Sonar/commit/fdfdfb88162244c95f6f63a542a6f2f9b4f9f6fe) iOS: привязать поиск и запуск по ссылке к текущей сессии
- [868b535a](https://github.com/folzy1092/Sonar/commit/868b535a5f6c69531c9110c175293aca6e53bc11) iOS: повторно проверить сессию импорта перед вставкой плейлиста
- [668291ee](https://github.com/folzy1092/Sonar/commit/668291eec4238842cee9c8897533778d0488e04b) Android: согласовать паузу деков, перемотку и команды виджета с текущей очередью
- [1f74e740](https://github.com/folzy1092/Sonar/commit/1f74e74024b8b544bfbb8e578c9b01ac0d035541) Android: учесть вокал обеих дек, ударные и момент передачи баса в автосведении
- [7e123af0](https://github.com/folzy1092/Sonar/commit/7e123af0151e2a44f8f671c431e11b2aeeb97657) Android: подготовить изолированный профиль плеера и измерение стереовыхода AVD
- [18047554](https://github.com/folzy1092/Sonar/commit/18047554788440c01fe18070b84260576fcccf19) ПК: слушать и сравнивать локальные стыки без перемотки плеера, показывать три оценки в Dev
- [688006df](https://github.com/folzy1092/Sonar/commit/688006df7df63ef9f37f1e1451d5b913efc89600) ПК: отменять конкретный запуск импорта и продолжать только оставшиеся строки
- [cc5c758c](https://github.com/folzy1092/Sonar/commit/cc5c758c2c97f1c12994700843f9eb4401679db1) Android: привязать импорт, выдачу поиска и её историю к владельцу сеанса
- [fb751172](https://github.com/folzy1092/Sonar/commit/fb75117240bd8eca52aba60c5f5bcab8b787e3a5) iOS: проверить запрет исходящих запросов в офлайне реальной URLSession
- [bc832e5f](https://github.com/folzy1092/Sonar/commit/bc832e5fe586cb3f2ae5b8d6e16ec31d4c64813d) iOS: перепроверить офлайн после ответа сервиса и сохранить уже открытый локальный файл
- [d90bab05](https://github.com/folzy1092/Sonar/commit/d90bab05059396eca919c1b7ed69b5323a13c817) iOS: сравнить сохранение тона в RenderStream и AVAssetReader на общем сигнале
- [0000c3a9](https://github.com/folzy1092/Sonar/commit/0000c3a9b975ce55fe4cd28cb3c3ff47f781dea7) Android: измерять память, кадры и состояние медиасессии при живом прогоне
- [1be0bdf6](https://github.com/folzy1092/Sonar/commit/1be0bdf6f81c78ae1f5cfb3f429aad43c51cd80f) Android: адаптировать плеер, библиотеку и редакторы к ширине окна и повороту
- [e551a20d](https://github.com/folzy1092/Sonar/commit/e551a20d5a06857b7545cb67b11717d7f73934f4) Android: проверять ошибку восстановления очереди без системного журнала в JVM
- [5ba08789](https://github.com/folzy1092/Sonar/commit/5ba087891b4219fc1902320efde9d660aacb3e43) Android: добавить предпросмотр возврата и доступные действия для текущих строк очереди
- [c3af6052](https://github.com/folzy1092/Sonar/commit/c3af6052540198a28bd9956cf754bcb84c115f22) ПК: разделить историю и отложенные результаты поиска по сессиям
- [1745e029](https://github.com/folzy1092/Sonar/commit/1745e0292a1af620a4b29dbe45f9a951eb244ef6) Проверки: добавить повторяемые библиотеки на 100, 10 000 и 100 000 записей
- [b94ada59](https://github.com/folzy1092/Sonar/commit/b94ada59f9f8c0dcf0fd11da33680363f3cbcabe) Android: учитывать время и скорость опорной позиции MediaSession
- [8ff1492f](https://github.com/folzy1092/Sonar/commit/8ff1492fab89377a7937941e109ba9a069dc3f2a) Сервер: различать повтор и изменение сообщения, собирать страницу за пять запросов и завершать транзакции
- [a2c7e512](https://github.com/folzy1092/Sonar/commit/a2c7e512990168e473ec497e2e68de0700bfd293) Синхронизация: проверить состав операции перед записью и учитывать размер UTF-8 в страницах
- [c18b54c8](https://github.com/folzy1092/Sonar/commit/c18b54c8fdaf946b793b3c5547e6f79e38f7655f) ПК: сгладить смену варианта и ограничить память при повторном прослушивании
- [b4853438](https://github.com/folzy1092/Sonar/commit/b48534388fa2272e0a9db600e23af8441baadd18) Android: сохранить паузу при возврате старой очереди и смене аудиовыхода
- [73858aab](https://github.com/folzy1092/Sonar/commit/73858aab2658cfde2cce99c4f83a7978960861ec) Android: озвучивать название поля поиска по списку один раз
- [bc5677fb](https://github.com/folzy1092/Sonar/commit/bc5677fb77c70532c26bb4602b584615a026efca) Android: проверять выбранную вкладку звука по подписи дочернего поля
- [1fd4b597](https://github.com/folzy1092/Sonar/commit/1fd4b597d94abfa2328740e201f4a673efe74166) iOS: проверить 30 передач и 20 отмен на трёх файлах с EQ и R128
- [33ddfa6d](https://github.com/folzy1092/Sonar/commit/33ddfa6d6cd482ef7148efe203d9a7cd2939eaf9) Android: возвращать редактор сета только для продолжающейся сессии
- [8ed9808d](https://github.com/folzy1092/Sonar/commit/8ed9808d5ad5ce8a43ecb07c264ab1a2b18c6b3a) Android: связать приёмку M01 и V01–V08 с кодом и проверками устройства
- [de1983d9](https://github.com/folzy1092/Sonar/commit/de1983d939d8e2f2b625573ee73c184b29d9afe2) Android: показывать подписи вариантов сведения целиком на узком экране
- [be6266ef](https://github.com/folzy1092/Sonar/commit/be6266ef688b5a1215645ddf3508d4af795bda73) Очередь ПК: различать ручной дубль и похожий трек после перезапуска и фильтрации
- [fd04fff2](https://github.com/folzy1092/Sonar/commit/fd04fff2a0490ddd13bc43e829cb4a23b6d63cc6) Автоплей ПК: отбрасывать старый подбор при смене очереди или сессии
- [3b6bd73d](https://github.com/folzy1092/Sonar/commit/3b6bd73d8c738e0378c9c4cdb60f7a39f7565552) iOS: различать ручные копии и автоплей при перестановках и восстановлении очереди
- [c3edcbe9](https://github.com/folzy1092/Sonar/commit/c3edcbe9780f5b6e4b66767b3d8267f20e5f5a34) Android: сохранять ручные вставки при перестроении Mix и в снимке очереди
- [ee577f31](https://github.com/folzy1092/Sonar/commit/ee577f313dc73d8c67d134154d86303ff4f11939) Android: показывать источник записей в очереди и обновлять группы при смене порядка
- [56356bc6](https://github.com/folzy1092/Sonar/commit/56356bc61551baacc76e67c2576e685f07d2f536) Очередь: перевести причины появления записи на пяти языках
- [774b9ee0](https://github.com/folzy1092/Sonar/commit/774b9ee0f0557c652aec8291f6ed56973e068f8c) Android: выбирать номер снимка после чтения состояния учётной записи
- [29cef601](https://github.com/folzy1092/Sonar/commit/29cef60195bce4eb0bf290ee6283ec88556aeb6b) Очередь ПК: показать происхождение, вставлять диапазон за проход и убирать выбранную запись по её ID
- [b3789e8d](https://github.com/folzy1092/Sonar/commit/b3789e8d7c58987fa07bfb9e9a45027b2bd1cca8) iOS: вернуть громкость A при отказе или раннем конце ещё не принятой B
- [06499874](https://github.com/folzy1092/Sonar/commit/0649987496de06ce1cee78afa1a71f29a3b4d4cc) Сервер: читать участников и карточки ленты группами с проверкой состава ответа
- [2716c8e0](https://github.com/folzy1092/Sonar/commit/2716c8e004e8eafa9360a0f1672fc49dd39f4fc6) iOS: запускать проверки очереди и выходных буферов AVAudioEngine на macOS
- [394329aa](https://github.com/folzy1092/Sonar/commit/394329aafbbbb8756c12aaeb322ce6e6f85ec717) Сервер: сверить места всех тарифов и уникальность устройства в списке друзей

## Оформление по выбору

- [ada49a31](https://github.com/folzy1092/Sonar/commit/ada49a31bdbf5abc117dab93d08af1e81ce9bd41) Дизайн: сопоставить две композиции и Классику на Главной, в очереди и плеере
- [4315e778](https://github.com/folzy1092/Sonar/commit/4315e778a6c5ae92e1b9ee86024c35c163dec99f) Дизайн: добавить в Вид отдельный предпросмотр Главной, плеера и очереди ПК
- [dc2bec1a](https://github.com/folzy1092/Sonar/commit/dc2bec1ac621241b6a2e0bbe59dd7a17d69630b5) Дизайн: включать крупный шрифт и плотную сетку на iPhone по выбору
- [6905b50d](https://github.com/folzy1092/Sonar/commit/6905b50d98c1a1c01c4e44c80be53e39e802e5ee) Дизайн: крупный шрифт и плотная сетка на Главной, в плеере и очереди Android
- [83d61ac0](https://github.com/folzy1092/Sonar/commit/83d61ac0abbc9620da7661d95476c2f9142532a5) Дизайн: сохранить шкалу и названия на узком экране с крупным шрифтом

## Стенды и интеграция

- [43fa4ea8](https://github.com/folzy1092/Sonar/commit/43fa4ea84dc21e0cd0a809347968c5870c2d8775) Проверять экраны, звук и отдельный тестовый телефон на dev
- [1f798cd1](https://github.com/folzy1092/Sonar/commit/1f798cd1bbd22284f80addaecbb67ad1827d21a6) Пройти меню очереди с дубликатами и вставкой при открытом меню

## Журналы

- [b8dcea7e](https://github.com/folzy1092/Sonar/commit/b8dcea7e9def5137f2f770dca7602494189b9197) Студия: зафиксировать исходные сбои, проверочные сценарии и оставшиеся маршруты dev
- [56ee7953](https://github.com/folzy1092/Sonar/commit/56ee7953975822bdab561b1ebd94653a75c37e34) Студия: записать проверки трёх клиентов, базы и автономного сравнения
