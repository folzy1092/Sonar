"""Reversible control audit. Local Vite App, synthetic account + stubbed OS; no network or native changes."""
import os
import re
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

BASE = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5199').rstrip('/')
PAGES = {
    'Приватность':'privacy', 'Уведомления':'notifications', 'Общее':'general', 'Аудио':'audio',
    'Интеграции':'apps', 'Клавиши':'hotkeys', 'Пульт':'remote', 'Стиль':'style', 'Вид':'look',
    'Плеер':'view', 'Мини плеер':'mini', 'Оверлей':'overlay', 'Обновления':'update',
}
AUDIT = Path(__file__).resolve().parents[3] / 'docs/SONAR_WINDOWS_UX_AUDIT_2026-12-27.md'
def cases():
    rows = []
    section = AUDIT.read_text().split('## Приложение · 89')[1]
    for name, items in re.findall(r'^- \*\*(.+?)\*\*\. «(.+?)»\.$', section, re.M):
        rows.extend((name, title) for title in items.split('», «'))
    assert len(rows) == len(set(rows)) == 89, len(rows)
    return rows

def seed(p):
    p.route('**/*', lambda r: r.continue_() if r.request.url.startswith(BASE+'/') else r.abort())
    p.goto(BASE+'/tests/full-player-polish/smoke.html', wait_until='commit')
    p.wait_for_function('!!window.fixture', timeout=120000)
    p.evaluate("""async()=>{
      const {api,settings,offline}=fixture
      window.registry=false
      api.autostartEnabled=async()=>window.registry
      api.setAutostart=async on=>{window.registry=on}
      api.setTrayMode=async()=>{};api.offlineBlocked=async()=>0
      api.servicesStatus=async()=>Object.fromEntries(['soundcloud','yandex','youtube','spotify'].map(k=>[k,{connected:true,name:'Тестовый пользователь с длинным именем',premium:false,avatar_url:null}]))
      // A regular browser has no Tauri 'offline-changed' event; acknowledge
      // the actual preference request at that boundary, not on a UI click.
      const persist=api.setSetting
      api.setSetting=async (key,value,...rest)=>{
        await persist(key,value,...rest)
        if(key==='general.offline') offline.apply(value)
      }
      // Старый стенд для сравнения в boundaries.py не экспортировал эти объекты.
      const wave=fixture.wave ?? (await import('/src/player/my-wave.svelte.ts')).wave
      wave.prefetch=async()=>{}
      window.sp=fixture.settingsPanel ?? (await import('/src/pages/settings-section.svelte.ts')).settingsPanel
      window.theme=fixture.theme ?? (await import('/src/theme/theme.svelte.ts')).theme
      await settings.load();fixture.setup('dark');settings.set('general.language','ru');settings.set('tabs.style','titlebar');settings.set('tabs.position','left')
      settings.set('audio.blend',false);settings.set('audio.crossfade',0)
      settings.set('integrations.discord.enabled',true);settings.set('system.autostart',false)
      settings.set('appearance.cover_theme',true);settings.set('appearance.animations',false)
    }""")
    p.locator('.shell [data-onboard-tip~="settings"]').filter(visible=True).first.click(timeout=20000)
    p.locator('.panel.open').wait_for()

def page_button(p, name):
    return p.locator(f'.panel.open nav.side button:is([title="{name}"],[data-tip="{name}"],[aria-label="{name}"])')

def flip(p, title):
    s=p.locator('.panel.open .scroll')
    # Exact title on the control, not a homonymous heading or group.
    row=s.locator('button[role=switch]').filter(has=p.get_by_text(title,exact=True))
    if row.count():
        initial=row.get_attribute('aria-checked')
        row.click()
        expect(row).to_have_attribute('aria-checked','false' if initial=='true' else 'true')
        row.click()
        expect(row).to_have_attribute('aria-checked',initial)
        return
    # Prefer the nearest ancestor of the actual title, avoiding unrelated controls in nested blocks.
    labels=s.get_by_text(title,exact=True)
    label=next((x for x in labels.all() if x.evaluate("e=>e.matches('b,h4,.title') && !!e.closest('.set-row,.block,.row')")),None)
    assert label is not None, title
    row=label.locator('xpath=ancestor::*[contains(concat(" ",normalize-space(@class)," ")," set-row ") or contains(concat(" ",normalize-space(@class)," ")," block ") or contains(concat(" ",normalize-space(@class)," ")," row ")][1]')
    slider=row.locator('input[type=range]')
    if slider.count():
        orig=float(slider.input_value())
        plus=orig < float(slider.get_attribute('max'))
        slider.focus();slider.press('ArrowRight' if plus else 'ArrowLeft')
        assert float(slider.input_value())!=orig, title
        slider.press('ArrowLeft' if plus else 'ArrowRight');assert float(slider.input_value())==orig, title
        return
    btns=row.locator('button:not([disabled])')
    def key(b): return b.get_attribute('aria-label') or b.get_attribute('title') or b.inner_text()
    def selected(b): return b.evaluate("e=>e.matches('.on,[aria-checked=true],[aria-pressed=true]')")
    current=next((b for b in btns.all() if selected(b)),None)
    assert current is not None, (title,row.inner_text()[:250])
    original=key(current)
    other=next(b for b in btns.all() if not selected(b) and key(b)!='')
    alt=key(other)
    other.click()
    assert any(selected(b) and key(b)==alt for b in btns.all()), (title,'unchanged',alt)
    next(b for b in btns.all() if key(b)==original).click()
    assert any(selected(b) and key(b)==original for b in btns.all()), (title,'did not restore',original)

if __name__=='__main__':
    with sync_playwright() as pw:
        browser=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--disable-dev-shm-usage'])
        p=browser.new_page(viewport={'width':1366,'height':768},locale='ru-RU',reduced_motion='reduce')
        p.set_default_timeout(15000);seed(p)
        nav=p.locator('.panel.open nav.side button:is(.me,.item):enabled')
        count=nav.count();assert count==23,count
        for b in nav.all():
            b.click()
            assert b.evaluate("e=>e.classList.contains('on')"), b.get_attribute('title')
        print('nav 23/23',flush=True)
        is_mac=p.evaluate("navigator.platform.startsWith('Mac')")
        passed=0;failures=[];last=None
        for sub,title in cases():
            try:
                if last!=sub:
                    page_button(p,sub).click(); last=sub
                if (sub,title)==('Общее','Сворачивать в трей') and is_mac:
                    title='Скрывать окно при закрытии'
                if (sub,title)==('Плеер','Предпросмотр следующего трека'):
                    # SONAR_120_SIMPLIFY.md. На обоих десктопах настройка удалена.
                    expect(p.locator('.panel.open .scroll').get_by_text(title,exact=True)).to_have_count(0)
                    title='Вид очереди'
                if title=='SoundCloud в качестве Яндекса':
                    more=p.locator('.panel.open [data-more] .head[aria-expanded=false]')
                    if more.count():more.click()
                flip(p,title);passed+=1
                print('ok',sub,title,flush=True)
            except Exception as e:
                failures.append((sub,title,str(e).splitlines()[0][:200]))
                print('FAIL',failures[-1],flush=True)
        browser.close()
        print(f'{passed}/89 reversible control changes and desktop preview absence check; failures: {failures}')
        assert not failures
