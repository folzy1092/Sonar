# Живой прогон Sonar на Android

Цель — запустить штатное приложение с воспроизводимой медиатекой, без аккаунта, сервера и данных владельца. Сценарий подходит для локальных проверок V01, V03, V05, V06, V08 и TRIAL11. Установи Python 3, ImageMagick 7, ffmpeg с ffprobe, Maestro и Android SDK с эмулятором. Нужен отдельный чистый AVD. Команды выполняются от корня репозитория.

## Подготовка

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
(cd android/scripts && node --test)
(cd android && ./gradlew testDebugUnitTest assembleDebug --no-daemon --max-workers=2)
python3 -B -m unittest discover -s android/qa -v
export ANDROID_AVD_HOME="$(mktemp -d)"
export ANDROID_SERIAL=emulator-5582
echo no | avdmanager create avd --name SonarStudioPhone --device pixel_5 --package 'system-images;android-34;google_apis;arm64-v8a'
emulator @SonarStudioPhone -port 5582 -no-snapshot -no-boot-anim -no-window -no-audio -gpu host -cores 2 -memory 2560 -dns-server 127.0.0.1 > "$ANDROID_AVD_HOME/emulator.log" 2>&1 &
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
adb shell wm density 480
adb shell settings put system show_touches 1
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb install -g android/app/build/outputs/apk/debug/app-debug.apk
python3 android/qa/studio_fixture.py "$ANDROID_SERIAL"
adb shell am start -W -n com.folzy.sonar/.SonarActivity
```

Для показа в окне убери `-no-window`. При занятом порте замени и номер эмулятора, и `-port`. Тест работает с debug APK через `run-as`. Перед первой загрузкой Sonar скрипт записывает 48 файлов AAC, шесть обложек, подписанные таймкоды, индекс DownloadStore, плейлист Studio 48, Любимые в формате до миграции на SQLite и настройки офлайна со сведением. Все URL принадлежат домену .invalid. При повторном прогоне нужен чистый тестовый профиль. Скрипт не удаляет существующее состояние.

## Сценарии

1. На Главной проверь 48 локальных треков, открой альбом Alpine и трек Horizon / Alpine. Из мини-плеера открой большой плеер. До запуска Maestro в дереве должны появиться Lyrics, Sound и кнопка скорости.
2. Запусти `maestro --device "$ANDROID_SERIAL" test android/qa/player-quick-sound.yaml`. Для полноценной проверки требуются доступная вкладка Blend и язык EN или RU. На API 37 у выбранной вкладки признак `selected` находится в родительском узле, подпись — в дочернем. В `test_quick_sound.py` есть сокращённое дерево для проверки обеих подписей. Оно не заменяет запуск Maestro.
3. В Медиатеке открой Любимые с начала. Запусти `maestro --device "$ANDROID_SERIAL" test android/qa/playlist-header-scroll.yaml`. Повтори для Studio 48. Зафиксируй заголовок и первую видимую строку до открытия меню, после его закрытия и после сброса поиска.
4. В полном плеере проверь текст, перемотку касанием строки и возврат к обложке. Открой очередь, передвинь третью запись через «Следующим», выбери следующий трек. Проверь текущую строку и позицию через `adb shell dumpsys media_session`.
5. Сверни Sonar, открой уведомление, поставь на паузу, вернись в приложение. После паузы и остановки процесса проверь, что звук не запустился сам. Учитывай разницу между принудительной остановкой и выгрузкой системой.
6. Для каждого сценария используй `adb shell screenrecord --size 720x1560 --time-limit 30 /data/local/tmp/run.mp4` и `adb pull /data/local/tmp/run.mp4`. Команда `adb exec-out screencap -p > screen.png` даёт снимок без изменения размера. Для проверки текста и положения элементов получи `adb exec-out uiautomator dump /dev/tty`. Проверяй состояние после жеста по дереву и на записи.

## Маршрут звука

Трек Horizon в альбоме Orbit содержит тестовые синусы 294 Гц слева и 612 Гц справа, в левом канале короткие импульсы с периодом 0,5 с. Для Horizon / Alpine задай дополнительно `--number 25`. В середине трека при скорости 1× и без EQ или сдвига тона запусти захват виртуального выхода.

```sh
adb emu screenrecord start --size 360x780 --time-limit 8 "$ANDROID_AVD_HOME/out.webm"
sleep 10
python3 android/qa/studio_audio.py "$ANDROID_AVD_HOME/out.webm"
```

Проверка читает исходные каналы записи. Для каждого канала выводятся RMS за центральную секунду, пик всего фрагмента до 20 с и отношение амплитуды ожидаемого тона к тону соседнего канала в дБ. Допуск частоты ±3 Гц. Скрипт возвращает код 1 при амплитуде ≤0,00001 или разделении <12 дБ. Это порог обнаружения сигнала на тестовом стенде. Длительность одновременного молчания обоих каналов измеряется окнами по 100 мс и выводится отдельно. Проверку разделения нельзя переносить на качество перехода, Bluetooth или физический выход. Отсутствие аудиодорожки в MP4 из Android screenrecord ожидаемо.

## Счётчики и состояние медиасессии

Запусти во время воспроизведения. Для проверки фонового режима сверни Sonar, поставь на паузу через системную панель и снова открой приложение. Позиция MediaSession относится к последней публикации состояния. Сравнивай её с интерфейсом, не используй как измерение аудиокадров.

```sh
python3 -B android/qa/studio_watch.py "$ANDROID_SERIAL" --count 12 --interval 5 > session.jsonl
```

Каждая строка — один опрос с реальным временем начала и длительностью самого сбора. Измерения памяти и кадров не атомарны. Данные `gfxinfo` накопительные для текущего процесса, разделяй прогоны с пересозданием приложения. Сохраняются только числовые счётчики, активность и позиция сессий пакета Sonar. Отсутствующее значение обозначается `null`. В симуляторе под нагрузкой обязательно сверяй системные ANR до запуска плеера и отслеживай задержки записи самого эмулятора.
