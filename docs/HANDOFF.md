# Передача 2026-12-08 (Android A8 — автообновление, каналы, «Сборки» принимают Android) → `main`

- Android A8 ✅ по `docs/ANDROID.md`:
  - сервер: `builds.py` знает платформу `android` (`Sonar.apk`, теги `android-build-N`, номер сборки как у iOS), фид `GET /api/updates/android/{channel}.json` (`api/updates.py`, `.apk` отдаётся как `application/vnd.android.package-archive`), `/api/version` и `releases.py` — по списку платформ; админка «Сборки» — вкладка Android; бот «Версии» показывает Android, только когда он есть; `docs/API.md`, `docs/BOT.md`;
  - CI: `android.yml`, задача `release` (только push в `main`, окружение `default`): подписанный `assembleRelease`, номер сборки = `git rev-list --count HEAD`, `apksigner verify`, релиз `android-build-N` + `android-latest`, ключ удаляется всегда, затем `POST /api/updates/ci`; без ключа — предупреждение и пропуск;
  - ключ подписи: `~/.sonar-android-key/` на Mac владельца (jks + пароль + README), секреты репо `ANDROID_KEYSTORE_B64` / `_PASSWORD` / `ANDROID_KEY_ALIAS` / `ANDROID_KEY_PASSWORD` выставлены 2026-12-08; **потеряешь ключ — обновления поверх не встанут, только переустановка**;
  - клиент: `core/update/` (`UpdateFeed` — модели и выбор канала, `UpdateChecker` — при запуске, раз в 6 ч и при возврате, офлайн молчит, «Позже» запоминает сборку; `ApkInstaller` — скачивание через `.part` в `cacheDir/updates`, проверка размера, PackageInstaller, окно подтверждения при возврате в приложение, 403/404 — один раз перечитать фид; `UpdateInstallReceiver`), `features/update/` (экран обновления, Настройки → Обновления, всплывашка), `REQUEST_INSTALL_PACKAGES`, `versionCode` из `SONAR_BUILD`;
  - отличия от iPhone — 4 строки в `docs/PLATFORMS.md`;
  - проверки: pytest 1589, `testDebugUnitTest` 1890, `assembleDebug assembleRelease`, `node --test` 19 — зелёные; эмулятор: Настройки → Обновления показывают версию и «сервер недоступен» (сервер выключен в обходной сборке).
- Ревью A8: Must нет; Should (окружение и предупреждение CI, объявление в CI, окно установщика из фона, падение на `IllegalArgumentException`, мёртвая кнопка Android в «Версиях») и мелочи — исправлены.

Открыто:
- установка из приложения целиком не проверена: нужен опубликованный в админке Android-билд — первая настоящая проверка после первого релиза `android-build-N`; release-APK подписан другим ключом, чем debug, — поверх debug-сборки на эмуляторе не встанет;
- `isRequired` нигде (и на iPhone) не делает обновление обязательным, а подсказка в админке обещает «без Позже»;
- `rel_admin` показывает «общую ссылку» на `.apk`, даже когда релиза нет; `IOException` из `commit` пишет «Нет связи…»; `freshRelease` тянет и историю; окно установщика может открыться дважды;
- ~30 голых `dp` и `CardRadius` в экранах обновления — к токенам;
- кнопки «Android» на сайте не делал — только после поста владельца; у `Draft.set_template` и пресета поста нет кнопки Android;
- `bot/screens.py` (1061) и `bot/handlers.py` (1431) были за 800 строк и до A8;
- хвосты A3–A7 — без изменений (см. архив).

Следующее — A9 (потом, по решению владельца) или неделя проверки.
