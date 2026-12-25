"""Render real ServiceCard and Stats settings with controlled, non-network fixtures."""
import os, re
from playwright.sync_api import expect, sync_playwright
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5188')
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM', '/usr/bin/chromium'), args=['--no-sandbox','--disable-gpu','--single-process'])
    p = browser.new_page(viewport={'width': 1280, 'height': 850}, reduced_motion='reduce')
    p.route('https://fixture.invalid/**', lambda route: route.fulfill(status=404) if 'broken' in route.request.url else route.fulfill(content_type='image/svg+xml', body='<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100"><rect width="100" height="100" fill="blue"/></svg>'))
    p.goto(base + '/tests/service-stats/fixture.html')
    p.locator('.svc').first.wait_for()
    p.get_by_role('button',name=re.compile('^Known ')).wait_for()
    expect(p.get_by_role('button',name=re.compile('^Known ')).locator('img')).to_have_count(1)
    expect(p.get_by_role('button',name=re.compile('^Broken ')).locator('.av svg')).to_have_count(1)
    expect(p.get_by_role('button',name=re.compile('^Unknown '))).to_be_disabled()
    for width in (1280, 1340, 1240, 1920, 720):
        p.set_viewport_size({'width':width,'height':920})
        for light, cover in ((False,[72,20,23]), (True,[21,72,155])):
            for surface in ('classic','signal'):
                p.evaluate('(a)=>fixture.theme(...a)',[light,cover,surface,'ru'])
                p.wait_for_timeout(100)
                cards = p.locator('.svc')
                assert cards.count() == 4
                assert cards.evaluate_all('els=>els.every(e=>e.scrollWidth<=e.clientWidth+1)')
                if width >= 1240:
                    heights = cards.evaluate_all('els=>els.map(e=>e.getBoundingClientRect().height)')
                    assert max(heights)-min(heights)<2, heights
                    assert cards.locator('h2').evaluate_all('els=>els.every(e=>e.getBoundingClientRect().height<35)')
    p.set_viewport_size({'width':1280,'height':850})
    p.evaluate("fixture.theme(false,[72,20,23],'classic','ru')")
    p.get_by_role('button',name='Отключить',exact=True).first.click()
    assert p.evaluate("fixture.confirm() !== null")
    p.evaluate("fixture.answer(false)")
    assert p.evaluate("fixture.disconnectCalls()") == 0
    p.get_by_role('button',name='Вручную',exact=True).first.click()
    expect(p.locator('.svc').first.locator('input').first).to_be_visible()
    p.get_by_role('button',name='Вручную',exact=True).first.click()
    p.locator(".svc").first.locator("form").wait_for(state="detached")
    p.wait_for_timeout(300)
    p.screenshot(path='/tmp/sonar-a2-services-after.png', full_page=True)
    # Verify both real Sonar Mix controls against a transparent window surface.
    p.goto(base + '/tests/home-controls/fixture.html', wait_until='commit', timeout=90000)
    p.locator('.hero .listen').wait_for(timeout=90000)
    p.evaluate("seedHome().then(()=>{sampleHome();mockResume()})")
    p.locator('.mix .go').first.wait_for(state='attached')
    for text, ink in (('#f8f8f8','#0a0a0b'),('#181818','#fafafa')):
        p.evaluate("""([text,ink])=>{
            const s=document.documentElement.style;
            s.setProperty('--text',text); s.setProperty('--on-text',ink);
            s.setProperty('--surface-0','transparent');
        }""",[text,ink])
        p.wait_for_timeout(800)
        for selector in ('.hero .listen','.mix .go'):
            alpha = p.locator(selector).first.evaluate("""(el)=>{
                const c=document.createElement('canvas').getContext('2d');
                c.fillStyle=getComputedStyle(el).color; c.fillRect(0,0,1,1);
                return [...c.getImageData(0,0,1,1).data];
            }""")
            assert alpha[3] == 255, (selector,alpha)
            assert all(abs(a-int(ink[i:i+2],16)) <= 1 for a,i in zip(alpha[:3],[1,3,5])), (selector,alpha)
    print('PASS: real services and Stats, 20 layout combinations, avatar error/unknown, cancel disconnect, manual entry, both Mix controls opaque in dark/light')
    browser.close()
