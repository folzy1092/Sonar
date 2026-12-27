"""Локальный отчёт A08. Пример запуска из ios
python3 scripts/playback_report.py --session iPhone16,1 2118 first.txt --session Simulator 2134 second.txt > report.html
"""
import argparse
from html import escape
import re

from analyze_playback import analyze


HEADER = """<!doctype html>
<html lang="ru">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
<title>Sonar · Проверка звука</title>
<style>
html{color-scheme:light dark;font:100%/1.5 system-ui,sans-serif}
body{margin:2rem auto;max-width:52rem;padding-inline:1rem}
h1,h2{line-height:1.2;margin:1.5em 0 .5em}h2{font-size:1.25rem}
ul{list-style:none;padding:0}
li{padding-block:1rem;border-top:1px solid color-mix(in srgb,currentColor 26%,transparent)}
small{font-size:.95rem;display:block;font-variant-numeric:tabular-nums}
strong{display:block;color:light-dark(#a32308,#ffac86)}
</style>
<main><h1>Проверка звука</h1>
<p>Метка слушателя фиксирует пропажу звука. Уровень после обработки измерен внутри плеера.
Системный микшер, динамик и наушники находятся дальше по тракту.</p>"""

OUTPUTS = {'a2dp': 'Bluetooth A2DP', 'hfp': 'Bluetooth HFP', 'bt_le': 'Bluetooth LE',
           'speaker': 'Динамик', 'receiver': 'Разговорный динамик', 'headphones': 'Наушники',
           'none': 'Без выхода', 'other': 'Другой выход'}
ANSWERS = {'1': 'Затем звук вернулся', '0': 'Звук не вернулся', '-1': 'Результат не указан',
           'different_item': 'Ответ относится к другой записи', 'different_op': 'Ответ относится к другому запуску'}


def session_html(device, build, report):
    # Не принимать в заголовок путь, произвольное имя устройства или строку журнала.
    if not re.fullmatch(r'(?:(?:iPhone|iPad)[0-9]{1,2},[0-9]{1,2}|Simulator|Fixture)', device):
        raise ValueError("Укажи модель, например iPhone16,1, Simulator или Fixture.")
    if not re.fullmatch(r'[0-9]{1,9}|[0-9a-f]{7,40}', build):
        raise ValueError("Укажи номер сборки или SHA.")
    title = {'Simulator': 'Симулятор', 'Fixture': 'Синтетический пример'}.get(device, device)
    output = [f'<section><h2>{escape(title)} · {escape(build)}</h2><ul>']
    for op in report['playback_ops']:
        observed = op.get('observed_output', {})
        reports = observed.get('user_reports', [])
        # У записи без метки показываем только контрольные точки. Не связываем чужую
        # громкость с меткой по ближайшему времени или одинаковому номеру слота.
        points = [(row['snapshot'], row) for row in reports]
        if not points:
            points = [(snapshot, None) for snapshot in observed.get('checkpoints', {}).values()]
        for snap, row in sorted(points, key=lambda pair: pair[0]['elapsedMs']):
            route = OUTPUTS.get(snap.get('route'), 'Выход неизвестен')
            output.append(f'<li><b>{route}</b> · запуск {op["op"]} · +{snap["elapsedMs"]} мс')
            if row:
                output.append('<strong>Тишина подтверждена слушателем. Причина неизвестна.</strong>')
                output.append(ANSWERS.get(row.get('outcome'), 'Нет ответа после метки'))
                if 'post_snapshot' in row:
                    output.append(f'<div>Контроль после метки: +{row["post_snapshot"]["sinceMarkMs"]} мс, без оценки слышимости.</div>')
                    action = row.get('last_action', {})
                    if action.get('kind') == 'seek' and action['atMs'] <= row['post_snapshot']['elapsedMs']:
                        output.append('<div>Перемотка уже запрошена до контроля: это не проверка естественного возврата звука.</div>')
                elif 'post_missed_ms' in row:
                    output.append('<div>Контрольное окно пропущено.</div>')
                seek = row.get('seek', {})
                if 'finished' in seek:
                    result = 'завершен' if seek['finished'] else 'не завершен'
                    output.append(f'<div>Повтор с позиции: {result}, {seek["durationMs"]} мс. Это ответ транспорта, не оценка слуха.</div>')
            else:
                output.append('<div>Нет метки слушателя. Слышимость не проверена.</div>')
            level = f'{snap["outDb"]} дБ' if 'outDb' in snap else 'нет замера'
            age = snap.get('sampleAgeMs', -1)
            when = f' · возраст блока {age} мс' if age >= 0 else ''
            output.append(f'<small>После обработки · {level}{when}</small></li>')
    if len(output) == 1:
        output.append('<li>Нет меток или контрольных точек выхода.</li>')
    output.append('</ul></section>')
    return '\n'.join(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--session', nargs=3, metavar=('MODEL', 'BUILD', 'FILE'), action='append', required=True)
    args = parser.parse_args()
    parts = [HEADER]
    for device, build, path in args.session:
        try:
            with open(path, 'rb') as stream:
                parts.append(session_html(device, build, analyze(stream)))
        except OSError:
            parser.exit(2, 'Не удалось прочитать локальный журнал.\n')
        except ValueError as error:
            parser.exit(2, f'{error}\n')
    print('\n'.join(parts + ['</main></html>']))


if __name__ == '__main__':
    main()
