"""Actual Windows shell: after removing the redundant Community link, profile settings are still one menu away."""
import os
from playwright.sync_api import sync_playwright, expect

origin = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
assert origin.startswith('http://127.0.0.1:')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--no-sandbox','--disable-dev-shm-usage'])
    for style in ('titlebar', 'sonar'):
        p = browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
        p.route('**/*',lambda r:r.continue_() if r.request.url.startswith((origin+'/', 'data:', 'blob:')) else r.abort())
        p.goto(origin+'/tests/full-player-polish/smoke.html',wait_until='commit')
        p.wait_for_function('!!window.fixture')
        p.evaluate("""async(style)=>{
          fixture.setup('dark')
          const {settings}=await import('/src/lib/settings.svelte.ts')
          const {account}=await import('/src/lib/account.svelte.ts')
          settings.set('general.language','ru')
          settings.set('tabs.style',style)
          account.signedIn=true;account.user={id:'fixture',username:'owner',display_name:'Owner'}
          const {router}=await import('/src/app/router.svelte.ts')
          router.go('community')
        }""",style)
        expect(p.get_by_role('heading',name='Сообщество',exact=True)).to_be_visible()
        expect(p.get_by_role('button',name='Мой профиль',exact=True)).to_have_count(0)
        gear=p.get_by_role('button',name='Настройки',exact=True).filter(visible=True).first
        gear.click()
        profile=p.locator('.panel.open').get_by_role('button',name='Профиль',exact=True)
        profile.focus()
        profile.press('Enter')
        expect(p.locator('.panel.open h1.title')).to_have_text('Профиль')
        print(style, 'Сообщество → Настройки → Профиль: OK', flush=True)
        p.close()
    browser.close()
