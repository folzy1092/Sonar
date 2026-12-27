"""Z05. Воспроизводимый путь в App. С Vite, SONAR_FIXTURE и необязательным SONAR_CHROMIUM
запустить python tests/studio/visual_regression.py OUT --record для новой отдельной папки.
Сравнение: python tests/studio/visual_regression.py NEW --against OUT на том же браузере и ОС.
Проверка не перезаписывает эталон. В NEW остаются фактические снимки для разбора расхождений.
"""
import argparse
import base64
import hashlib
import json
import os
import platform
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("out", type=Path)
mode = parser.add_mutually_exclusive_group(required=True)
mode.add_argument("--record", action="store_true")
mode.add_argument("--against", type=Path)
args = parser.parse_args()
base = os.environ.get("SONAR_FIXTURE", "http://127.0.0.1:5274").rstrip("/")
assert urlsplit(base).hostname == "127.0.0.1"
clock = "2026-12-15T15:05:00+03:00"
errors = []
expected = None
if args.against:
    expected = json.loads((args.against / "visual.json").read_text())
args.out.mkdir(parents=True, exist_ok=False)
frames = {}

with sync_playwright() as driver:
    browser = driver.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"),
                                     args=["--disable-gpu", "--disable-webgl", "--mute-audio", "--force-color-profile=srgb"])
    metadata = dict(browser=browser.version, system=platform.platform(), time=clock)
    if expected and metadata != expected["environment"]:
        raise RuntimeError(f"Другая среда {metadata} / {expected['environment']}")
    for width, height, cool in [(1280, 720, False), (1240, 900, True)]:
        page = browser.new_page(viewport=dict(width=width, height=height), locale="ru-RU",
                                timezone_id="Europe/Moscow", reduced_motion="reduce", device_scale_factor=1)
        page.set_default_timeout(90000)
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base + "/", "data:", "blob:")) else r.abort())
        page.clock.set_fixed_time(clock)
        page.add_init_script("""{
          let seed = 1523
          Math.random = () => ((seed = Math.imul(seed, 1664525) + 1013904223 >>> 0) / 4294967296)
        }""")
        page.goto(base + "/tests/studio/screens.html", wait_until="commit")
        page.wait_for_function("window.studio && window.fixture?.settings.loaded")
        page.evaluate("""cool => {
          if (window.__TAURI_INTERNALS__) throw Error("fixture only")
          studio.setup(cool, cool)
          fixture.settings.set("appearance.font", "Manrope Variable")
          fixture.settings.set("appearance.font_display", "Manrope Variable")
        }""", cool)
        page.add_style_tag(url=base + "/src/theme/fonts.css?direct")
        page.add_style_tag(content="*,*::before,*::after { animation:none!important;transition:none!important;caret-color:transparent!important;scroll-behavior:auto!important }")
        page.wait_for_function('document.querySelectorAll(".page .tile").length > 3')
        page.evaluate("""async () => {
          for (const weight of [400, 600, 800]) {
            const faces = await document.fonts.load(weight+' 16px "Manrope Variable"', 'Сонaр Sonar')
            if (!faces.length || faces.some(f => f.status !== 'loaded')) throw Error('Manrope')
          }
          await document.fonts.ready
        }""")

        def snapshot(view, selector):
            page.mouse.move(2, 2)
            component = page.locator(selector).first
            component.wait_for()
            if view == "player":
                page.locator(".fs .art img.loaded").first.wait_for()
            # Web Animations и декодирование обложек могут пережить монтирование Svelte.
            page.evaluate("""async () => {
              for (const a of document.getAnimations()) {
                if (a.effect?.getTiming().iterations === Infinity) a.pause()
                else a.finish()
              }
              await Promise.all([...document.images].filter(i => i.src && i.complete && i.getBoundingClientRect().width)
                .map(i => i.decode().catch(() => {})))
            }""")
            page.evaluate("""async () => {
              await document.fonts.ready
              await Promise.all([...document.images].filter(img => img.src && img.loading !== 'lazy')
                .map(img => img.decode().catch(() => {})))
              await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))
              if (document.documentElement.scrollWidth > innerWidth) throw Error("overflow")
            }""")
            for kind, target in [("page", page), ("part", component)]:
                name = f"{width}-{view}-{kind}.png"
                # Между загрузкой шрифта и композицией SVG может пройти ещё один кадр.
                # Эталон в отборе кадра не участвует.
                png = target.screenshot(animations="disabled")
                for _ in range(8):
                    previous, png = png, target.screenshot(animations="disabled")
                    if previous == png:
                        break
                else:
                    raise RuntimeError(f"Не стабилизировался кадр {name}")
                (args.out / name).write_bytes(png)
                frames[name] = hashlib.sha256(png).hexdigest()
                print(name, frames[name][:12], flush=True)

        snapshot("home", ".page .hero")
        page.evaluate("studio.queue()")
        snapshot("queue", ".pane .row-slot")
        page.locator(".player-slot").get_by_role("button", name="Vollbild-Player" if cool else "Полноэкранный плеер").click()
        snapshot("player", ".fs .art")
        page.close()
    if expected is not None:
        # Сравниваем пиксели, а не упаковку PNG. Выводим даже допустимые колебания растеризации.
        compare = browser.new_page()
        for name in sorted(frames.keys() | expected["frames"].keys()):
            if name not in frames or name not in expected["frames"]:
                errors.append(name)
                continue
            reference = (args.against / name).read_bytes()
            if hashlib.sha256(reference).hexdigest() != expected["frames"][name]:
                errors.append(f"Изменён эталон {name}")
                continue
            if frames[name] == expected["frames"][name]:
                continue
            urls = ["data:image/png;base64," + base64.b64encode(data).decode()
                    for data in (reference, (args.out / name).read_bytes())]
            diff = compare.evaluate("""async urls => {
              const images = await Promise.all(urls.map(async url => {
                const img = new Image()
                img.src = url
                await img.decode()
                const c = document.createElement('canvas')
                c.width = img.width
                c.height = img.height
                const g = c.getContext('2d')
                g.drawImage(img,0,0)
                return g.getImageData(0,0,c.width,c.height)
              }))
              const [a,b] = images
              if (a.width !== b.width || a.height !== b.height) return {ok:false, size:true}
              let peak=0, total=0, edges=0
              for (let i=0;i<a.data.length;i+=4) {
                let delta=0
                for (let j=i;j<i+4;j++) delta = Math.max(delta,Math.abs(a.data[j]-b.data[j]))
                total += delta
                if (delta>6) edges++
                peak=Math.max(peak,delta)
              }
              const count=a.width*a.height, mean=total/count
              return {peak,edges,mean,ok:peak<=32 && edges<=count/10000 && mean<=0.1}
            }""", urls)
            print(name, diff)
            if not diff["ok"]:
                errors.append(name)
    browser.close()

(args.out / "visual.json").write_text(json.dumps(dict(environment=metadata, frames=frames), indent=2))
if errors:
    raise SystemExit("Расхождения: " + ", ".join(errors))
