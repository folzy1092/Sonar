# Sonar 1.2.0 · как отделить оформление

Срез 4bfeb342. Родитель серии 8b7e4c72, его дерево совпадает с c4d8cd14. Состояние main при последующей проверке уже другое. Перенос, публикация и выпуск не выполнялись.

Список ниже упорядочен от старого к новому внутри каждой группы. Для каждого клиента вместе брать связанные тесты. Полный комплект проверок зависит от генератора 1745e029, сценариев студии и двух последних коммитов стенда. Проверки live-устройств и локальный доступ к аудио остаются отдельным этапом.

- Передача дек предшествует проверкам B. Общая логика Авто представлена d5b1bd38, e52899d3 и 1f74e740, затем проба на ПК 18047554 и c18b54c8. Правка A07 b3789e8d расширяет проверки 9e4566b8.
- Очередь на ПК — be6266ef, fd04fff2, переводы 56356bc6, затем 29cef601. iOS — 3b6bd73d. Android — c3edcbe9, ee577f31 и 774b9ee0. Текстовые ключи берутся из pages.ts во всех пяти языках. После выбора правок словарей повторить оба генератора.
- Android 33ddfa6d исправляет восстановление редактора сета после поворота. Серверные выборки 06499874 и 394329aa проверялись поверх 8ff1492f и a2c7e512. Менять настройки сервера для этого не требуется.
- Для нового вида сначала словари и настройка ПК 4315e778, затем dc2bec1a, 6905b50d, 83d61ac0. Стенд сравнения ada49a31 нужен для альбома. Все переключатели по умолчанию выключены. Обычная Классика сохраняется.

## Контрольная сборка без оформления

В отдельном дереве c18b54c8 применены правки функций без пяти коммитов оформления, без нового задания CI и без зависящего от альбома браузерного сценария. В FullPlayerView.swift, QueueSheet.kt, TrackRow.kt и FullPlayerScreen.kt совместили источники записей с исходными строками Классики, без largeType и dense. Сайт 844a1da1 и протоколы android/qa переносятся отдельно. Для 56356bc6 применили исходные переводы и пересобрали мобильные словари. В отдельном индексе на 8b7e4c72 проверены применение локальной разницы classic.patch и совпадение дерева e7a507d749be21bb63e9098d472bef7d348708dd. Архивов и веток выпуска нет.

На функциональном дереве до 783d0040 в Helium загружены App и Вид. Проверены play и pause на тестовом транспорте, переключение окраски обложки сохранило classic. Сборка и проверка типов прошли. Для расширенного дерева проверка применения патча выполнена заново. Для Android без новой сетки в c4dbdbdf проверена отдельная проекция с деревом android/app 9930c428cc7a517df01647d77374dac4f521dbf5. Нужен общий пример windows/src/player/blend/set-builder.fixture.json из патча. С ним прошли 4244 из 4244, 19 скриптов и сборка debug APK. Для iOS без оформления остаётся полная приёмка.

Вне рабочего дерева проверить `git apply --check classic.patch` на 8b7e4c72. Применить в чистой отдельной копии через `git apply --index classic.patch` и сверить `git write-tree` со значением выше. Снять патч до коммита можно на той же копии через `git apply --index -R classic.patch`. Для уже зафиксированных изменений использовать обратные коммиты от зависимых к базовым. Не переносить этот патч целиком на изменившийся main без повторного сравнения.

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
- [14527e0f](https://github.com/folzy1092/Sonar/commit/14527e0f4b0d149d26e8c7c798cc991ded40a98a) Сохранить происхождение уже сыгранных рекомендаций и различать ручные дубли в подборе
- [a924ca26](https://github.com/folzy1092/Sonar/commit/a924ca26644b358dd9fbbd26b728b878559d4e1b) Android: отменить запуск потока при системной остановке и запоздалой команде Mix
- [ab576823](https://github.com/folzy1092/Sonar/commit/ab576823f0d5388f36ead363cf6f2b3c2db8c405) Android: не запускать поздний выбор из машины после паузы или смены слушателя
- [c755bef9](https://github.com/folzy1092/Sonar/commit/c755bef9066e84a4bbc66c2b7e698080e023c4fe) iOS: проверить 20 смен цели на выходе микшера и пропускать повторную запись скорости
- [530cfc98](https://github.com/folzy1092/Sonar/commit/530cfc98f10dd3ecba4e71f319fef59064cc551e) iPhone: загрузка готова только после переноса целого файла и записи индекса
- [fc4bd398](https://github.com/folzy1092/Sonar/commit/fc4bd398a7e55365905c17c140d4176e84325128) ПК: синхронные шкалы перехода и правка пробы B с отменой и привязкой к долям
- [2cf841b2](https://github.com/folzy1092/Sonar/commit/2cf841b27fd46655f572684bb76c17aff250b506) Android: не выводить вторую обложку под текстом в широком плеере
- [694b3067](https://github.com/folzy1092/Sonar/commit/694b3067ba9de146b72334939bed2973ef3bf538) iPhone: уточнить версии треков при переносе и отделить ручной выбор пары
- [f433be09](https://github.com/folzy1092/Sonar/commit/f433be091cdc10af066b6b6c3cadcc643a5ac3df) ПК: различать концертные версии, Radio Edit и Clean при сопоставлении треков
- [3830f844](https://github.com/folzy1092/Sonar/commit/3830f844e238aa8d2c5af24825bb43cc9cf475e7) Android: завершать прерванный перенос очереди только в выбранном аккаунте
- [70f96a69](https://github.com/folzy1092/Sonar/commit/70f96a69a1618915873a30279fcc4195c48a304a) iPhone: дать выбрать версию в строке переноса и вернуться к автовыбору
- [1961042d](https://github.com/folzy1092/Sonar/commit/1961042d1532c0ad638aa95b8bf80f1c7110bc03) Android: различать версии записей и сохранять ручной выбор при переносе
- [12da3687](https://github.com/folzy1092/Sonar/commit/12da3687630ed6127e8c5bb37075fd56160e0aca) Перенос: отделить выбор версии и повтор ненайденных от общего снимка, добавить CSV и страницы по 50 строк
- [4e8052f4](https://github.com/folzy1092/Sonar/commit/4e8052f4fa298fad2382545ac6bbb401a7dc87e4) Android: сверять все пометки концерта и ремикса после очистки названия
- [8e8db5ec](https://github.com/folzy1092/Sonar/commit/8e8db5ec32cc030b145370ec1fd70910aaa70b9a) Android: выбирать издание в строке переноса и возвращаться к автовыбору
- [faceb25d](https://github.com/folzy1092/Sonar/commit/faceb25d4b1d81be1e337280fa3a3a34efc44edb) iPhone: отменять конкретный запуск переноса и повторять выбранные строки снимка
- [87540ce7](https://github.com/folzy1092/Sonar/commit/87540ce792e299e39d86969eabf73ffcf8e283bc) iPhone: страницы ошибок переноса, выборочный повтор и обезличенный CSV
- [8471ec4c](https://github.com/folzy1092/Sonar/commit/8471ec4cce64210233106ac3da2a5d2bd3bb585d) Сведение: вернуть пробу для двух локальных файлов с проверкой версии, мест в очереди и владельца
- [08415a8e](https://github.com/folzy1092/Sonar/commit/08415a8e3a279943fe80d85eb5e558301eabc612) Офлайн: переводы для сведений о кэше и объёме очистки
- [6cc8b576](https://github.com/folzy1092/Sonar/commit/6cc8b57665e4cc650dc6cc6018cf71cae8054c07) iPhone: проверять восстановление индекса на 50 тысячах временных файлов
- [6b6e6644](https://github.com/folzy1092/Sonar/commit/6b6e6644c0e2dea79fadf34d58e12bca55b5facb) Сервер: формировать краткие категории ошибок и отбирать поля отчётов
- [8e66a5fa](https://github.com/folzy1092/Sonar/commit/8e66a5fa27bcea08ebb24527b228a041a0bfbe5c) iPhone: проверять файл индекса одним чтением метаданных при восстановлении
- [726f6ab8](https://github.com/folzy1092/Sonar/commit/726f6ab858a6b27eb773130337de519adad72832) Сервер: показывать локально отставание повторов и сверок
- [999bbdc3](https://github.com/folzy1092/Sonar/commit/999bbdc342c85488c29ca945fbcfa02e8e2d3954) iPhone: поднимать следующий заказанный трек и ограничивать загрузки при слабой сети
- [1770b18e](https://github.com/folzy1092/Sonar/commit/1770b18e510f3a24c9089856b790142b9e1cd42f) iPhone: очищать только проверенный снимок кеша и сохранять файлы активной пары
- [84d396c8](https://github.com/folzy1092/Sonar/commit/84d396c8e7a2e2872b1ac46f0fb6d7e4bf480611) iPhone: показывать карту кеша, прогноз очистки и освобождённые байты
- [17acb7f6](https://github.com/folzy1092/Sonar/commit/17acb7f6c35fd6f1a12889be5b679f0cafaf6593) Android: повторять только ненайденные строки и выгружать обезличенный отчёт переноса
- [5a425ab7](https://github.com/folzy1092/Sonar/commit/5a425ab72bd72482a54a7efeeb0a764f3c71ee91) Сервер: проверить повторы, отмены и сверку суммы пополнения
- [8b346345](https://github.com/folzy1092/Sonar/commit/8b3463452d0f5d74edc790d8f76f30ca1665affb) Сервер: проверить смену кассы между заказами и предупреждения запуска
- [a5347858](https://github.com/folzy1092/Sonar/commit/a534785890094d9579ff76582970f0d95b868467) Android: продолжать отменённый перенос с непроверенных строк снимка
- [de50a4e6](https://github.com/folzy1092/Sonar/commit/de50a4e64570f07fd716ff67f834dcf75d4f39a5) O03. Проверять доступность локального звука и повторно сохранять трек после потери файла
- [0eb2abc9](https://github.com/folzy1092/Sonar/commit/0eb2abc92b91beb67c14859da69c1e308a580e89) O03. Показывать в меню трека, откуда доступен звук
- [93e843a3](https://github.com/folzy1092/Sonar/commit/93e843a3f4682e5558b67db2c532292ba8dcecb5) Офлайн: перевести выбор плейлистов и оценку загрузки для поездки
- [13772f1f](https://github.com/folzy1092/Sonar/commit/13772f1f4fa64caa29014d0bc37f116175deab21) Mix: разделить причины, сборки и повторы в локальной тестовой выгрузке
- [844a1da1](https://github.com/folzy1092/Sonar/commit/844a1da106385d6e737b9de67df416a6bca150ea) Сайт: дать послушать две длины перехода на тестовых сигналах
- [b2527c93](https://github.com/folzy1092/Sonar/commit/b2527c93bcda88ff0272d1de845084f89904a13d) O07. Оценивать новые загрузки, общие обложки и тексты выбранных плейлистов
- [164ad9d2](https://github.com/folzy1092/Sonar/commit/164ad9d20cd9d68fc952625bd0ce6a686c718982) Комнаты: измерять рассинхронизацию у 2–8 слушателей и проверять смену сессии
- [967c62b8](https://github.com/folzy1092/Sonar/commit/967c62b856680b5fc514588aa626b7a0715b4ab3) ПК: проверять сессию перед записью ответов обмена и продвижением курсоров
- [36078cf5](https://github.com/folzy1092/Sonar/commit/36078cf57511f84cd25ff2ed4ebac42ee09e2f78) O07. Показывать оценку поездки и начинать загрузку только после подтверждения
- [3fdfe83d](https://github.com/folzy1092/Sonar/commit/3fdfe83d5be66d533051cd2f3322393f71fad762) ПК: пропускать уже применённые ревизии и отделять докачку разных входов
- [2f2f43e5](https://github.com/folzy1092/Sonar/commit/2f2f43e5e4bf5bd3f45adf6581985118f2b00209) ПК: привязать обмен по Wi-Fi к гостевому сеансу при приёме запроса
- [f77a8a2b](https://github.com/folzy1092/Sonar/commit/f77a8a2bd258c4f926ad7d60acb0780c81bfbdc6) O03. Восстанавливать с ПК пропавшие или неполные файлы при том же индексе
- [50dd40f6](https://github.com/folzy1092/Sonar/commit/50dd40f658924553dcfc13b2ec7ff7cd53eb00fd) O04. Согласовать выдачу файлов плееру с одновременной очисткой кэша
- [f7d5a084](https://github.com/folzy1092/Sonar/commit/f7d5a0846d53dadb0d7f71216686c6d99523e2d8) D03 и D08. Учитывать позднюю разметку второго трека до загрузки дека на iPhone
- [76fc0080](https://github.com/folzy1092/Sonar/commit/76fc00806f0e360a56c2d26aedd18237f57cbd28) D03 и D08. Пересчитывать стык на Android до преролла и сохранять выбранный дек
- [ce5bd80a](https://github.com/folzy1092/Sonar/commit/ce5bd80a66e97a967ea5427015d8b364a102ad4d) ПК: связать очередь синхронизации с владельцем и разделить повтор по категориям
- [dd27ff36](https://github.com/folzy1092/Sonar/commit/dd27ff36aad2480ce7e4bb31daa2840aa69e7d36) ПК: показывать состояние обмена и повторять ожидающие изменения по категориям
- [0c48963a](https://github.com/folzy1092/Sonar/commit/0c48963a48068d42abb61ce6ca081c74304c88e5) ПК: сверять владельца библиотеки перед фоновым обменом
- [cc200819](https://github.com/folzy1092/Sonar/commit/cc2008191cdfa5897b26da59c17f9343f172d306) Обновить словари состояния синхронизации на пяти языках
- [a893819f](https://github.com/folzy1092/Sonar/commit/a893819fb95422881ff323f8006a4304b13ed3ea) ПК: проверять результат по каждой позиции и различать неполную синхронизацию
- [4191ae74](https://github.com/folzy1092/Sonar/commit/4191ae74ec12ca7563f4ed4f25d3f59b839032e9) ПК: учитывать смену сессии при обмене подключениями
- [847146b0](https://github.com/folzy1092/Sonar/commit/847146b09083f5e4bc79670ac8a14c4adda78b58) Синхронизация: подтверждать новые, повторные и пропущенные прослушивания по позициям
- [814a712e](https://github.com/folzy1092/Sonar/commit/814a712e9a71c91c63c3bce93bf890bd07361a11) Комнаты: сверять ревизию прав и очереди, дожидаться смены ведущего
- [d25f70e6](https://github.com/folzy1092/Sonar/commit/d25f70e6e657539c9128c53b9be6f9bd9dc835ce) ПК. Сохранять личный выбор при входе в комнату и повторном запуске
- [d8c49ce8](https://github.com/folzy1092/Sonar/commit/d8c49ce838928d9a169f01fd738da263404226f2) G04. Сверить порядок 176 сетов Swift и ПК с жадным выбором
- [5bd8906a](https://github.com/folzy1092/Sonar/commit/5bd8906a1d30ad85211287fdfcb51671dd172a91) G04. Сравнивать две полные цепочки сета и сглаживать стыки на трёх платформах
- [450a2b2f](https://github.com/folzy1092/Sonar/commit/450a2b2f7aa71488a7241c88cfc0c4bfe41aaa17) ПК: точно перематывать трек с замедлением при удалении указателя от полосы
- [1719fc71](https://github.com/folzy1092/Sonar/commit/1719fc71b7c4abd7a4a58d7b532258e1764bb8bc) ПК: не стирать новую очередь запоздалым ответом при повторном входе
- [bfac9660](https://github.com/folzy1092/Sonar/commit/bfac9660ff20f50d5e6bdb810b3ff38b8fd5c0ac) Комнаты. Учитывать голос, готовность и право менять очередь по участнику
- [c7fa851d](https://github.com/folzy1092/Sonar/commit/c7fa851db965dfabce4397a5c057dd83689f3024) O05. Сохранять прежнюю склейку на iOS при отмене и отказе замены
- [109558fd](https://github.com/folzy1092/Sonar/commit/109558fda950cba16cca8aaf8c4c8ce75792d370) J08. Сохранять новую очередь iOS при повторном входе в тот же аккаунт
- [8f3f821e](https://github.com/folzy1092/Sonar/commit/8f3f821e1060320d522a645c245a28d67d024859) Комнаты. Обновлять права при пропуске сообщения об отзыве
- [e99d9419](https://github.com/folzy1092/Sonar/commit/e99d9419808d6f6c5dbbf1a440db65afad16ad99) ПК: отменять запоздалые действия медиатеки и пульта при смене пользователя
- [c23575f4](https://github.com/folzy1092/Sonar/commit/c23575f4a3cd546baa6ab5cf5d42d0c40878cb95) Комнаты. Измерять расхождение до и после доставки перемотки
- [31810b3d](https://github.com/folzy1092/Sonar/commit/31810b3d0f88043c51cc7a97b4d2ad18c35f2660) ПК. Выбирать следующий трек, сообщать готовность и менять очередь по правам
- [9a027774](https://github.com/folzy1092/Sonar/commit/9a02777415099fbddc27452b183b31f5f2d15dba) ПК. Сохранять ревизию и выбор слушателя при повторе приглашения
- [23aa4a81](https://github.com/folzy1092/Sonar/commit/23aa4a81122b910598c9de9b0ebbbfb0c8958336) ПК: раздельные медиатеки и сохранение очереди только в своей сессии
- [773789f8](https://github.com/folzy1092/Sonar/commit/773789f880350455b3e3c4bdbcfa99abc2737de0) Словари комнат для iOS и Android на пяти языках
- [634be2c8](https://github.com/folzy1092/Sonar/commit/634be2c879c2e7eeb8f50e604828eff0dca84360) ПК: сохранить идентификатор установки при входе из гостевой медиатеки
- [cc8d0ef6](https://github.com/folzy1092/Sonar/commit/cc8d0ef62451914e83575af24e6e4719662a4f4f) ПК: продолжать нумерацию обмена по Wi-Fi после смены гостевой медиатеки
- [ec1c2890](https://github.com/folzy1092/Sonar/commit/ec1c28901f466fe392992f32da4a471e81ed6a0b) Комнаты: уточнить условие применения ответа в названии проверки
- [f76944c7](https://github.com/folzy1092/Sonar/commit/f76944c712cca38b5f14bc4b873788516e34e9fa) Комнаты: сверять начальные права, голос и готовность в карточках участников
- [eb4eab40](https://github.com/folzy1092/Sonar/commit/eb4eab40a53249526f64a0d44f6c4f86034d55c3) B06. Продолжать возврат скорости iOS после перемоток на паузе
- [51d9ced9](https://github.com/folzy1092/Sonar/commit/51d9ced9e76749f0154fdafcb2378123d2a895b9) A05. Не возобновлять музыку на динамике iPhone после потери наушников при звонке
- [6d607f40](https://github.com/folzy1092/Sonar/commit/6d607f40f877afeb572a780d03db706d58d2ebfe) Android: продолжать перенос очереди после сбоя без повторной замены снимка
- [f8f4a25d](https://github.com/folzy1092/Sonar/commit/f8f4a25d153194a52e61feb3d67be75ed1696abe) ПК: добавить локальный приватный сеанс и учитывать момент старта второй деки
- [064821e3](https://github.com/folzy1092/Sonar/commit/064821e3e8183c141febd3bd75d6c589ed5bfc81) ПК. Показывать доступные треки из комнаты и сохранять подборку в своей сессии
- [47db36f5](https://github.com/folzy1092/Sonar/commit/47db36f506dc3ee08ff2a1d301ffee1cc95d401a) Добавить переводы выбора треков из комнаты и приватного сеанса в общие словари
- [8dcb8a11](https://github.com/folzy1092/Sonar/commit/8dcb8a119da0687d7d2a531580a53e4a5db8070f) M01 и R02. Записывать выдачу Sonar Mix и отклик в рамках исходного входа
- [bb1971bf](https://github.com/folzy1092/Sonar/commit/bb1971bf9ba9966dfcf3f36b9eb26f8a5a9d3059) Профили: дать владельцу посмотреть страницу и сверять схожесть по настройкам обоих друзей
- [24177320](https://github.com/folzy1092/Sonar/commit/24177320afbe9f9b0d930f6f3518731582640d55) ПК: показывать гостю и другу профиль с сервера и пояснять границы блокировки
- [9ae23b33](https://github.com/folzy1092/Sonar/commit/9ae23b33a0e354796ff0769d1eac7be769ce54fd) ПК. Разделять данные Главной и дневные подборки по владельцу медиатеки
- [0572c56e](https://github.com/folzy1092/Sonar/commit/0572c56eed5ebaa3d5bf602351dadc7f69c6c00c) Обновить словари мобильных приложений для предпросмотра профиля
- [7718896b](https://github.com/folzy1092/Sonar/commit/7718896b92b6b9b796787ca2f56a288c92749c46) Проверять смену масштаба в текущей библиотеке после записи настройки
- [622daac1](https://github.com/folzy1092/Sonar/commit/622daac1b01bb3a0dc66f6dd0a9909d87cd1cb01) Профили: проверить роли через FastAPI, перенос длинных строк и отказ сети
- [365e8a5b](https://github.com/folzy1092/Sonar/commit/365e8a5b38c1d01cdd4353046dd73e958ed13bce) H04 iOS. Сохранить цвета обложки и контраст подписей при смене треков
- [a4c26244](https://github.com/folzy1092/Sonar/commit/a4c262443a2a058097c0bea8872a0018a3ed2dd1) Android: плавно менять палитру плеера только по актуальной обложке
- [0af8f528](https://github.com/folzy1092/Sonar/commit/0af8f528af5f160a3fbe23df610a0ebbd4eb3da4) ПК: очищать список друзей при смене аккаунта и проверять поколение ответа
- [4c4bfb44](https://github.com/folzy1092/Sonar/commit/4c4bfb44be9f80b4b1654cd39d90bb0b92516877) Sonar Mix: ждать метку текущей библиотеки перед записями и чтением похожих
- [a60c47df](https://github.com/folzy1092/Sonar/commit/a60c47df32f895cc21ce4874140004e66f949eb6) ПК. Разделять выдачу Sonar Mix и отметки треков при смене слушателя
- [47da43c0](https://github.com/folzy1092/Sonar/commit/47da43c0e2543229b976a6044bceca2ea0cb5758) H04 iOS. Повторить загрузку обложки и палитры после выхода из офлайна
- [960db591](https://github.com/folzy1092/Sonar/commit/960db591364f150b03d3d52eb04ced18a84da0e6) ПК. Не возвращать подборку комнаты после переключения приватного сеанса
- [1f1461e8](https://github.com/folzy1092/Sonar/commit/1f1461e8ae37c7f1fbddccd1b60e82204e89d8e8) Повторить загрузку подборок после подтверждения библиотеки
- [402b0c10](https://github.com/folzy1092/Sonar/commit/402b0c10d2195809b67dea51b616d4b3167e45de) Убирать прежнее прослушивание сразу и при удалении из друзей
- [99060d97](https://github.com/folzy1092/Sonar/commit/99060d97f332dcc0c7a3ea71c15cb7bd05f39ee9) H04 iOS. Отличать небольшой логотип от тёмного цветного поля обложки
- [24a022fb](https://github.com/folzy1092/Sonar/commit/24a022fb2d59fa4012aa93fdae84f3f1fc1efef4) ПК: показать друзей и историю из профиля, отменять старый микс на двоих
- [ae995016](https://github.com/folzy1092/Sonar/commit/ae9950163a4f9506bf66d338e09526d45256987f) Обновить переводы открытых разделов профиля
- [4a919b37](https://github.com/folzy1092/Sonar/commit/4a919b3777afcc78eba4779d204541d98b8d8369) Android: сохранить контраст исполнителя и длительности в очереди
- [0c32c0d8](https://github.com/folzy1092/Sonar/commit/0c32c0d8f416463b37d4901cc25629dccd6b9d76) Профили: показывать короткую историю в минутах и секундах
- [7576cff7](https://github.com/folzy1092/Sonar/commit/7576cff7cd136fb546bbdbd6a30a30f603fee2ff) Android: сохранить оттенок тёмной обложки даже при слабой цветности
- [81720e46](https://github.com/folzy1092/Sonar/commit/81720e46d45175e97c98f48803f50771aca77834) ПК: проверять завершение параллельных сохранений в трёх сессиях
- [bceadbe9](https://github.com/folzy1092/Sonar/commit/bceadbe9945a527e96492da382f32f8b742c0a82) H04 iOS. Брать основной цвет тёмной обложки при отсутствии отдельного акцента
- [c4dbdbdf](https://github.com/folzy1092/Sonar/commit/c4dbdbdfe51c0a1938ddb35ffd883fed41a23abf) H04 iOS. Сохранить читаемость исполнителя в истории и подписей выбора вкладок
- [d42c4136](https://github.com/folzy1092/Sonar/commit/d42c4136d808e681c2124edecac1e10f6a7c6825) B04 iOS. Сравнить голос и атаки после нативного микшера и при возврате скорости
- [ea32ff57](https://github.com/folzy1092/Sonar/commit/ea32ff573a4e98f53cb27ee0c43f52bc82324af6) B07 iOS. Повторно проверить локальную пару и файл следующей деки перед запуском
- [4182baad](https://github.com/folzy1092/Sonar/commit/4182baad3970e43094a5b78386bdee9eb059eac6) ПК: обмениваться метками локальной пробы и сохранять точный шаг в одну шестьдесят четвёртую доли
- [7084f365](https://github.com/folzy1092/Sonar/commit/7084f3654e998d3714a6528928476bd99a051f9e) Обновить общие словари для рецептов перехода
- [af609041](https://github.com/folzy1092/Sonar/commit/af609041f5cb16ba3af55f8f70e57bcef50fd07c) ПК: отмечать низкие атаки внутри такта и передавать бас по устойчивой серии
- [ba921c69](https://github.com/folzy1092/Sonar/commit/ba921c69ec5fd92686fd60fd1b528067ec4a0f1f) ПК. Учитывать локальные уточнения при выборе перехода для пары треков
- [3e4d4590](https://github.com/folzy1092/Sonar/commit/3e4d459097a5aa5083c509991c9f1520bf2ab6d3) H04 iOS. Подбирать цвет мелкого акцентного текста под материал очереди
- [0063d8a3](https://github.com/folzy1092/Sonar/commit/0063d8a30d1b4447fd1e7f673ee3232e80533c82) Обновить словари для причин оценки перехода
- [dbeb4d65](https://github.com/folzy1092/Sonar/commit/dbeb4d65a3a87c686366f0b08fc6b9a4cdb3057f) Android: согласовать цвет системных значков с фоном очереди
- [30e272fd](https://github.com/folzy1092/Sonar/commit/30e272fd9fcf2714314f785b03873c1ffae547a9) ПК: сохранять карту первой версии до успешного обновления и отбрасывать неполные данные
- [8177b779](https://github.com/folzy1092/Sonar/commit/8177b7795081552e3ab8da888569e36abfb8690d) ПК. Возвращать шаг линейки при отмене рецепта и убирать устаревший код
- [74e5569f](https://github.com/folzy1092/Sonar/commit/74e5569f9101d43ec318ea3a4ea898d9c5998a2d) C01, C06, E01 iOS. Обмен басом по серии ударов и обновление карт до преролла
- [dd82c448](https://github.com/folzy1092/Sonar/commit/dd82c448f6a64b472a046c2f48fa13959377f4bc) ПК: снимать лишние запросы анализа при перемотке очереди и пересчитывать стык до подготовки второй деки
- [8794ebbe](https://github.com/folzy1092/Sonar/commit/8794ebbe15f301d7937b6d2c19a6f91c95a490fa) ПК: сверять уход ритма и удвоение темпа по акцентам в самом стыке
- [4bc736ea](https://github.com/folzy1092/Sonar/commit/4bc736ea3bd714e55d876328c8603036817851e0) Android: отмечать низкие атаки внутри такта и передавать бас по устойчивой серии
- [aa413132](https://github.com/folzy1092/Sonar/commit/aa41313202d0c354be64b081f593a0cdf4a603dd) ПК: проверять локальную тональность у стыка и отказываться от сомнительного сдвига
- [7634d325](https://github.com/folzy1092/Sonar/commit/7634d325d43b4a4c24f5d5d4c0f791c93814fd4f) Android: пересчитывать стык по свежей карте до преролла
- [96bbc5e1](https://github.com/folzy1092/Sonar/commit/96bbc5e167acbb0de8d938352a059f152720c3b4) ПК. Находить музыку по опечатке, раскладке и транслиту и учитывать точное имя
- [dfa80078](https://github.com/folzy1092/Sonar/commit/dfa8007807ffa6c2070b7e6e56ebc69e7e23c5b7) ПК: отличать паузу от серии вне сетки и проверять обе доли половинного темпа
- [f075f229](https://github.com/folzy1092/Sonar/commit/f075f2290f0fbc5b607e2a0e0bfb519ebd5fecf3) Android: учитывать уход ритма и рисунок акцентов у каждого стыка
- [4f97b100](https://github.com/folzy1092/Sonar/commit/4f97b100200993c6b6b4975f73da4abb36a99f52) C08 iOS. Снимать ненужные запросы анализа и ограничивать расход памяти и трафика
- [1e4c44fa](https://github.com/folzy1092/Sonar/commit/1e4c44fad608df66cfa3995ca195c11a3b87e4fc) Android: сверять тональность в зоне перехода перед сдвигом тона
- [69c315d5](https://github.com/folzy1092/Sonar/commit/69c315d54dca47a828027874f2b0c1b0aa13fcfb) ПК: различать повторяющиеся части записи и беречь последнюю реплику и паузу в Авто
- [2481ead4](https://github.com/folzy1092/Sonar/commit/2481ead470408e4f89f3213c11502ec67d367375) C02 и C03 iOS. Проверять сетку в каждом стыке и акценты при половинном темпе
- [947d58aa](https://github.com/folzy1092/Sonar/commit/947d58aab2f99aa824cb2197faadac0f8f783c4b) ПК: сверять тон только в слышимой части перехода и принимать пустой ключ старой карты
- [57f7796a](https://github.com/folzy1092/Sonar/commit/57f7796a6b28e3056e58cc5f5728ebb02a665967) C07 iOS. Сравнивать тональность только в слышимом наложении и беречь старые карты
- [1864a11f](https://github.com/folzy1092/Sonar/commit/1864a11fb662feefcaa6cc8245248a59f208372b) Android: останавливать загрузку анализа при уходе с Wi‑Fi и проверять размер по ходу склейки
- [a2d992b9](https://github.com/folzy1092/Sonar/commit/a2d992b94a9cd56a60a4269bdfbba64a5bb9e2d2) ПК: выбирать длину перехода по фразам, плотности и доступному времени обеих дек
- [f0899941](https://github.com/folzy1092/Sonar/commit/f0899941c20d218c12f5d6a49fa3cb4a3b40981a) ПК. Возвращать фокус в поиск и открывать действия трека с клавиатуры и удержанием
- [d71d9e4e](https://github.com/folzy1092/Sonar/commit/d71d9e4ebfda44cc5a8fd139d6028f2799da6f19) ПК. При склейке треков оставлять точное название до выбора сервиса
- [6d2e22f1](https://github.com/folzy1092/Sonar/commit/6d2e22f168a4a6e7de47640e8d63a1d2325f671b) C04 и D06 iOS. Различать повторяющиеся части и снижать оценку обрезания концовки
- [275eefc8](https://github.com/folzy1092/Sonar/commit/275eefc815d93ab35bbf213a93900e95a2cbc289) Android: снимать невостребованные запросы и ограничивать расход памяти при анализе
- [6e50d744](https://github.com/folzy1092/Sonar/commit/6e50d744ed8274c2805fb1e8b7bb6eabd27a3c25) ПК: находить перекрывающиеся строки без полного перебора текста для каждого варианта
- [72cdaf6e](https://github.com/folzy1092/Sonar/commit/72cdaf6e98b963eb189bf119941c4d63bf7432c0) ПК: оставить один вариант позднего фильтра при одинаковом звучании
- [95e62d13](https://github.com/folzy1092/Sonar/commit/95e62d133bb7de57ce4bd668a78f38ce98105b71) Android: проверять тональность только на слышимом участке наложения
- [c100807b](https://github.com/folzy1092/Sonar/commit/c100807ba4b4582374a8bc1f2a8ce969195652fd) Android: различать части трека и беречь припев, паузу и последнее слово в Авто
- [8a9bb796](https://github.com/folzy1092/Sonar/commit/8a9bb79649178f8b0f5a4d5411acc3b1e637644d) D01, D04 и D05 iOS. Подбирать длину по фразам и голосу с учётом записи обеих дек
- [05065129](https://github.com/folzy1092/Sonar/commit/05065129de031c23bedefe8eb3ba87407972d776) Android: выбирать длину перехода по голосу, фразам и запасу времени обеих дек
- [74268a87](https://github.com/folzy1092/Sonar/commit/74268a8716ebe85db87eb95ac804a0a6b272d9ac) ПК: прерывать поиск в большой офлайн-библиотеке и ограничить сортировку первыми совпадениями
- [f2e9d5b5](https://github.com/folzy1092/Sonar/commit/f2e9d5b5a3ab83360a8d0b4d0865498289ab2eee) ПК. Собирать сет на 20, 45 или 90 минут с учётом скорости, срезов и наложений
- [79972dfc](https://github.com/folzy1092/Sonar/commit/79972dfc9e0459204558758a1649db95b00762cd) iOS. Искать пересечение голосов по индексу и повторно использовать огибающие пары
- [783d0040](https://github.com/folzy1092/Sonar/commit/783d00408bb90c7a787e466e22476e9cee65628c) Телефоны: обновить общие словари для расчёта длительности сета
- [0e869a35](https://github.com/folzy1092/Sonar/commit/0e869a3595a1d886e8d237dfb7fc42d16a314acc) ПК: сохранять поиск локальным при возврате сети и ждать явного открытия ссылки
- [4bfeb342](https://github.com/folzy1092/Sonar/commit/4bfeb34212e0b4616c522af0619502881e565f26) ПК: подсказывать точное имя в другой раскладке раньше расширенного названия

## Оформление по выбору

- [ada49a31](https://github.com/folzy1092/Sonar/commit/ada49a31bdbf5abc117dab93d08af1e81ce9bd41) Дизайн: сопоставить две композиции и Классику на Главной, в очереди и плеере
- [4315e778](https://github.com/folzy1092/Sonar/commit/4315e778a6c5ae92e1b9ee86024c35c163dec99f) Дизайн: добавить в Вид отдельный предпросмотр Главной, плеера и очереди ПК
- [dc2bec1a](https://github.com/folzy1092/Sonar/commit/dc2bec1ac621241b6a2e0bbe59dd7a17d69630b5) Дизайн: включать крупный шрифт и плотную сетку на iPhone по выбору
- [6905b50d](https://github.com/folzy1092/Sonar/commit/6905b50d98c1a1c01c4e44c80be53e39e802e5ee) Дизайн: крупный шрифт и плотная сетка на Главной, в плеере и очереди Android
- [83d61ac0](https://github.com/folzy1092/Sonar/commit/83d61ac0abbc9620da7661d95476c2f9142532a5) Дизайн: сохранить шкалу и названия на узком экране с крупным шрифтом

## Стенды и интеграция

- [43fa4ea8](https://github.com/folzy1092/Sonar/commit/43fa4ea84dc21e0cd0a809347968c5870c2d8775) Проверять экраны, звук и отдельный тестовый телефон на dev
- [1f798cd1](https://github.com/folzy1092/Sonar/commit/1f798cd1bbd22284f80addaecbb67ad1827d21a6) Пройти меню очереди с дубликатами и вставкой при открытом меню
- [e42d354b](https://github.com/folzy1092/Sonar/commit/e42d354b994235aade773a9a8a71d87a8b119cc4) Проверки экранов: не перекрывать стандартный модуль очереди Python
- [89c7390f](https://github.com/folzy1092/Sonar/commit/89c7390fe7d32a7f3cedad9d6826317f67cca3bd) Android: устанавливать тестовую библиотеку и читать медиасессию на Android 8
- [4e93e620](https://github.com/folzy1092/Sonar/commit/4e93e620c55770cfd722c3b5f684119497e707ec) Студия: проверить в dev переходы и повтор ответа поддержки
- [0c09c568](https://github.com/folzy1092/Sonar/commit/0c09c568a42c8fe79dabcf9b0897180e4313798b) Android QA: повтор двух переходов Blend на трёх длинных записях
- [175e1f68](https://github.com/folzy1092/Sonar/commit/175e1f6870140d0c39e323ff0c65fe22a644840a) ПК: проверить строку синхронизации в шести языках и смену входа при задержке ответа
- [0c31553c](https://github.com/folzy1092/Sonar/commit/0c31553ce2c722d2d96ea4881e51151450440c80) Студия: проверить обмен и точную перемотку в браузере на dev
- [38df3f02](https://github.com/folzy1092/Sonar/commit/38df3f02f93e7ba1916374ceb373a1ed1907d2ff) Студия: проверить сеанс на шести языках, узкое окно и клавиатуру
- [456fe8a5](https://github.com/folzy1092/Sonar/commit/456fe8a5904c1249674ff962b50c956a6d4d2041) ПК. Проверить пять причин оценки в меню сведения и откат на стенде
- [9bc3fd9e](https://github.com/folzy1092/Sonar/commit/9bc3fd9ef39b172c63f6cc46b7363c7501f03329) Стенды dev: измерять страницу после загрузки стилей и проверять поиск и оценку пары
- [811e12ea](https://github.com/folzy1092/Sonar/commit/811e12eafdf6004064115e70ce649ac0eb4dc2bb) Стенды dev: замерять поиск, прокрутку и обновление обложек на ста тысячах строк

## Журналы

- [b8dcea7e](https://github.com/folzy1092/Sonar/commit/b8dcea7e9def5137f2f770dca7602494189b9197) Студия: зафиксировать исходные сбои, проверочные сценарии и оставшиеся маршруты dev
- [56ee7953](https://github.com/folzy1092/Sonar/commit/56ee7953975822bdab561b1ebd94653a75c37e34) Студия: записать проверки трёх клиентов, базы и автономного сравнения
- [94693311](https://github.com/folzy1092/Sonar/commit/9469331166708689c728d8b527996e6d9a9a8ffb) Зафиксировать проверку очередей, 30 передач и функциональное дерево без нового оформления
- [603d3be3](https://github.com/folzy1092/Sonar/commit/603d3be3ccec7713af8dbf63977d6d80a27021a7) Студия: зафиксировать измерения, проверки трёх клиентов и границы приёмки
- [24a12bb0](https://github.com/folzy1092/Sonar/commit/24a12bb0a508c820c11136f350c626125bea73de) Студия: записать повтор Android, проверки обмена и условия переноса функций
- [29b6df02](https://github.com/folzy1092/Sonar/commit/29b6df02f627d68147ce8507960dc6c36488699b) Студия: записать проверки входа, звука, очередей и правила переноса без оформления
- [5649f193](https://github.com/folzy1092/Sonar/commit/5649f193bf28e173bc801ec2b2b1c84f8d8e5948) Студия: записать проверки ролей, очередей, приватного сеанса и оформления
- [b0439bcf](https://github.com/folzy1092/Sonar/commit/b0439bcf184ca16be46f08f0114e04b4bbfbcafe) Студия: записать повторную проверку без оформления и результаты симулятора
- [f061dd64](https://github.com/folzy1092/Sonar/commit/f061dd644c95d4ed3cbd1a13ffffdba30de36fb9) Студия: записать проверки карт ритма, редактора и прогоны на мобильных клиентах
