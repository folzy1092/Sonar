"""Запускается только на чистом Windows runner после сборки preview, без учётной записи.
Устанавливает текущий NSIS, вызывает гостевой поиск в настоящем Tauri и проверяет плеер
на двух локальных WAV-файлах с синтетическими обложками. Вход и доступ к сборке не меняет.
"""
import base64
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import socket
from http.client import HTTPConnection, HTTPException
from tempfile import TemporaryDirectory
import time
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


def active_endpoint(profile):
    # Номер выбирает сам WebView2. При фиксированном свободном порте между bind и
    # запуском оставалась гонка. Читаем только файл созданного этим прогоном профиля.
    for marker in (profile / "EBWebView" / "DevToolsActivePort", profile / "DevToolsActivePort"):
        try:
            lines = marker.read_text(encoding="ascii").splitlines()
            if len(lines) < 2 or not lines[0].isdecimal():
                continue
            port = int(lines[0])
            if 0 < port < 65536 and re.fullmatch(r"/devtools/browser/[a-fA-F0-9-]{32,36}", lines[1]):
                return port, lines[1]
        except (OSError, UnicodeError, ValueError):
            continue
    return None


def attach(pw, profile, app):
    deadline = time.monotonic() + 55
    last = "DevToolsActivePort missing"
    while time.monotonic() < deadline and app.poll() is None:
        endpoint = active_endpoint(profile)
        if not endpoint:
            time.sleep(.3)
            continue
        report["endpoint_ready"] = True
        port, path = endpoint
        for host in ("127.0.0.1", "[::1]"):
            try:
                browser = pw.chromium.connect_over_cdp(f"ws://{host}:{port}{path}",
                                                        is_local=True, no_defaults=True, timeout=8000)
                report["loopback"] = host
                return browser
            except Error as exc:
                detail = re.sub(r"ws://\S+", "<loopback>", str(exc)).splitlines()
                last = f"{type(exc).__name__}: {detail[0][:140] if detail else 'no details'}"
        time.sleep(.5)
    raise RuntimeError(f"WebView2 connection failed, exit={app.poll()}, {last}")


def matching_driver(bundled, runtime, root):
    if not re.fullmatch(r"\d{1,4}(?:\.\d{1,6}){3}", runtime):
        raise RuntimeError("Unknown WebView2 version")

    def matches(path):
        line = subprocess.check_output([path, "--version"], timeout=10, text=True)
        return runtime in line.split()

    if bundled and bundled.is_file() and matches(bundled):
        report["driver_source"] = "runner"
        return bundled
    # Образ runner может обновить Edge раньше, чем Evergreen. Драйвер нужен
    # только тесту на одноразовой машине, в комплект Sonar он не попадает.
    url = f"https://msedgedriver.microsoft.com/{runtime}/edgedriver_win64.zip"
    import shutil
    import zipfile
    from urllib.request import urlopen
    archive = root / "driver.zip"
    with urlopen(url, timeout=30) as response, archive.open("xb") as out:
        shutil.copyfileobj(response, out)
    binary = root / "msedgedriver.exe"
    with zipfile.ZipFile(archive) as package, package.open(binary.name) as data, binary.open("xb") as out:
        shutil.copyfileobj(data, out)
    subprocess.run(["pwsh", "-NoProfile", "-NonInteractive", "-Command", r"""
        $s = Get-AuthenticodeSignature -LiteralPath $env:SONAR_SMOKE_DRIVER
        if ($s.Status -ne 'Valid' -or $s.SignerCertificate.Subject -notmatch '(^|, )O=Microsoft Corporation(,|$)') {
            exit 1
        }
    """], env=dict(os.environ, SONAR_SMOKE_DRIVER=str(binary)), check=True, timeout=30)
    if not matches(binary):
        raise RuntimeError("WebView2 and downloaded driver differ")
    report["driver_source"] = "runtime"
    return binary


def driver_request(port, method, path, data=None, timeout=5):
    client = HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        body = json.dumps(data).encode() if data is not None else None
        client.request(method, path, body, {"Content-Type": "application/json"})
        response = client.getresponse()
        result = json.load(response)["value"]
        if response.status != 200:
            raise RuntimeError(f"EdgeDriver {response.status}: {result.get('message', '')[:200]}")
        return result
    finally:
        client.close()


def driver_environment(root, source):
    # Драйвер должен сам выбрать каталог внутри временного корня. Если
    # приложению задать другой каталог, драйвер ждёт маркер в пустой папке.
    env = dict(source, TEMP=str(root), TMP=str(root))
    env.pop("WEBVIEW2_USER_DATA_FOLDER", None)
    env.pop("WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS", None)
    return env


def watch_installed_window(exe):
    # В отчёте только флаги состояния конкретного установленного EXE.
    # Не читаем заголовки пользовательских окон, аргументы или каталоги профиля.
    return subprocess.Popen(["pwsh", "-NoProfile", "-NonInteractive", "-Command", r"""
        $end = [DateTime]::UtcNow.AddSeconds(85)
        $seen = @{}
        do {
            foreach ($p in @(Get-Process -Name sonar -ErrorAction SilentlyContinue)) {
                if ($p.Path -ne $env:SONAR_CHECK_EXE) { continue }
                $seen['process'] = $true
                if ($p.MainWindowHandle -ne 0) {
                    $seen['window'] = $true
                    if ($p.Responding) { $seen['responsive'] = $true }
                }
                $child = Get-CimInstance -ClassName Win32_Process -Filter ("Name='msedgewebview2.exe' AND ParentProcessId=" + $p.Id) -Property ProcessId -ErrorAction SilentlyContinue
                if ($child) { $seen['runtime'] = $true }
            }
            if ($seen.responsive -and $seen.runtime) { break }
            Start-Sleep -Milliseconds 500
        } while ([DateTime]::UtcNow -lt $end)
        $seen | ConvertTo-Json -Compress
    """], env=dict(os.environ, SONAR_CHECK_EXE=str(exe)), stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL, text=True, encoding="utf8")


def driver_address(caps):
    address = caps.get("ms:edgeOptions", {}).get("debuggerAddress", "")
    match = re.fullmatch(r"(127\.0\.0\.1|localhost|\[::1\]):(\d{1,5})", address)
    if not match or not 0 < int(match[2]) <= 65535:
        raise RuntimeError("EdgeDriver did not provide a local WebView2 address")
    return "http://" + address


@contextmanager
def driven_webview(pw, driver, exe, profile):
    # Launch, а не attach. EdgeDriver сам создаёт процесс и ждёт готовности
    # WebView2. После старта к тому же окну подключаем существующие сценарии.
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    report["driver"] = subprocess.check_output([driver, "--version"], timeout=10, text=True).strip()[:100]
    profile.mkdir()
    env = driver_environment(profile, os.environ)
    proc = subprocess.Popen([driver, f"--port={port}"], env=env, stdout=subprocess.DEVNULL)
    sid = None
    try:
        for _ in range(80):
            if proc.poll() is not None:
                raise RuntimeError("EdgeDriver exited before startup")
            try:
                if driver_request(port, "GET", "/status", timeout=1).get("ready"):
                    break
            except (OSError, HTTPException):
                pass
            time.sleep(.25)
        else:
            raise RuntimeError("EdgeDriver did not become ready")
        caps = {"browserName": "webview2", "ms:edgeOptions": {"binary": str(exe)}}
        watcher = watch_installed_window(exe)
        try:
            session = driver_request(port, "POST", "/session", {"capabilities": {"alwaysMatch": caps}}, timeout=90)
        finally:
            try:
                flags = json.loads(watcher.communicate(timeout=4)[0])
                report["startup"] = {key: flags.get(key) is True for key in ("process", "window", "responsive", "runtime")}
            except (ValueError, AttributeError, subprocess.TimeoutExpired):
                if watcher.poll() is None:
                    watcher.kill()
                watcher.communicate()
                report["startup"] = "incomplete"
        sid = session["sessionId"]
        report["driver_started"] = True
        address = driver_address(session["capabilities"])
        browser = pw.chromium.connect_over_cdp(address, is_local=True, no_defaults=True, timeout=12000)
        yield browser
    finally:
        if sid:
            try:
                driver_request(port, "DELETE", f"/session/{sid}", timeout=15)
            except (OSError, HTTPException, RuntimeError):
                issue("EdgeDriver session cleanup failed")
        if proc.poll() is None:
            proc.terminate()
            proc.wait(timeout=10)


def connect(browser):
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


def legacy_queue(page):
    """Первый запуск со старой очередью. Снимок очищаем до первого воспроизведения."""
    tracks = {track["title"]: track for track in invoke(page, "local_tracks")}
    a, c = tracks["Dark"], tracks["Light"]
    absent = dict(a, ref="sc:851000123", title="Offline gap", url=None, cover_url=None)
    refs = invoke(page, "offline_refs")
    assert a["ref"] in refs and c["ref"] in refs and absent["ref"] not in refs
    invoke(page, "cache_tracks", tracks=[a, absent, c])
    invoke(page, "set_setting", key="general.restore", value="queue")
    invoke(page, "set_setting", key="queue.show", value=True)
    profile = invoke(page, "settings_profile_v2_effective")
    assert profile["available"] and profile["scopeToken"]
    scope = dict(account="local", scopeToken=profile["scopeToken"])
    sequence = [t["ref"] for t in (a, absent, c, a, c)]
    state = dict(device_id=None, ref=a["ref"], context="local", is_playing=False,
                 position_ms=25000, queue=sequence, queue_index=3, shuffle=False,
                 repeat="off", client_ts=int(time.time() * 1000))
    invoke(page, "save_player_state", state=state, durationMs=90000, **scope)
    saved = invoke(page, "load_player_state", **scope)
    assert [t["ref"] for t in saved["tracks"]] == sequence
    invoke(page, "player_snapshot_clear", **scope)
    page.evaluate("localStorage.removeItem('sonar.snapshot.legacyDone')")
    page.reload(wait_until="domcontentloaded")
    page.locator(".stage").wait_for(timeout=20000)
    page.locator("#splash").wait_for(state="detached")
    expect(page.locator("footer.mini .title").first).to_have_text("Dark", timeout=12000)
    page.locator('button[data-onboard-tip="player"]').click()
    rows = page.locator("[data-queue-scroll] [data-track-row]")
    expect(rows.locator(".title")).to_have_text(["Dark", "Light", "Dark", "Light"])
    expect(page.locator("[data-queue-scroll] [aria-current=true][data-track-row]")).to_have_count(1)
    expect(rows.nth(2)).to_have_attribute("aria-current", "true")
    clock = page.locator(".times span").first
    expect(clock).to_have_text("0:25")
    expect(page.locator(".seek input[type=range]").first).to_have_value("25000")
    page.wait_for_timeout(1200)
    expect(clock).to_have_text("0:25")
    page.screenshot(path=OUT / "WIN-A02.png")
    report["checks"]["WIN-A02"] = {"count": 4, "current": 2, "paused_ms": 25000}
    for index, scenario in [(0, "same"), (1, "changed")]:
        with check(page, "WIN-A01-" + scenario):
            late_clock(page, rows, index, scenario)


def late_clock(page, rows, index, scenario):
    # В момент снятия старого src логическая запись уже сменилась. Посылаем одно
    # опоздавшее событие в слушатели реального элемента до установки нового src.
    page.evaluate("""() => {
      const media = HTMLMediaElement.prototype, remove = media.removeAttribute
      window.oldTick = null
      window.undoTick = () => { delete media.removeAttribute }
      media.removeAttribute = function(name) {
        if (name === 'src' && this instanceof HTMLAudioElement) {
          undoTick()
          Object.defineProperties(this, {
            currentTime:{configurable:true, value:63.5}, readyState:{configurable:true, value:4}
          })
          try { this.dispatchEvent(new Event('timeupdate')) }
          finally { delete this.currentTime; delete this.readyState }
          queueMicrotask(() => {
            const bar=document.querySelector('.seek input[type=range]')
            window.oldTick={time:document.querySelector('.times span')?.textContent,ms:Number(bar?.value)}
          })
        }
        return remove.call(this, name)
      }
    }""")
    try:
        rows.nth(index).press("Enter")
        expect(rows.nth(index)).to_have_attribute("aria-current", "true")
        page.wait_for_function("window.oldTick !== null")
        snapshot = page.evaluate("window.oldTick")
        assert snapshot == {"time": "0:00", "ms": 0}, snapshot
        page.wait_for_function("""() => {
          const bar=document.querySelector('.seek input[type=range]')
          const fill=parseFloat(bar?.style.getPropertyValue('--fill'))
          return bar && Number(bar.value)>=750 && Number(bar.value)<7000 && fill>0 && fill<9
        }""", timeout=12000)
        rows.nth(index).press("Enter")
        page.wait_for_timeout(300)
        bar = page.locator(".seek input[type=range]").first
        paused = int(bar.input_value())
        page.wait_for_timeout(800)
        assert int(bar.input_value()) == paused and 0 < paused < 10000
        report["checks"]["WIN-A01-" + scenario] = dict(snapshot, paused_ms=paused)
    finally:
        page.evaluate("window.undoTick?.()")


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
    dev = os.getenv("GITHUB_REF") == "refs/heads/dev"
    if dev and invoke(page, "liked_refs"):
        raise RuntimeError("Expected a clean guest before checking local hearts")
    covers = {"Dark": "#242424", "Light": "#ededed"}
    for title, color in covers.items():
        fixture(page, folder, title, color)
    invoke(page, "set_setting", key="storage.music_folders", value=[str(folder)])
    invoke(page, "local_rescan")
    assert len(invoke(page, "local_tracks")) == 2
    if dev:
        with check(page, "WIN-A02"):
            legacy_queue(page)
    for title in covers:
        with check(page, title):
            inspect_track(page, title)
            if dev:
                # Сценарий сердечка сам добавил этот WAV. Вернуть исходное
                # состояние через тот же контрол до проверки пустой базы T08.
                expect(page.locator(".side h1[data-fx-title]")).to_have_text(title)
                page.locator(".on-cover.on").click()
                page.wait_for_function("async () => !(await window.__TAURI_INTERNALS__.invoke('liked_refs')).length")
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


def inspect_window(page, root):
    try:
        clips(page)
        local_player(page, root / "Music")
    except Exception:
        page.screenshot(path=OUT / "stopped.png")
        raise


def fresh_guest_database():
    # Только одноразовый системный профиль runner. Подмена TEMP у WebView2 сама
    # по себе не изолирует SQLite в Roaming. Существующую базу не открываем.
    if (os.name != "nt" or os.getenv("GITHUB_ACTIONS") != "true"
            or os.getenv("GITHUB_REF") != "refs/heads/dev"
            or os.getenv("RUNNER_ENVIRONMENT") != "github-hosted"
            or os.getenv("RUNNER_OS") != "Windows"):
        raise RuntimeError("T08 requires a new Windows dev runner")
    db = Path(os.environ["APPDATA"]) / "com.folzy.sonar" / "sonar.db"
    if not db.is_absolute() or any(db.parent.glob("sonar.db*")):
        raise RuntimeError("T08 requires an empty guest profile")
    return db


def require_test_guest(page, db):
    if not db.is_file() or not invoke(page, "offline_state"):
        raise RuntimeError("T08 requires a local offline database")
    account = invoke(page, "account_status")
    scope = invoke(page, "settings_profile_v2_effective")
    if (account["signed_in"] is not False or account["user"] is not None
            or not scope["available"] or not scope["scopeToken"]):
        raise RuntimeError("T08 requires a verified guest")


def synthetic_lists():
    for k in range(100):
        yield f"T08 {k:03}", [
            {"ref": f"sc:t08-{i}", "title": f"T08 {i}", "artist": "T08",
             "artists": [], "duration_ms": 120000, "explicit": False, "available": True}
            for i in range(100 * k, 100 * (k + 1))
        ]


def seed_startup(page, db):
    require_test_guest(page, db)
    if invoke(page, "playlists") or invoke(page, "liked_refs"):
        raise RuntimeError("T08 requires an empty library")
    expected = {}
    for name, tracks in synthetic_lists():
        row = invoke(page, "create_playlist", name=name, tracks=tracks)
        assert row["name"] == name and row["track_count"] == len(tracks)
        expected[row["id"]] = (name, len(tracks))
    assert len(expected) == 100
    return expected


def cover_contrast(page, mode, glass):
    """Измеряем выбранные плеером цвета на обоих краях яркости фона окна."""
    page.wait_for_function("""([light,glass])=>{
      const root=document.documentElement
      return root.classList.contains('light')===light && root.classList.contains('glass')===glass &&
        !root.classList.contains('neutral-cover') && document.querySelector('.open-full img.loaded') &&
        !!root.style.getPropertyValue('--bg')
    }""", arg=[mode == "light", glass])
    values = page.evaluate("""async () => {
      const root=document.documentElement, style=getComputedStyle(root)
      const title=document.querySelector('.side h1[data-fx-title]')
      const artist=document.querySelector('.side .head p.artist')
      const canvas=document.createElement('canvas')
      canvas.width=canvas.height=1
      const g=canvas.getContext('2d',{willReadFrequently:true})
      const rgb=(...layers)=>{
        g.clearRect(0,0,1,1)
        for(const layer of layers){g.fillStyle=layer;g.fillRect(0,0,1,1)}
        return [...g.getImageData(0,0,1,1).data]
      }
      const luminance=color=>{
        const [r,g,b]=color.map(x=>x/255).map(x=>x<=.04045?x/12.92:((x+.055)/1.055)**2.4)
        return .2126*r+.7152*g+.0722*b
      }
      const bg=style.getPropertyValue('--bg')
      const ratio=el=>Math.min(...['black','white'].map(base=>{
        const a=luminance(rgb(base,bg)), b=luminance(rgb(base,bg,getComputedStyle(el).color))
        return (Math.max(a,b)+.05)/(Math.min(a,b)+.05)
      }))
      return {bg:rgb(bg),accent:rgb(style.getPropertyValue('--accent')),title:ratio(title),artist:ratio(artist)}
    }""")
    assert (values["bg"][-1] < 255) == glass, values
    assert values["title"] >= 4.5 and values["artist"] >= 4.5, values
    return values


def installed_palette(page, folder):
    for title, color in [("Amber", "#c54922"), ("Blue", "#1466be")]:
        fixture(page, folder, title, color)
    invoke(page, "local_rescan")
    assert {"Amber", "Blue"} <= {t["title"] for t in invoke(page, "local_tracks")}
    patch = {"appearance.cover_theme": True, "appearance.tint": "full", "appearance.cover_strength": "strong",
             "appearance.animations": False, "appearance.opacity": 80}
    defaults = {**patch, "appearance.animations": True, "appearance.mode": "dark", "appearance.glass": False}
    saved = {key: invoke(page, "get_setting", key=key) for key in defaults}
    try:
        for key, value in patch.items():
            invoke(page, "set_setting", key=key, value=value)
        for mode in ("dark", "light"):
            for glass in (False, True):
                key = f"WIN-A05-{mode}-{'glass' if glass else 'solid'}"
                with check(page, key):
                    invoke(page, "set_setting", key="appearance.mode", value=mode)
                    invoke(page, "set_setting", key="appearance.glass", value=glass)
                    page.reload(wait_until="domcontentloaded")
                    page.locator(".stage").wait_for(timeout=20000)
                    page.locator("#splash").wait_for(state="detached")
                    samples = []
                    for title in ("Amber", "Blue"):
                        page.locator('button[data-onboard-tip="library"]').click()
                        page.get_by_role("button", name=re.compile("^(Все файлы|All files)$")).click()
                        page.locator("#tracks .title").filter(has_text=title).click()
                        page.locator('button[data-onboard-tip="player"]').click()
                        expect(page.locator(".side h1[data-fx-title]")).to_have_text(title)
                        samples.append(cover_contrast(page, mode, glass))
                        page.screenshot(path=OUT / f"{key}-{title}.png")
                    assert samples[0]["accent"] != samples[1]["accent"], samples
                    report["checks"][key] = samples
    finally:
        for key, default in defaults.items():
            invoke(page, "set_setting", key=key, value=default if saved[key] is None else saved[key])


def profile_fields():
    # Сверка с каталогом сборки ловит пропуски, включая будущие дополнения.
    codec = Path(__file__).resolve().parents[1] / "src-tauri" / "src" / "settings_profile_v2_codec.rs"
    catalog = codec.read_text(encoding="utf-8").split("catalog!(", 1)[1].split("\n);", 1)[0]
    keys = re.findall(r'^\s*\(\s*"([a-z0-9_.]+)"\s*,', catalog, re.M)
    assert keys and len(set(keys)) == len(keys)
    return set(keys)


def verified_profile_file(target):
    assert target.is_file() and 0 < target.stat().st_size <= 65536
    raw = target.read_bytes()
    data = json.loads(raw)
    assert len(data) == 4 and data[:3] == ["sonarprefs", 2, "windows"]
    fields = dict(data[3])
    assert len(fields) == len(data[3]) and fields.keys() == profile_fields()
    return raw, fields


def save_profile_dialog(page, process, scope, target, cancel):
    """Только диалог заданного процесса и тестового запуска, без глобальных нажатий клавиш."""
    assert target.is_absolute() and not target.exists()
    title = "Sonar WIN-A09 " + ("cancel" if cancel else "save")
    page.evaluate("""args=>{
        window.testSaveResult=null
        setTimeout(()=>window.__TAURI_INTERNALS__.invoke('save_settings_profile_v2',args)
          .then(name=>{window.testSaveResult={ok:true,name}},()=>{window.testSaveResult={ok:false}}),0)
    }""", dict(scope, title=title, portable=False))
    subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", r"""
        $ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName UIAutomationClient
        Add-Type -AssemblyName UIAutomationTypes
        $root = [Windows.Automation.AutomationElement]::RootElement
        $match = [Windows.Automation.AndCondition]::new(
          [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::ProcessIdProperty,[int]$env:SONAR_PID),
          [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::NameProperty,$env:SONAR_TITLE))
        $until = [DateTime]::UtcNow.AddSeconds(15)
        do {
          Start-Sleep -Milliseconds 100
          $dialog = $root.FindFirst([Windows.Automation.TreeScope]::Children, $match)
        } while (!$dialog -and [DateTime]::UtcNow -lt $until)
        if (!$dialog) {throw "Missing test dialog"}
        function Find-Control([string]$id) {
            $isId = [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::AutomationIdProperty,$id)
            return $dialog.FindFirst([Windows.Automation.TreeScope]::Descendants,$isId)
        }
        $action='2'
        if ($env:SONAR_OUTPUT) {
            $field = Find-Control '1001'
            if (!$field) {throw "Missing file name field"}
            $value = $field.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern)
            $value.SetValue($env:SONAR_OUTPUT)
            if ($value.Current.Value -ne $env:SONAR_OUTPUT) {throw "File name was not accepted"}
            $action='1'
        }
        $button=Find-Control $action
        $button.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
    """], env=dict(os.environ, SONAR_PID=str(process["pid"]), SONAR_TITLE=title,
                  SONAR_OUTPUT="" if cancel else str(target)), timeout=24, check=True)
    page.wait_for_function("window.testSaveResult !== null", timeout=10000)
    result = page.evaluate("window.testSaveResult")
    assert result == {"ok": True, "name": None if cancel else target.name}
    assert target.exists() != cancel


def installed_profile(page, db, exe, root):
    require_test_guest(page, db)
    process = installed_process(exe, "shown")
    effective = lambda: invoke(page, "settings_profile_v2_effective")
    before = effective()
    assert before["available"] and not before["values"]
    scope = {"scopeToken": before["scopeToken"], "languageDefault": "ru"}
    with TemporaryDirectory(dir=root) as temp:
        target = Path(temp).resolve() / "WIN-A09.sonarprefs"
        save_profile_dialog(page, process, scope, target, True)
        assert not list(target.parent.iterdir())
        save_profile_dialog(page, process, scope, target, False)
        raw, fields = verified_profile_file(target)
        # Меняется одна безопасная настройка. Предпросмотр проверяет весь файл,
        # но в списке изменений должна быть только она.
        original = fields["lyrics.size"]
        other = "XL" if original != "XL" else "M"
        invoke(page, "set_setting", key="lyrics.size", value=other)
        try:
            preview = lambda: invoke(page, "preview_settings_profile_v2", bytes=list(raw), **scope)
            review = preview()
            assert [(r["key"], r["before"], r["after"]) for r in review["rows"]] == [("lyrics.size", other, original)]
            invoke(page, "cancel_settings_profile_v2", token=review["token"])
            assert effective() == before and invoke(page, "get_setting", key="lyrics.size") == other
            result = invoke(page, "apply_settings_profile_v2", token=preview()["token"])
            assert dict(result["values"]) == {"lyrics.size": original} and effective() == result
            reset = invoke(page, "preview_reset_settings_profile_v2", **scope)
            invoke(page, "apply_settings_profile_v2", token=reset["token"])
            assert effective() == before and invoke(page, "get_setting", key="lyrics.size") == other
        finally:
            invoke(page, "set_setting", key="lyrics.size", value=original)
        return {"fields": len(fields), "bytes": len(raw), "save_cancel": True, "preview_cancel": True, "reset": True}


def installed_icon(exe):
    """Содержимое ресурса установленного EXE сверяем с ICO этой сборки."""
    source = Path(__file__).resolve().parents[1] / "src-tauri" / "icons" / "icon.ico"
    raw = subprocess.check_output(["pwsh", "-NoProfile", "-NonInteractive", "-Command", r"""
      $ErrorActionPreference="Stop"
      Add-Type -AssemblyName System.Drawing
      Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class SonarWindow {
    [DllImport("user32.dll")] public static extern uint GetDpiForWindow(IntPtr hwnd);
    [DllImport("user32.dll")] public static extern IntPtr SendMessageW(IntPtr hwnd, uint msg, IntPtr w, IntPtr l);
}
'@
      $p = @(Get-Process -Name sonar | Where-Object { $_.Path -eq $env:SONAR_CHECK_EXE })
      if ($p.Count -ne 1 -or $p[0].MainWindowHandle -eq 0) {throw "Missing test window"}
      $hwnd = $p[0].MainWindowHandle
      $exe = [Drawing.Icon]::ExtractAssociatedIcon($env:SONAR_CHECK_EXE)
      $ico = [Drawing.Icon]::new($env:SONAR_CHECK_ICO, $exe.Size)
      function Pixels([Drawing.Icon]$icon) {
          $img = $icon.ToBitmap()
          $stream = [IO.MemoryStream]::new()
          $img.Save($stream,[Drawing.Imaging.ImageFormat]::Png)
          $key = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($stream.ToArray()))
          $img.Dispose()
          $stream.Dispose()
          return $key
      }
      if ((Pixels $exe) -ne (Pixels $ico)) {throw "Different installed icon"}
      $icons = @(0,1 | ForEach-Object {
          $h = [SonarWindow]::SendMessageW($hwnd,0x7f,[IntPtr]$_,[IntPtr]::Zero)
          if ($h -eq [IntPtr]::Zero) {throw "Missing window icon"}
          Pixels ([Drawing.Icon]::FromHandle($h))
      })
      @{size=$exe.Width; icons=$icons; dpi=[SonarWindow]::GetDpiForWindow($hwnd)} | ConvertTo-Json -Compress
    """], env=dict(os.environ, SONAR_CHECK_EXE=str(exe), SONAR_CHECK_ICO=str(source)), timeout=30, text=True)
    return json.loads(raw)


def legacy_icon(page, exe):
    initial = installed_icon(exe)
    assert initial["dpi"] > 0 and len(initial["icons"]) == 2
    try:
        invoke(page, "set_setting", key="appearance.app_icon", value="echo")
        assert installed_icon(exe) == initial
    finally:
        invoke(page, "set_setting", key="appearance.app_icon", value="puff")
    return {"os_dpi": initial["dpi"], "exe_size": initial["size"], "window_icons_unchanged": True}


def installed_process(exe, state):
    # Не записываем путь, содержимое или заголовки окон. Время ОС и
    # performance.timeOrigin отсчитываются от одной эпохи в миллисекундах.
    return json.loads(subprocess.check_output(["pwsh", "-NoProfile", "-NonInteractive", "-Command", r"""
        $end = [DateTime]::UtcNow.AddSeconds(12)
        do {
            $ps = @(Get-Process -Name sonar -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $env:SONAR_CHECK_EXE })
            if ($ps.Count -eq 0 -and $env:SONAR_STATE -eq "closed") { "null"; exit 0 }
            if ($ps.Count -eq 1) {
                $p = $ps[0]
                $state = if ($p.MainWindowHandle -eq 0) { "hidden" } else { "shown" }
                if ($state -eq $env:SONAR_STATE) {
                    @{pid=$p.Id; started=([DateTimeOffset]$p.StartTime).ToUnixTimeMilliseconds()} | ConvertTo-Json -Compress
                    exit 0
                }
            }
            Start-Sleep -Milliseconds 100
        } while ([DateTime]::UtcNow -lt $end)
        exit 1
    """], env=dict(os.environ, SONAR_CHECK_EXE=str(exe), SONAR_STATE=state), timeout=18, text=True))


def startup_times(process, marks):
    boot = marks["origin"] - process["started"]
    interactive = boot + marks["interactive"]
    ready = boot + marks["ready"]
    if not 0 < interactive <= ready:
        raise RuntimeError("Invalid T08 startup timeline")
    return {"process_to_interactive_ms": round(interactive, 1), "process_to_library_ms": round(ready, 1)}


def open_tab(page, name):
    button = page.locator(f'button[data-onboard-tip="{name}"]:visible')
    expect(button).not_to_have_attribute("aria-current", "page")
    start = time.perf_counter()
    button.press("Enter")
    expect(button).to_have_attribute("aria-current", "page")
    return round((time.perf_counter() - start) * 1000, 1)


def measure_startup(page, db, exe, expected):
    page.wait_for_function("performance.getEntriesByName('sonar-library-ready').length === 1")
    marks = page.evaluate("""() => ({
        origin: performance.timeOrigin,
        interactive: performance.getEntriesByName('sonar-interactive')[0].startTime,
        ready: performance.getEntriesByName('sonar-library-ready')[0].startTime
    })""")
    process = installed_process(exe, "shown")
    times = startup_times(process, marks)
    require_test_guest(page, db)
    rows = invoke(page, "playlists")
    assert {p["id"]: (p["name"], p["track_count"]) for p in rows} == expected
    times.update(playlists=len(rows), tracks=sum(p["track_count"] for p in rows))
    times["library_key_response_ms"] = open_tab(page, "library")
    invoke(page, "set_tray_mode", on=True)
    page.locator(".controls button.close:visible").click()
    assert installed_process(exe, "hidden") == process
    # В фоне WebView2 может быть приостановлен. Второй запуск проходит через
    # штатный обработчик single_instance → tray::show_main, как меню «Открыть».
    start = time.perf_counter()
    wake = subprocess.Popen([exe])
    try:
        page.wait_for_function("!document.hidden")
        page.evaluate("new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => done(true))))")
        times["launch_to_tray_return_ms"] = round((time.perf_counter() - start) * 1000, 1)
    finally:
        assert wake.wait(timeout=12) == 0
    assert installed_process(exe, "shown") == process
    assert page.evaluate("performance.timeOrigin") == marks["origin"]
    assert page.evaluate("performance.getEntriesByName('sonar-library-ready').length") == 1
    expect(page.locator('button[data-onboard-tip="library"]:visible')).to_have_attribute("aria-current", "page")
    times["player_key_response_ms"] = open_tab(page, "player")
    invoke(page, "set_tray_mode", on=False)
    return times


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
        profile = root / "WebView2"
        driver = Path(os.environ["EDGEWEBDRIVER"]) / "msedgedriver.exe" if os.getenv("EDGEWEBDRIVER") else None
        if os.getenv("GITHUB_REF") == "refs/heads/dev":
            db = fresh_guest_database()
            driver = matching_driver(driver, report["runtime_after"], root)
            try:
                with driven_webview(pw, driver, exe, profile) as browser:
                    page = connect(browser)
                    inspect_window(page, root)
                    with check(page, "WIN-A04"):
                        report["checks"]["WIN-A04"] = legacy_icon(page, exe)
                    with check(page, "WIN-A05"):
                        installed_palette(page, root / "Music")
                    expected = seed_startup(page, db)
                    invoke(page, "set_tray_mode", on=False)
                    with page.expect_event("close", timeout=12000):
                        page.locator(".controls button.close:visible").click(no_wait_after=True)
                installed_process(exe, "closed")
                report["initial_startup"] = report.get("startup")
                with driven_webview(pw, driver, exe, root / "WebView2-T08") as browser:
                    page = connect(browser)
                    report["checks"]["T08"] = measure_startup(page, db, exe, expected)
                    with check(page, "WIN-A09"):
                        report["checks"]["WIN-A09"] = installed_profile(page, db, exe, root)
            finally:
                report["temporary_files_created"] = profile.is_dir() and any(profile.iterdir())
            return
        env = dict(os.environ, WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS="--remote-debugging-address=127.0.0.1 --remote-debugging-port=0",
                   WEBVIEW2_USER_DATA_FOLDER=str(profile))
        app = subprocess.Popen([exe], env=env)
        try:
            inspect_window(connect(attach(pw, profile, app)), root)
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
