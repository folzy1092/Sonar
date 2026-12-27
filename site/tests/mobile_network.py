"""Главная и подборка из локального dist. Холодные запуски без внешних запросов.
Для подборки добавь --playlist. Сравнивай отчёты для двух сборок с одинаковыми параметрами.
SONAR_CHROMIUM=/path/to/Helium python tests/mobile_network.py --dist dist --out /tmp/sonar-mobile
"""
import argparse
import gzip
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import mimetypes
import os
from pathlib import Path
import statistics
import threading
import time
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

PROFILE = dict(offline=False, latency=150, downloadThroughput=200_000, uploadThroughput=93_750,
               connectionType="cellular3g")
API_DELAY_MS = 900
UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/144.0.0.0 Mobile Safari/537.36"


class LocalSite(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        root = self.server.root
        request = urlsplit(self.path).path
        if request == "/api/share/p/1234AbC":
            # Одинаковое время подготовки синтетического снимка, поверх ограничения канала.
            time.sleep(API_DELAY_MS / 1000)
            sample = {"v": 1, "kind": "playlist", "name": "Для прогулки", "total": 6,
                      "tracks": [{"ref": f"sc:{123+i}", "title": name, "artist": "Медленные птицы"}
                                 for i, name in enumerate(["Линия прилива", "Дом у воды", "К утру", "Ноябрь",
                                                           "Город у моря", "Свет в окнах"])]}
            data = json.dumps(sample, ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            return self.wfile.write(data)
        path = (root / request.removesuffix("1234AbC").lstrip("/")).resolve()
        if path.is_dir():
            path = path / "index.html"
        if root not in path.parents or not path.is_file():
            return self.send_error(404)
        data = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", mimetypes.guess_type(str(path))[0] or "application/octet-stream")
        if path.suffix in (".html", ".css", ".js", ".svg"):
            data = gzip.compress(data, compresslevel=6, mtime=0)
            self.send_header("Content-Encoding", "gzip")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            # Браузер может отменить предварительный запрос после разбора HTML.
            pass


OBSERVER = """
window.sample = {shifts: [], lcp: 0}
new PerformanceObserver(list => {
  for (const e of list.getEntries()) {
    if (!e.hadRecentInput) sample.shifts.push({at:e.startTime, value:e.value,
      nodes:e.sources.map(src=>src.node?.className).filter(n=>typeof n==='string')})
  }
}).observe({type:'layout-shift', buffered:true})
new PerformanceObserver(list => {
  for (const e of list.getEntries()) sample.lcp = Math.round(e.startTime)
}).observe({type:'largest-contentful-paint', buffered:true})
"""
READ = """
() => {
  const entries = performance.getEntriesByType('resource')
  const nav = performance.getEntriesByType('navigation')[0]
  const fonts = entries.filter(r => r.name.endsWith('.woff2'))
  const shots = entries.filter(r => r.name.includes('/shots/'))
  const bytes = list => list.reduce((n,r)=>n+r.encodedBodySize,0)
  let start = 0, last = 0, current = 0, cls = 0
  for (const e of sample.shifts) {
    if (e.at - last >= 1000 || e.at - start >= 5000) { current = 0; start = e.at }
    last = e.at
    current += e.value
    cls = Math.max(cls,current)
  }
  return {...sample, cls:+cls.toFixed(5), fcp:Math.round(performance.getEntriesByName('first-contentful-paint')[0].startTime),
    load:Math.round(nav.loadEventEnd), total:bytes([nav,...entries]), fonts:fonts.map(r=>r.name.split('/').pop()),
    fontBytes:bytes(fonts), shots:shots.length, shotBytes:bytes(shots),
    offscreenReady:[...document.querySelectorAll('.shots__stage img')].filter(e=>e.naturalWidth &&
      e.getBoundingClientRect().top >= innerHeight).length,
    shotsHeight:document.querySelector('.shots__stage')?.offsetHeight || 0}
}
"""


def measure(browser, origin, path, out):
    context = browser.new_context(user_agent=UA, viewport={"width": 360, "height": 800},
                                  is_mobile=True, device_scale_factor=2, has_touch=True, service_workers="block")
    try:
        context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin + "/") else r.abort())
        page = context.new_page()
        session = context.new_cdp_session(page)
        session.send("Network.enable")
        session.send("Network.setCacheDisabled", {"cacheDisabled": True})
        session.send("Network.emulateNetworkConditions", PROFILE)
        page.add_init_script(OBSERVER)
        page.goto(origin + path, wait_until="load", timeout=90000)
        if path.endswith("/1234AbC"):
            page.locator("[data-title]").wait_for()
        page.evaluate("document.fonts.ready")
        page.wait_for_timeout(1400)
        stats = page.evaluate(READ)
        if out:
            page.screenshot(path=out / "first.png", animations="disabled")
            if path.endswith("/1234AbC"):
                return stats
            page.locator("[data-cookie-ok]").click()
            page.locator(".shots__stage").scroll_into_view_if_needed()
            page.locator(".shots__stage .pc .win").wait_for()
            # Ждём реальные запросы фоновых обложек без принудительной догрузки.
            deadline = time.monotonic() + 30
            while not page.evaluate("""() => {
              const seen = new Set(performance.getEntriesByType('resource').map(e=>e.name))
              const covers = [...document.querySelectorAll('.shots__stage .mk-cv')]
                .map(e=>getComputedStyle(e).backgroundImage)
                .filter(bg=>bg.startsWith('url(')).map(bg=>bg.slice(5,-2))
              return covers.length>0 && covers.every(url=>seen.has(url))
            }"""):
                if time.monotonic() >= deadline:
                    raise AssertionError("Не загрузились обложки в видимом блоке")
                page.wait_for_timeout(150)
            page.evaluate("Promise.all([...document.querySelectorAll('.shots__stage img')].map(i=>i.decode()))")
            stats["shotsHeightAfterScroll"] = page.locator(".shots__stage").evaluate("e=>e.offsetHeight")
            page.locator(".shots__stage").screenshot(path=out / "shots.png", animations="disabled")
            stats["shotsAfterScroll"] = page.evaluate(READ)["shots"]
        return stats
    finally:
        context.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--dist", type=Path, default=Path(__file__).resolve().parents[1] / "dist")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--playlist", action="store_true")
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--language", choices=("ru", "en", "uk", "es", "de", "pl"), default="ru")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer(("127.0.0.1", 0), LocalSite)
    server.root = args.dist.resolve()
    threading.Thread(target=server.serve_forever, daemon=True).start()
    path = "/" if args.language == "ru" else f"/{args.language}/"
    if args.playlist:
        path += "p/1234AbC"
    samples = []
    try:
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"), args=["--mute-audio"])
            version = browser.version
            for i in range(args.runs):
                sample = measure(browser, f"http://127.0.0.1:{server.server_port}", path, args.out if not i else None)
                samples.append(sample)
                print(json.dumps(sample, ensure_ascii=False), flush=True)
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    median = {key: statistics.median(s[key] for s in samples) for key in
              ("lcp", "fcp", "load", "cls", "total", "fontBytes", "shots", "shotBytes", "offscreenReady")}
    report = {"profile": PROFILE, "version": version, "snapshotDelayMs": API_DELAY_MS if args.playlist else 0,
              "path": path, "language": args.language, "median": median, "samples": samples}
    (args.out / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print("Median", median)
    if args.verify:
        assert median["cls"] <= 0.1
        if not args.playlist:
            assert samples[0]["shotsAfterScroll"] > 0
            assert abs(samples[0]["shotsHeight"] - samples[0]["shotsHeightAfterScroll"]) <= 1
            assert all(s["lcp"] > 0 and s["offscreenReady"] == 0 and not s["shots"] for s in samples)
            if args.language == "ru":
                assert all(not any("latin-ext" in font for font in s["fonts"]) for s in samples)
