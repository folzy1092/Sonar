"""WEB-05. Эмблема в реальных карточках главной и на обоих экранах оплаты."""
import os
import re
import sys
from pathlib import Path
from playwright.sync_api import sync_playwright
from site_languages import HOST, serve


def check_marks(output):
    output.mkdir(exist_ok=True, parents=True)
    source = (Path(__file__).resolve().parents[2]/'shared/sonar-deep-mark.ts').read_text()
    paths = re.findall(r"'(M[^']+Z)'",source)
    assert len(paths)==2
    with sync_playwright() as pw:
        browser=pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"))
        for width in (320, 1280):
            page=browser.new_page(viewport={'width':width, 'height':900}, reduced_motion='reduce')
            page.route("**/*",serve)
            for slug in ('/', '/pay/'):
                page.goto(HOST+slug)
                page.evaluate('document.fonts.ready')
                if page.locator('[data-cookie-ok]').is_visible():
                    page.locator('[data-cookie-ok]').click()
                marks=page.locator('.pill--deep svg')
                assert marks.count()>=2, (width, slug, marks.count())
                for i,mark in enumerate(marks.all()):
                    assert mark.locator('path').evaluate_all("els=>els.map(x=>x.getAttribute('d'))")==paths
                    if mark.is_visible():
                        mark.scroll_into_view_if_needed()
                        box=mark.bounding_box()
                        assert box and box['height']==box['width']==14,box
                        assert mark.evaluate("""e=>{
                            const box=e.getBoundingClientRect(),p=e.parentElement.getBoundingClientRect()
                            return box.left>=p.left && box.right<=p.right && box.top>=p.top &&
                                box.bottom<=p.bottom && getComputedStyle(e).fill===getComputedStyle(e.parentElement).color
                        }""")
                        mark.locator('..').screenshot(path=output/f'mark-{width}-{len(slug)}-{i}.png',
                                                      animations='disabled')
                print(width,slug,marks.count(),flush=True)
            page.close()
        browser.close()


if __name__=='__main__':
    check_marks(Path(sys.argv[1]))
