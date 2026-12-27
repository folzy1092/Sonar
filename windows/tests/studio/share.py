"""R08. Только локальная карточка. Сеть и буфер обмена не используются."""
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright, expect

out = Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'))
    p = browser.new_page(reduced_motion='reduce')
    errors = []
    p.on('pageerror', lambda e: errors.append(str(e)))
    p.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:')) else r.abort())
    dialog = p.locator('[role="alertdialog"]:not([inert])')
    for w,h,q in [(320,550,'lang=de&long&style=sonar'),(1280,720,'lang=ru')]:
        p.set_viewport_size({'width':w,'height':h})
        p.goto(base+'/tests/studio/share.html?'+q)
        p.wait_for_function('!!window.audit')
        p.evaluate('audit.open()')
        expect(dialog).to_contain_text('@studio')
        p.evaluate('document.fonts.ready')
        assert dialog.evaluate('e=>e.scrollWidth<=e.clientWidth+1')
        assert p.evaluate("audit.calls.length") == 0
        p.screenshot(path=out/f'preview-{w}.png', animations='disabled')
        dialog.locator('.revoke').click()
        dialog.locator('.danger').click()
        dialog.wait_for(state='hidden')
        assert p.evaluate('audit.calls') == [['delete','abc1234']]
        p.evaluate('audit.open()')
        expect(dialog.locator('.revoke')).to_have_count(0)
        dialog.locator('.yes').click()
        dialog.wait_for(state='hidden')
        calls = p.evaluate('audit.calls')
        assert [c[0] for c in calls] == ['delete','post','copy']
        assert calls[1][1]['publish'] and calls[2][1].endswith('/p/xyz2345')
        p.evaluate('audit.open()')
        dialog.wait_for()
        p.evaluate('audit.leave()')
        dialog.wait_for(state='hidden')
        assert calls == p.evaluate('audit.calls')
    assert not errors, errors
    browser.close()
    print('PASS R08 preview, revoke, new link, owner change')
