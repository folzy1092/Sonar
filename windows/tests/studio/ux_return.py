"""UX-03. Страницы провайдера и возврат из карточки. Сеть за пределами стенда закрыта."""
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


def search(page):
    page.goto(base + "/tests/studio/search.html", wait_until="domcontentloaded")
    field = page.locator("header input").first
    field.wait_for(timeout=45000)
    page.evaluate("""async () => {
        const {api} = await import('/src/lib/api.ts')
        window.pages = []
        api.searchPage = async (q,src,kind,offset) => {
            if (src !== 'sc' || q !== 'onda andar') throw new Error('unexpected request')
            pages.push([kind,offset])
            const items = {tracks:[], artists:[], albums:[], playlists:[]}
            const result = nextCursor => ({items,nextCursor,exhausted:nextCursor===null})
            if (kind !== 'artists' && kind !== 'tracks') return result(null)
            const track = kind === 'tracks'
            const limit = track ? 120 : 35
            const count = track ? 30 : 10
            // Одна пустая порция и повтор последнего курсора.
            if (offset === count) return result(count+1)
            const start = offset ? offset-1 : 0
            const end = Math.min(start + count, limit)
            for (let n=start+1; n<=end; n++) {
                // Более точное совпадение на второй странице не должно сдвинуть первую.
                const name = n === count+1 ? q : q+' '+String(n).padStart(3,'0')
                items[kind].push(track
                    ? {ref:'sc:'+n,title:name,artist:'Автор',artists:[{name:'Автор',ref:'sca:9'}],
                       duration_ms:105000,available:true,explicit:false,album:null,cover_url:null,url:null}
                    : {ref:'sca:'+n,name:n===2?q+' 001':name,avatar_url:null})
            }
            return result(end===limit ? offset : end+Number(offset>0))
        }
    }""")
    page.locator('[role=radio][title="SoundCloud"]').click()
    field.fill("onda andar")
    page.locator('[data-search-key="track:sc:1"]').wait_for()
    for title, kind, prefix, batch, total, index in (
        ("Треки", "tracks", "track:sc:", 30, 120, 87),
        ("Артисты", "artists", "artist:sca:", 10, 35, 24),
    ):
        page.get_by_role("button", name=title, exact=True).click()
        rows = page.locator(f'[data-search-key^="{prefix}"]')
        for n in range(batch, total, batch):
            rows.nth(n-1).wait_for()
            if rows.count() <= n:
                page.get_by_role("button", name="Показать ещё", exact=True).press("Enter")
            rows.nth(n).wait_for()
        rows.nth(total-1).wait_for()
        assert rows.count() == total
        keys = rows.evaluate_all("els=>els.map(e=>e.dataset.searchKey)")
        assert keys == [prefix+str(n) for n in range(1,total+1)], keys[:4]
        assert not page.get_by_role("button", name="Показать ещё", exact=True).count()
        row = rows.nth(index-1)
        row.focus()
        row.evaluate("el=>el.scrollIntoView({block:'center'})")
        state = "({top:document.querySelector('.scroll').scrollTop, calls:pages})"
        before = page.evaluate(state)
        assert before["top"] > 0
        if kind == "tracks":
            row.press("Shift+Enter")
            assert page.evaluate("audit.queue") == ["sc:87"]
            row.get_by_role("link").click()
        else:
            row.press("Enter")
        page.get_by_role("button", name="Назад").click()
        page.locator(f'[data-search-key="{prefix}{index}"]:focus').wait_for()
        assert field.input_value() == "onda andar"
        assert page.locator(".chip.on").inner_text() == title
        assert page.locator('[role=radio][aria-checked=true]').get_attribute("title") == "SoundCloud"
        assert rows.count() == total and not page.evaluate("audit.play")
        after = page.evaluate(state)
        assert after["calls"] == before["calls"] and abs(after["top"]-before["top"]) <= 1, (before, after)
        print(kind, index, "/", total, before["top"], "→", after["top"])
        page.screenshot(path=out/f"return-{kind}.png", animations="disabled")
    calls = page.evaluate("pages")
    assert [n for k,n in calls if k=="tracks"] == [0,30,31,61,91], calls
    assert [n for k,n in calls if k=="artists"] == [0,10,11,21,31], calls


with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
    page = browser.new_page(viewport={"width":1280,"height":720}, reduced_motion="reduce")
    page.set_default_timeout(7000)
    page.set_default_navigation_timeout(45000)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.route("**/*", lambda r: r.continue_() if r.request.url.startswith((base+"/","data:","blob:")) else r.abort())
    try:
        search(page)
        assert not errors, errors
    except Exception:
        print(errors)
        page.screenshot(path=out/"failure.png", animations="disabled")
        raise
    finally:
        browser.close()
