"""Shared SearchLink and ImportPage, mock native IPC, all external traffic blocked."""
import os
from urllib.parse import urlencode
from playwright.sync_api import sync_playwright,expect
base=os.environ.get("SONAR_FIXTURE","http://127.0.0.1:5328").rstrip("/")
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM","/usr/bin/chromium"),args=["--disable-gpu","--no-proxy-server"])
    page=browser.new_page(locale="en-US",reduced_motion="reduce")
    errors=[]
    page.on("pageerror",lambda e: errors.append(str(e)))
    page.route("https://**",lambda route: route.abort())
    n=0
    for via in ("library","search"):
        for brand,raw,canonical in [
            ("Deezer","https://deezer.com/fr/playlist/2?utm=abc","https://www.deezer.com/playlist/2"),
            ("VK Music","https://m.vk.com/music/track/-1_2","https://vk.com/audio-1_2"),
            ("Apple Music","https://music.apple.com/gb/album/sample/111?i=222&l=en","https://music.apple.com/gb/album/sample/111?i=222")
        ]:
            page.goto(base+"/tests/catalog-access/preview.html?"+urlencode({"via":via,"url":raw}))
            link=page.get_by_role("button",name="Open in "+brand)
            expect(link).to_be_visible(timeout=45000)
            assert page.evaluate("window.calls")==[]
            link.focus(); link.press("Enter")
            assert page.evaluate("window.calls")==[["open",canonical]]
            n+=1
    for via in ("library","search"):
        for raw in ["MUSIC.APPLE.COM/us/album/sample/123?access_token=SYNTHETIC",
                    "https://music.apple.com/us/album/bad title/123",
                    "https://deezer.com/album/123#credential=SYNTHETIC",
                    "https://vk.com/music/playlist/1_2_PRIVATE"]:
            page.goto(base+"/tests/catalog-access/preview.html?"+urlencode({"via":via,"url":raw}))
            expect(page.get_by_text("This isn’t a link to a playlist or album")).to_be_visible(timeout=45000)
            assert page.evaluate("window.calls")==[]
            n+=1
    assert errors==[],errors
    browser.close();print(f"{n} real search/import screen cases: initial state, zero requests on paste, keyboard opener, canonical URL passed or malformed/private link blocked")
