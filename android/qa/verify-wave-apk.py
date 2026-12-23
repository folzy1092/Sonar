"""Проверить собранный debug APK через Android SDK: apksigner и apkanalyzer должны быть в PATH."""

import argparse
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

PACKAGE = 'com.folzy.sonar.wavepreview'
A = '{http://schemas.android.com/apk/res/android}'


def check_manifest(manifest: ET.Element) -> None:
    def check(ok: bool, message: str) -> None:
        if not ok:
            raise ValueError(message)

    check(manifest.get('package') == PACKAGE, 'Неверный applicationId: не ставь поверх основного Sonar')
    app = manifest.find('application')
    check(app is not None, 'Отсутствует application')
    check(app.get(A + 'debuggable') == 'true', 'Ожидался debug APK')
    check(app.get(A + 'label') == 'Sonar Wave', 'Имя приложения не отличает эксперимент от Sonar')
    launchers = [alias for alias in app.findall('activity-alias') if any(
        f.find("category[@" + A + "name='android.intent.category.LAUNCHER']") is not None
        and f.find("action[@" + A + "name='android.intent.action.MAIN']") is not None
        for f in alias.findall('intent-filter'))]
    check(sum(alias.get(A + 'enabled', 'true') == 'true' for alias in launchers) == 1,
          'Ожидался ровно один включённый значок')
    check(all(alias.get(A + 'label') == 'Sonar Wave' for alias in launchers), 'Не все значки помечены Sonar Wave')
    check(not any(f.find("category[@" + A + "name='android.intent.category.BROWSABLE']") is not None
                  for e in (*app.findall('activity'), *app.findall('activity-alias')) for f in e.findall('intent-filter')),
          'Тестовый APK перехватывает внешние ссылки')
    for provider in app.findall('provider'):
        # В том числе androidx.startup / WorkManager из зависимостей, уже ПОСЛЕ manifest merge.
        authorities = (provider.get(A + 'authorities') or '').split(';')
        check(all(value.startswith(PACKAGE + '.') and len(value) > len(PACKAGE) + 1 for value in authorities),
              'Provider authority не изолирована: ' + ';'.join(authorities))


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('apk', type=Path)
    apk = p.parse_args().apk.resolve(strict=True)
    subprocess.run(['apksigner', 'verify', str(apk)], check=True)
    manifest = subprocess.check_output(['apkanalyzer', 'manifest', 'print', str(apk)])
    check_manifest(ET.fromstring(manifest))
    print(f'{PACKAGE}: подпись действительна, debug/launcher/ссылки/provider authorities проверены')


if __name__ == '__main__':
    main()
