"""Run after npm run build: SONAR_CHROMIUM=/usr/bin/chromium python tests/settings_profile_smoke.py."""
import mimetypes, os
from pathlib import Path
from urllib.parse import urlparse
from tempfile import TemporaryDirectory
from playwright.sync_api import sync_playwright

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()
def test_preview():
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        variants=[("ios","iPhone",375),("android","Android",412),("windows","Windows",1366)]
        for lang, platform, label, width in [
            *(("en", *variant) for variant in variants),
            *((code,"windows","Windows",320) for code in ("ru","uk","de","es","pl")),
        ]:
            page = browser.new_page(viewport={"width":width,"height":812})
            requests=[];errors=[]
            def serve(route):
                u=urlparse(route.request.url); requests.append(route.request.url)
                if u.hostname!="sonar.test":return route.abort()
                f=(DIST / u.path.lstrip("/")).resolve()
                if f.is_dir():f=f/"index.html"
                if DIST not in f.parents or not f.is_file():return route.fulfill(status=404,body="")
                return route.fulfill(path=f,content_type=mimetypes.guess_type(str(f))[0] or "application/octet-stream")
            page.route("**/*",serve); page.on("pageerror",lambda e: errors.append(str(e)))
            raw=f"v1.{platform}.mode=focus~language=en"
            path = "" if lang=="ru" else "/"+lang
            page.goto("https://sonar.test"+path+"/settings-share/#"+raw)
            page.wait_for_selector("[data-preview]:visible")
            assert page.locator("[data-platform]").inner_text()==label
            button=page.locator("[data-open]")
            assert button.get_attribute("href")=="sonar://settings/"+raw
            assert page.locator("[data-file]").get_attribute("download")=="Sonar-"+platform+".sonarprefs"
            assert page.locator("[data-file]").get_attribute("href").startswith("data:text/plain;")
            assert page.locator("dl dd").all_inner_texts()==["focus","en"]
            assert page.locator('[data-link-scope]').is_visible()
            assert all(link.endswith('#'+raw) for link in page.locator('[data-lang-link]').evaluate_all('xs=>xs.map(a=>a.href)'))
            other = 'de' if lang == 'en' else 'en'
            other_url = page.locator(f'[data-lang-link="{other}"]').get_attribute('href')
            page.goto(other_url)
            page.wait_for_selector('[data-preview]:visible')
            assert page.locator('dl dd').all_inner_texts()==['focus','en']
            assert page.evaluate("document.documentElement.scrollWidth<=innerWidth")
            file=page.locator('[data-file]')
            extra = "pitchLinked=on" if platform=="android" else "lyricsSize=XL~lyricsMode=words~lyricsStyle=blur~animations=off"
            full=f"v1.{platform}.mode=focus~discovery=high~language=en~genre=rap~{extra}"
            page.evaluate("v=>location.hash=v",full)
            page.wait_for_selector("dl dt:nth-last-of-type(5)" if platform=="android" else "dl dt:nth-last-of-type(8)")
            assert button.get_attribute("href")=="sonar://settings/"+full
            with page.expect_download() as result:
                file.press("Enter")
            with TemporaryDirectory() as folder:
                download=result.value
                assert download.suggested_filename=="Sonar-"+platform+".sonarprefs"
                target=Path(folder)/download.suggested_filename
                download.save_as(target)
                assert target.read_bytes()==full.encode('ascii')
            assert not any("v1." in r or r.startswith("sonar:") for r in requests)
            for invalid in [f'v1.{platform}.mode=own~unknown=private', f'v1.{platform}.mode=own~mode=own',
                            'v1.other.mode=own','v1.android.lyricsSize=L','v1.ios.pitchLinked=on','v2.windows.mode=own']:
                page.evaluate("v=>location.hash=v",invalid)
                page.wait_for_selector("[data-invalid]:visible")
                assert not button.is_visible() and button.get_attribute("href") is None
                assert file.get_attribute("href") is None and file.get_attribute("download") is None
                assert not page.locator("dl dt").count() and not errors
                assert not any("#" in link for link in page.locator("[data-lang-link]").evaluate_all("xs=>xs.map(a=>a.href)"))
                page.evaluate("v=>location.hash=v",raw)
                page.wait_for_selector("[data-preview]:visible")
                assert page.locator("dl dd").all_inner_texts()==["focus","en"]
            print(lang, platform, width, 'download, invalid, recovery', flush=True)
            page.close()
        browser.close()

if __name__=="__main__":test_preview()
