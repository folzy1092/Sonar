"""WEB-04. Статический сайт, без внешних запросов, мышь и клавиатура."""
import os
from pathlib import Path
import sys
from playwright.sync_api import sync_playwright
from site_languages import HOST, LANGS, serve

dest = Path(sys.argv[1])
dest.mkdir(parents=True,exist_ok=True)
phase = sys.argv[2]
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"))
    for lang in (LANGS if phase == "check" else ("ru",)):
        for width in ((360,390,768,1280,1440) if phase == "check" else (360,1280)):
            for js in ((True,False) if phase == "check" else (True,)):
                p = browser.new_page(viewport={"width":width,"height":900}, java_script_enabled=js,
                                     reduced_motion="reduce",has_touch=width<=390)
                p.set_default_timeout(10000)
                p.route("**/*",serve)
                errors = []
                p.on("pageerror",lambda e: errors.append(str(e)))
                p.goto(HOST+("/" if lang=="ru" else f"/{lang}/")+"#compare",wait_until="load")
                p.evaluate("document.fonts.ready")
                if js and p.locator("[data-cookie-ok]").is_visible():
                    p.locator("[data-cookie-ok]").click()
                root = p.locator("#compare")
                root.evaluate("el=>el.scrollIntoView({block:'start',behavior:'instant'})")
                if phase != "check":
                    p.screenshot(path=dest/f"{phase}-{width}.png",animations="disabled")
                    p.close()
                    continue
                assert root.is_visible() and p.url.endswith("#compare")
                assert root.locator("thead th:visible").count()==(8 if width>=1280 else 3)
                deezer_logo = root.locator('thead th[data-col="dz"] svg.deezer-logo')
                assert deezer_logo.count() == 1 and deezer_logo.get_attribute('width') == '22'
                assert deezer_logo.get_attribute('aria-hidden') == 'true'
                assert p.locator('.hero .deezer-logo').count() == 0
                def overflow():
                    assert root.evaluate("el=>el.scrollWidth<=innerWidth && el.querySelector('table').clientWidth<=el.clientWidth"),(lang,width)
                    bad=root.evaluate("""el=>[...el.querySelectorAll('td,th,summary,a,label')].filter(n=>n.clientWidth && n.scrollWidth>n.clientWidth+1).map(n=>n.innerText.slice(0,45))""")
                    assert not bad,(lang,width,bad)
                overflow()
                if width<1041:
                    for k in ("sc","ym","yt","sp","am","dz"):
                        button=p.locator("#compare-"+k)
                        if width<500: button.tap()
                        else: button.press("Space")
                        assert button.is_checked() and root.locator(f'thead [data-col="{k}"]').is_visible(),(lang,width,k)
                        if k == 'dz':
                            assert deezer_logo.is_visible(),(lang,width,k)
                    p.locator("#compare-sp").press("Space")
                details=root.locator("summary")
                for i in range(details.count()):
                    details.nth(i).press("Enter")
                assert root.locator(".conditions:visible").count()==details.count()
                overflow()
                assert not errors,errors
                if width<1041:
                    assert not root.locator('.links a:visible:not([data-col=sp])').count()
                for a in root.locator('.links a:visible').all():
                    assert a.get_attribute("href").startswith("https://") and a.inner_text().strip()
                if lang in ("de","ru") and js and width in (360,1280):
                    root.locator("table").evaluate("el=>el.scrollIntoView({block:'start'})")
                    p.screenshot(path=dest/f"details-{lang}-{width}.png",animations="disabled")
                details.nth(0).press("Enter")
                assert not root.locator(".conditions").first.is_visible()
                print(lang,width,js,details.count(),flush=True)
                p.close()
    browser.close()
