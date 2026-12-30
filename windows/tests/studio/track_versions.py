"""Actual shared desktop TrackRow → TrackMenu → Search. Synthetic catalog only."""
import os
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    p = browser.new_page(viewport={'width': 1280, 'height': 720}, reduced_motion='reduce')
    p.set_default_timeout(10000)
    external = []
    def intercept(route):
        if route.request.url.startswith((base+'/', 'data:', 'blob:')):
            route.continue_()
        else:
            external.append(route.request.url)
            route.abort()
    p.route('**/*', intercept)
    p.goto(base+'/tests/studio/search.html?versions', wait_until='domcontentloaded')
    p.evaluate("audit.settings.mirror('appearance.show_sources',false); audit.settings.mirror('general.similar_autoplay',true)")
    field = p.locator('header input').first
    # Literal suffix query only returns a clean result in the synthetic catalogue.
    p.locator('[role=radio][title="Яндекс Музыка"]').click()
    field.fill('Синтетика Пример (Clean)')
    row = p.locator('[data-search-key="track:ym:fixture"]')
    expect(row).to_be_visible()
    expect(p.locator('[data-search-key="track:ym:marked"]')).to_have_count(0)
    before = p.evaluate('audit.read.length')
    row.click(button='right')
    menu = p.get_by_role('menu', name='Меню трека')
    action = menu.get_by_role('menuitem', name='Найти другие версии')
    expect(action).to_be_visible()
    action.focus()
    action.press('Enter')
    expect(menu).to_have_count(0)
    expect(field).to_have_value('Синтетика Пример')
    expect(p.locator('[role=radio][title="Яндекс Музыка"]')).to_have_attribute('aria-checked','true')
    expect(p.locator('[data-search-key="track:ym:marked"]')).to_be_visible()
    assert p.evaluate('(before)=>audit.read.slice(before).filter(([kind])=>kind==="search").every(([,q,src])=>q==="Синтетика Пример"&&src==="ym")', before)
    expect(p.locator('[data-search-key="track:sc:unknown"]')).to_have_count(0)
    expect(p.locator('[data-search-key="track:local:99"]')).to_have_count(0)
    p.locator('.sources .all').click()
    expect(p.locator('[data-search-key="track:local:99"]')).to_be_visible()
    expect(p.get_by_role('note')).to_contain_text('Без неё версия может быть как оригинальной, так и отредактированной')
    for id, service in [('sc:fixture','SoundCloud'),('ym:fixture','Яндекс Музыка'),('sc:unknown','SoundCloud'),('yt:fixture','YouTube Music'),('ym:marked','Яндекс Музыка')]:
        candidate = p.locator('[data-search-key="track:'+id+'"]')
        expect(candidate).to_have_count(1)
        expect(candidate.locator('.stat')).to_have_text(service)
        expect(candidate.locator('.e')).to_have_count(1 if id == 'ym:marked' else 0)
    assert p.evaluate('audit.read.filter(([,q])=>q==="Синтетика Пример").every(([kind])=>kind==="search")')
    assert p.evaluate('audit.twinRequests.filter(args=>args[0].some(t=>t.ref.includes("fixture")||t.ref.includes("unknown"))).length') == 0
    assert p.evaluate('audit.play') == []
    unavailable = p.locator('[data-search-key="track:yt:unavailable"]')
    unavailable.focus(); unavailable.press('Space')
    assert p.evaluate('audit.play') == []
    p.evaluate("audit.removedTracks.refs = new Set(['sc:unknown'])")
    removed = p.locator('[data-search-key="track:sc:unknown"]')
    removed.focus(); removed.press('Space')
    assert p.evaluate('audit.play') == []
    chosen = p.locator('[data-search-key="track:ym:marked"]')
    chosen.focus(); chosen.press('Space')
    assert p.evaluate('audit.play') == ['ym:marked']
    assert p.evaluate('audit.versionQueue') == [['ym:marked']]
    # Malformed edits don't resolve links or even reach a search provider.
    baseline = p.evaluate('audit.read.length')
    for invalid in ['https://example.test/abc', 'a'*513]:
        field.fill(invalid); field.press('Enter')
        expect(p.get_by_text('Укажи название и исполнителя без ссылок (до 512 символов).')).to_be_visible()
        p.wait_for_timeout(500)
        assert p.evaluate('audit.read.length') == baseline
    # New credentials must invalidate the old visible result, even if Sonar account and query did not change.
    field.fill('Синтетика Пример'); field.press('Enter')
    expect(p.locator('[data-search-key="track:ym:marked"]')).to_be_visible()
    p.evaluate("""() => {
      const old = document.querySelector('[data-search-key="track:ym:marked"]');
      audit.serviceChanged(); old?.click();
    }""")
    assert p.evaluate('audit.play') == ['ym:marked']
    # Refining the title and pressing Enter keep the explicit comparison mode.
    field.fill('Синтетика Пример'); field.press('Enter')
    expect(p.get_by_role('note')).to_be_visible()
    expect(p.locator('[data-search-key="track:ym:marked"]')).to_be_visible()
    assert p.evaluate('audit.search.versions')
    # Source/filter change keeps the mode, no request if offline; account change clears it.
    p.evaluate('audit.setOffline(true)')
    previous = p.evaluate('audit.read.length')
    p.wait_for_timeout(600)
    assert p.evaluate('audit.read.length') == previous
    p.evaluate('audit.setOffline(false)')
    p.wait_for_timeout(600)
    assert p.evaluate('audit.read.length') == previous
    # Stale menu must disappear when the active account changes.
    field.press('Enter')
    candidate = p.locator('[data-search-key="track:ym:marked"]')
    expect(candidate).to_be_visible()
    candidate.click(button='right')
    expect(p.get_by_role('menuitem',name='Найти другие версии')).to_be_visible()
    p.evaluate('audit.account()')
    expect(p.get_by_role('menu',name='Меню трека')).to_have_count(0)
    expect(field).to_have_value('')
    assert p.evaluate('audit.search.versions') is False
    assert not external, external
    # If YM loses auth between the seed and comparison, no alternate service is queried.
    p.goto(base+'/tests/studio/search.html?versions', wait_until='domcontentloaded')
    p.locator('[role=radio][title="Яндекс Музыка"]').click()
    p.locator('header input').first.fill('Синтетика Пример (Clean)')
    seed = p.locator('[data-search-key="track:ym:fixture"]')
    expect(seed).to_be_visible()
    p.evaluate("() => { audit.api.searchPage = async (q,src,kind)=>{ audit.read.push([kind,q,src]); throw Error('Яндекс Музыка не подключена') } }")
    seed.click(button='right')
    p.get_by_role('menuitem',name='Найти другие версии').click()
    expect(p.get_by_text('Открыть «Сервисы»')).to_be_visible()
    assert p.evaluate('audit.read.filter(([,q])=>q==="Синтетика Пример").every(([,q,src])=>src==="ym")')
    assert p.evaluate('audit.play')==[]
    # Ordinary SearchScreen: candidate malformed/private catalog URLs cannot become a provider query.
    p.goto(base+'/tests/studio/search.html?versions', wait_until='domcontentloaded')
    for invalid in ['MUSIC.APPLE.COM/us/album/sample/123?access_token=SYNTHETIC',
                    'https://music.apple.com/us/album/bad title/123',
                    'https://vk.com/music/playlist/1_2_PRIVATE']:
        p.locator('header input').first.fill(invalid)
        expect(p.get_by_text('Это не ссылка на плейлист или альбом')).to_be_visible()
        p.wait_for_timeout(500)
        assert p.evaluate('audit.read') == []
        assert p.evaluate('audit.resolved') == []
        assert p.evaluate('audit.writes') == []
    # Offline TrackMenu exposes the old local lookup; no new search action.
    p.goto(base+'/tests/studio/search.html?versions&offline', wait_until='domcontentloaded')
    p.locator('header input').first.fill('аврора')
    local = p.locator('[data-search-key="track:local:2"]')
    expect(local).to_be_visible()
    local.click(button='right')
    expect(p.get_by_role('menu', name='Меню трека')).to_be_visible()
    expect(p.get_by_role('menuitem', name='Найти другие версии')).to_have_count(0)
    assert p.evaluate('audit.read') == []
    print('PASS: actual track menu + explicit comparison, separate results, unavailable row blocked, one selected ref, URL/overlimit edit blocked, metadata label, no automatic playback/network URL, offline/owner reset')
    browser.close()
