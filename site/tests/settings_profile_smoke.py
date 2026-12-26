"""Run after npm run build: SONAR_CHROMIUM=/usr/bin/chromium python tests/settings_profile_smoke.py."""
import mimetypes, os
from pathlib import Path
from urllib.parse import urlparse
from playwright.sync_api import expect, sync_playwright

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()
def test_preview():
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for platform, label, width in [("windows","Windows",1366),("ios","iPhone",375),("android","Android",412)]:
            page = browser.new_page(viewport={"width":width,"height":812}, reduced_motion="reduce", service_workers="block")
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
            page.goto("https://sonar.test/en/settings-share/#"+raw)
            page.wait_for_selector("[data-preview]:visible")
            assert page.locator("[data-platform]").inner_text()==label
            button=page.locator("[data-open]")
            assert button.get_attribute("href")=="sonar://settings/"+raw
            assert page.locator("[data-file]").get_attribute("download")=="Sonar-"+platform+".sonarprefs"
            assert page.locator("[data-file]").get_attribute("href").startswith("data:text/plain;")
            assert page.locator("dl dd").all_inner_texts()==["focus","en"]
            page.locator("[data-cookie-ok]").click()
            if platform == "windows":
                # Смена языка из шапки сохраняет только проверенный короткий пресет во фрагменте URL.
                page.locator("[data-lang-switch] button").press("Enter")
                lang_link = page.locator("[data-lang-link=de]")
                expect(lang_link).to_be_visible()
                assert lang_link.evaluate("link => link.href") == "https://sonar.test/de/settings-share/#" + raw
                lang_link.press("Enter")
                page.wait_for_url("https://sonar.test/de/settings-share/**", wait_until="domcontentloaded")
                assert page.url.endswith("#" + raw), page.url
                page.set_viewport_size({"width": 320, "height": 812})
                page.evaluate("document.fonts.ready")
                expect(page.locator("[data-preview]")).to_be_visible()
                assert page.locator("[data-settings-profile] h1, [data-settings-profile] a").evaluate_all(
                    "nodes => nodes.every(n => n.scrollWidth <= n.clientWidth && n.getBoundingClientRect().right <= innerWidth)")
            else:
                expect(page.get_by_role("heading", level=1)).to_have_text("Short preset")
            file = page.locator("[data-file]")
            expect(file).to_contain_text("V1")
            expect(page.locator("[data-preview]")).to_contain_text("V2")
            with page.expect_download() as download:
                file.press("Enter")
            assert download.value.path().read_bytes() == raw.encode("ascii")
            assert not any(raw in r or r.startswith("sonar:") for r in requests)
            page.wait_for_load_state("networkidle")
            # Helium повторно запрашивает штатный favicon при изменении фрагмента.
            # Разрешены только точные URL значков из head без параметров или фрагмента.
            icons = page.locator('head link[rel="icon"]').evaluate_all("links => links.map(link => link.href)")
            assert all(not urlparse(url).query and not urlparse(url).fragment for url in icons)
            page.context.set_offline(True)
            observed = len(requests)
            page.evaluate("""location.hash = JSON.stringify(["sonarprefs", 2, "windows", [["private_setting", 1]]])""")
            page.wait_for_selector("[data-invalid]:visible")
            assert file.get_attribute("href") is None and file.get_attribute("download") is None
            assert not page.locator("[data-lang-link][href*='#']").count()
            assert set(requests[observed:]).issubset(icons)
            page.evaluate("raw => location.hash = raw", raw)
            page.wait_for_selector("[data-preview]:visible")
            assert button.get_attribute("href") == "sonar://settings/" + raw
            assert set(requests[observed:]).issubset(icons)
            page.evaluate("location.hash='v1.windows.mode=own~unknown=private'")
            page.wait_for_selector("[data-invalid]:visible")
            assert not button.is_visible() and button.get_attribute("href") is None
            assert not page.locator("dl dt").count() and not errors
            page.close()
        browser.close()

if __name__=="__main__":test_preview()
