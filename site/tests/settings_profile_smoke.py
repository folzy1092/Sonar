"""Run after npm run build: SONAR_CHROMIUM=/usr/bin/chromium python tests/settings_profile_smoke.py."""
import mimetypes, os
from pathlib import Path
from urllib.parse import urlparse, unquote
from playwright.sync_api import sync_playwright

DIST = (Path(__file__).resolve().parents[1] / "dist").resolve()
def test_preview():
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), headless=True)
        for platform, label, width in [("ios","iPhone",375),("android","Android",412),("windows","Windows",1366)]:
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
            page.goto("https://sonar.test/en/settings-share/#"+raw)
            page.wait_for_selector("[data-preview]:visible")
            assert page.locator("[data-platform]").inner_text()==label
            button=page.locator("[data-open]")
            assert button.get_attribute("href")=="sonar://settings/"+raw
            assert page.locator("[data-file]").get_attribute("download")=="Sonar-"+platform+".sonarprefs"
            assert page.locator("[data-file]").get_attribute("href").startswith("data:text/plain;")
            assert page.locator("dl dd").all_inner_texts()==["focus","en"]
            assert not any(raw in r or r.startswith("sonar:") for r in requests)
            file = page.locator("[data-file]")
            assert unquote(file.get_attribute("href").split(",", 1)[1]) == raw
            before = len(requests)
            for invalid in (
                f"v1.{platform}.mode=focus~mode=own",
                f"v1.{platform}.mode=own~unknown=private",
                f"v2.{platform}.mode=focus",
                f"v1.{platform}." + "a" * 2049,
                "v1.android.lyricsSize=L",
                "v1.ios.pitchLinked=off",
            ):
                page.evaluate("fragment => location.hash = fragment", invalid)
                page.wait_for_selector("[data-invalid]:visible")
                assert not button.is_visible() and button.get_attribute("href") is None
                assert file.get_attribute("href") is None and file.get_attribute("download") is None
                assert not page.locator("dl dt").count() and not errors
                page.evaluate("fragment => location.hash = fragment", raw)
                page.wait_for_selector("[data-preview]:visible")
                assert button.get_attribute("href") == "sonar://settings/" + raw
            assert not any("/api/" in url or "mode=" in url or "private" in url for url in requests[before:])
            page.close()
        browser.close()

if __name__=="__main__":test_preview()
