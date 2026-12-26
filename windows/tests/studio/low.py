"""Обе деки, полка и раздельные каналы. Только локальные синтетические сигналы."""
import json
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274")
if urlsplit(base).hostname != "127.0.0.1":
    raise ValueError("нужен локальный стенд")
out = Path(sys.argv[1])
out.mkdir(exist_ok=True, parents=True)
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page()
    page.on("pageerror", lambda e: print("pageerror", e))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/", "data:", "blob:")) else r.abort())
    page.goto(base+"/tests/studio/low.html",wait_until="domcontentloaded")
    page.locator("html[data-result]").wait_for(timeout=90000)
    records = page.locator("#report").text_content()
    assert page.locator("html").get_attribute("data-result") == "ok", records[-850:]
    data = [json.loads(s) for s in records.splitlines()]
    assert len(data) == 54
    (out/"levels.json").write_text(json.dumps(data,indent=2))
    flat = {(x['rate'],x['level'],x['sign']):x for x in data if x['effects'] == 'EQ'}
    for item in data:
        if item['effects'] == '5D':
            base_case = flat[item['rate'],item['level'],item['sign']]
            for mode in ['before','after']:
                assert abs(item[mode]['stereo']-base_case[mode]['stereo']) > 0.00001, item
        if item["rate"] == 48000 and item["level"] == 0:
            print(item)
    print("passed",len(data))
    browser.close()
