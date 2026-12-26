"""Запускается только на чистом Windows runner после сборки preview, без учётной записи.
Устанавливает текущий NSIS, вызывает гостевой поиск в настоящем Tauri и проверяет плеер
на двух локальных WAV-файлах с синтетическими обложками. Вход и доступ к сборке не меняет.
"""
import base64
from contextlib import contextmanager
import hashlib
from http.client import HTTPConnection, HTTPException
import json
import os
from pathlib import Path
import re
import socket
import subprocess
from tempfile import TemporaryDirectory
import time
from urllib.parse import urlsplit
import wave

from playwright.sync_api import sync_playwright, expect, Error

OUT = Path("installed-check")
report = {"commit": os.getenv("GITHUB_SHA"), "checks": {}, "issues": []}


def issue(message):
    report["issues"].append(message)
    print(f"::warning::{message}")


@contextmanager
def check(page, key):
    # Сбой одного контрола не должен скрыть результат остальных проверок.
    try:
        yield
    except (Error, AssertionError) as exc:
        issue(f"{key}: {str(exc).splitlines()[0][:140] if str(exc) else 'assertion failed'}")
        if not page.is_closed():
            page.screenshot(path=OUT / f"{key}-failed.png")


def runtime_version():
    import winreg
    # Тот же Evergreen Runtime, который при отсутствии загружает и ставит installer.nsi.
    key = r"SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"
    for hive in (winreg.HKEY_LOCAL_MACHINE, winreg.HKEY_CURRENT_USER):
        try:
            with winreg.OpenKey(hive, key, 0, winreg.KEY_READ | winreg.KEY_WOW64_32KEY) as k:
                version = winreg.QueryValueEx(k, "pv")[0]
                if version and version != "0.0.0.0":
                    return version
        except FileNotFoundError:
            pass
    return None


def native_window(app):
    """Независимая диагностика окна при сбое подключения. Сохраняем исходную ошибку."""
    if app.poll() is not None:
        return
    try:
        result = subprocess.check_output(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-File",
             str(Path(__file__).with_name("installed-window.ps1")), "-SonarId", str(app.pid),
             "-OutputDirectory", str(OUT.resolve())], timeout=20, encoding="utf-8")
        report["native_window"] = json.loads(result)
    except (OSError, subprocess.SubprocessError, ValueError) as exc:
        report["native_window"] = {"error": type(exc).__name__}


def attach(pw, port, app):
    deadline = time.monotonic() + 40
    last = "process stopped before connection"
    while time.monotonic() < deadline and app.poll() is None:
        client = HTTPConnection("127.0.0.1", port, timeout=2)
        try:
            client.request("GET", "/json/version")
            response = client.getresponse()
            if response.status != 200:
                raise HTTPException(f"version endpoint returned {response.status}")
            endpoint = urlsplit(json.load(response)["webSocketDebuggerUrl"])
            if endpoint.scheme != "ws" or endpoint.hostname not in ("localhost", "127.0.0.1", "::1") or endpoint.port != port:
                raise RuntimeError("Unexpected WebView2 endpoint")
            report["endpoint_ready"] = True
            # Подключаемся к существующему WebView напрямую. Не меняем настройки загрузок и эмуляции.
            return pw.chromium.connect_over_cdp(f"ws://127.0.0.1:{port}{endpoint.path}",
                                                is_local=True, no_defaults=True, timeout=8000)
        except (OSError, HTTPException, ValueError, KeyError, Error) as exc:
            detail = re.sub(r"ws://\S+", "<loopback>", str(exc)).splitlines()
            last = f"{type(exc).__name__}: {detail[0][:140] if detail else 'no details'}"
        finally:
            client.close()
        time.sleep(.5)
    raise RuntimeError(f"WebView2 connection failed, exit={app.poll()}, {last}")


def connect(pw, port, app):
    browser = attach(pw, port, app)
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        for ctx in browser.contexts:
            for page in ctx.pages:
                if re.fullmatch(r"https?://tauri\.localhost/(index\.html)?", page.url):
                    page.set_default_timeout(8000)
                    page.locator(".stage").wait_for(timeout=15000)
                    page.locator("#splash").wait_for(state="detached")
                    report["webview"] = browser.version
                    return page
        ctx = browser.contexts[0]
        if ctx.pages:
            ctx.pages[0].wait_for_timeout(250)
        else:
            ctx.wait_for_event("page", timeout=12000)
    raise RuntimeError("No main Sonar window")


def invoke(page, cmd, **params):
    return page.evaluate("([cmd,args]) => window.__TAURI_INTERNALS__.invoke(cmd, args)", [cmd, params])


def clips(page):
    # Две формы запроса, используемые автоматическим и ручным поиском. Встраивание проверяется отдельно.
    for key, title, artists in [("current", "BOO!", ["OBLADAET"]), ("manual", "OBLADAET BOO!", [])]:
        try:
            items = invoke(page, "clip_search", title=title, artists=artists, durationMs=170000 if artists else None)["items"]
            ids = [i["id"] for i in items if i.get("source") == "youtube-music"]
            report["checks"][key] = {"count": len(items), "guest_video_ids": ids}
            if "sFG_1BkjmTw" not in ids:
                issue(f"{key}: BOO! reference video missing from guest results")
        except Error as e:
            issue(f"{key}: guest clip_search failed ({str(e).splitlines()[0][:100]})")


def fixture(page, folder, title, color):
    path = folder / title
    path.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path / f"Test - {title}.wav"), "wb") as wav:
        wav.setparams((1, 2, 8000, 0, "NONE", ""))
        wav.writeframes(bytes(90 * 2 * 8000))
    png = page.evaluate("""color => {
        const c = document.createElement('canvas')
        c.width = c.height = 512
        const g = c.getContext('2d')
        g.fillStyle = color
        g.fillRect(0, 0, 512, 512)
        g.font = 'bold 84px Arial'
        g.fillStyle = '#ffce00'
        g.fillText('FILES', 140, 290)
        return c.toDataURL().split(',')[1]
    }""", color)
    (path / "cover.png").write_bytes(base64.b64decode(png))


def heart(page, key, selector, filled=False):
    # У «Классики» fill и stroke переопределяются на path, смотреть только на svg недостаточно.
    path = page.locator(selector + " svg.i-heart.classic-icon path").first
    expect(path).to_be_visible()
    style = path.evaluate("""p => {
        const s = getComputedStyle(p), b = p.closest('button')
        return {stroke:s.stroke, width:parseFloat(s.strokeWidth), fill:s.fill,
                hover:b.matches(':hover'), focus:b.matches(':focus-visible')}
    }""")
    report["checks"][key] = style
    page.screenshot(path=OUT / f"{key}.png")
    if (key.endswith("-focus") and not style["focus"]) or style["hover"] != key.endswith("-hover"):
        issue(f"{key}: unexpected hover or keyboard focus state")
    if filled != (style["fill"] != "none") or not filled and (style["stroke"] == "none" or style["width"] <= 0):
        issue(f"{key}: wrong heart state")


def menus(page):
    for name, selector in [("speed", ".speed"), ("blend", ".blend"), ("lyrics", "button:has(.i-lyrics)")]:
        menu = page.locator(f'[data-local-menu="{name}"]')
        with check(page, name):
            page.mouse.move(120, 120)
            page.locator(".fs " + selector).first.click()
            expect(menu).to_be_visible()
            page.wait_for_timeout(400)
            report["checks"][name] = menu.evaluate("""m => {
                const s = getComputedStyle(m)
                return {background:s.backgroundColor, border:s.borderColor,
                        ...Object.fromEntries(['--bg','--surface-1','--accent','--tint','--hover','--plate','--press']
                        .map(k => [k, s.getPropertyValue(k)]))}
            }""")
            page.screenshot(path=OUT / f"{name}.png")
        if menu.is_visible():
            page.keyboard.press("Escape")
            with check(page, f"{name}-escape"):
                expect(menu).not_to_be_visible(timeout=1500)
            if menu.is_visible():
                page.locator(".fs " + selector).first.click()
                expect(menu).not_to_be_visible()


def local_player(page, folder):
    invoke(page, "set_setting", key="general.offline", value=True)
    assert invoke(page, "offline_state")
    with check(page, "offline"):
        try:
            invoke(page, "clip_search", title="BOO!", artists=["OBLADAET"], durationMs=170000)
            issue("clip_search accepted a request offline")
        except Error as e:
            if "офлайн" not in str(e):
                raise
            report["checks"]["offline"] = "blocked"
    covers = {"Dark": "#242424", "Light": "#ededed"}
    for title, color in covers.items():
        fixture(page, folder, title, color)
    invoke(page, "set_setting", key="storage.music_folders", value=[str(folder)])
    invoke(page, "local_rescan")
    assert len(invoke(page, "local_tracks")) == 2
    for title in covers:
        with check(page, title):
            inspect_track(page, title)
        if page.locator(".fs").is_visible():
            page.keyboard.press("Escape")


def inspect_track(page, title):
    page.locator('button[data-onboard-tip="library"]').click()
    page.get_by_role("button", name=re.compile("^(Все файлы|All files)$")).click()
    page.locator("#tracks .title").filter(has_text=title).click()
    expect(page.locator("footer.mini .title").first).to_have_text(title)
    page.mouse.move(20, 20)
    with check(page, f"{title}-mini"):
        heart(page, f"{title}-mini", "footer.mini .left")
    page.locator('button[data-onboard-tip="player"]').click()
    with check(page, f"{title}-cover"):
        expect(page.locator(".open-full img.loaded")).to_be_visible()
    page.mouse.move(20, 20)
    page.wait_for_timeout(700)
    with check(page, f"{title}-outline"):
        heart(page, f"{title}-outline", ".on-cover")
    with check(page, f"{title}-focus"):
        page.locator(".open-full").focus()
        page.keyboard.press("Tab")
        heart(page, f"{title}-focus", ".on-cover")
    with check(page, f"{title}-hover"):
        page.locator(".on-cover").hover()
        heart(page, f"{title}-hover", ".on-cover")
    with check(page, f"{title}-filled"):
        page.locator(".on-cover").click()
        page.mouse.move(20, 20)
        page.wait_for_timeout(600)
        heart(page, f"{title}-filled", ".on-cover", True)
    with check(page, f"{title}-controls"):
        heart(page, f"{title}-controls", ".side .icon-btn", True)
    page.locator(".open-full").click()
    expect(page.locator(".fs")).to_be_visible()
    if title == "Dark":
        menus(page)
    page.keyboard.press("Escape")
    expect(page.locator(".fs")).not_to_be_visible()
    page.mouse.move(20, 20)
    with check(page, f"{title}-returned"):
        heart(page, f"{title}-returned", ".on-cover", True)


def run():
    if os.name != "nt" or os.getenv("RUNNER_ENVIRONMENT") != "github-hosted":
        raise SystemExit("Requires a fresh GitHub-hosted Windows runner")
    OUT.mkdir()
    installer, = Path("src-tauri/target/release/bundle/nsis").glob("*-setup.exe")
    report["installer"] = installer.name
    report["sha256"] = hashlib.sha256(installer.read_bytes()).hexdigest()
    with TemporaryDirectory(ignore_cleanup_errors=True) as tmp, sync_playwright() as pw:
        root = Path(tmp)
        target = root / "Sonar"
        report["runtime_before"] = runtime_version()
        print("Evergreen before NSIS:", report["runtime_before"] or "installing via NSIS", flush=True)
        subprocess.run([installer, "/S", "/NS", f"/D={target}"], check=True, timeout=150)
        report["runtime_after"] = runtime_version()
        if not report["runtime_after"]:
            raise RuntimeError("Evergreen WebView2 Runtime missing after NSIS installation")
        exe = target / "sonar.exe"  # имя пакета в src-tauri/Cargo.toml
        if not exe.is_file():
            raise RuntimeError("NSIS did not install sonar.exe in /D")
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        env = dict(os.environ, WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS=f"--remote-debugging-address=127.0.0.1 --remote-debugging-port={port}",
                   WEBVIEW2_USER_DATA_FOLDER=str(root / "WebView2"))
        app = subprocess.Popen([exe], env=env)
        try:
            try:
                page = connect(pw, port, app)
            except Exception:
                native_window(app)
                raise
            try:
                clips(page)
                local_player(page, root / "Music")
            except Exception:
                page.screenshot(path=OUT / "stopped.png")
                raise
        finally:
            report["profile_created"] = (root / "WebView2").is_dir()
            if app.poll() is None:
                if "webview" not in report:
                    # Диагностика модального системного окна именно установленного Sonar.
                    try:
                        title = subprocess.check_output(
                            ["pwsh", "-NoProfile", "-Command", f"(Get-Process -Id {app.pid}).MainWindowTitle"],
                            timeout=8, encoding="utf8", errors="replace")
                        report["startup_window"] = title.strip()[:100]
                    except (OSError, subprocess.SubprocessError):
                        report["startup_window"] = "unavailable"
                app.terminate()
                app.wait(timeout=10)


if __name__ == "__main__":
    try:
        run()
    except Exception as error:
        issue(f"Stopped: {type(error).__name__} ({str(error)[:180]})")
        raise
    finally:
        if OUT.is_dir():
            result = json.dumps(report, indent=2, ensure_ascii=False)
            print(result)
            (OUT / "results.json").write_text(result, encoding="utf-8")
    if report["issues"]:
        raise SystemExit(1)
