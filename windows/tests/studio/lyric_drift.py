"""L02. Реальное меню, тестовые метки позиции без аудио и сети."""
import os
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5392')
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width':1280, 'height':720}, locale='ru-RU', reduced_motion='reduce')
    page.set_default_timeout(10000)
    page.route('**/*', lambda r:r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    errors = []
    page.on('pageerror',lambda e:errors.append(str(e)))
    def load():
        page.goto(base + '/tests/lyrics-menu/smoke.html')
        page.wait_for_function("window.fixture?.settings.loaded")
        page.evaluate("""() => {
          fixture.account.checked = true
          fixture.lyrics.data = {source: 'server', isSynced: true, lines:
            [0,10,40,70].map((time,i) => ({time, text: 'Row ' + i, duration: 5, isBackground:false}))}
          fixture.player.positionMs = 1000
        }""")
        assert page.evaluate("!!fixture.lyrics.driftKey")
        page.get_by_role('button', name='Вид и текст', exact=True).click()

    def press(name):
        page.get_by_role('dialog').get_by_role('button', name=name, exact=True).click()

    def verify(expected):
        actual = page.evaluate("fixture.lyrics.data.lines.map(line=>line.time)")
        assert all(abs(a-b)<1e-6 for a,b in zip(actual,expected, strict=True)),actual
        print(actual)

    load()
    verify([0,10,40,70])
    press('Настроить по двум отметкам')
    press('Предыдущая строка')
    press('Первая отметка')
    press('Следующая строка')
    press('Следующая строка')
    press('Вторая отметка')
    verify([0,10,40,70])
    page.evaluate("fixture.player.positionMs = 72400")
    page.screenshot(path=str(out/'second.png'), animations='disabled')
    press('Вторая отметка')
    verify([1,11.2,41.8,72.4])
    load()
    verify([1,11.2,41.8,72.4])
    press('Вернуть исходное время строк')
    verify([0,10,40,70])
    load()
    verify([0,10,40,70])
    assert not errors, errors
    browser.close()
