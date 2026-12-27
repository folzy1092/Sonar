"""WIN-U2-01. Real App chrome, synthetic IPC and tracks. Start Vite in windows/ first."""
import os
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5323').rstrip('/')
assert urlsplit(base).hostname == '127.0.0.1'
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page(viewport={'width': 1280, 'height': 720}, locale='ru', reduced_motion='reduce')
    page.route('**/*', lambda r: r.continue_() if r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.goto(base+'/tests/studio/screens.html', wait_until='commit')
    page.wait_for_function('window.studio && window.fixture?.settings.loaded', timeout=120000)
    run = page.evaluate
    run("""async () => {
      studio.setup()
      const {api,settings,player} = fixture
      const {search} = await import('/src/app/search.svelte.ts')
      const {offline} = await import('/src/lib/offline.svelte.ts')
      const {searchHistory} = await import('/src/lib/search-history.svelte.ts')
      const {router} = studio
      const calls=[], plays=[]
      const item={ref:'sc:765', title:'Synthetic Orbit',artist:'Synth',artists:[],duration_ms:23000,available:true}
      api.searchPage=async(q,src,kind)=>{
        calls.push([q,src,kind])
        if(q==='missing') throw 'Сервис не подключён'
        if(q==='expired') throw 'SoundCloud: токен не подошёл или устарел (HTTP 401)'
        if(q==='down') throw 'SoundCloud: сервис ответил ошибкой (HTTP 503)'
        const items={tracks:[],artists:[],albums:[],playlists:[]}
        if(kind==='artists') items.artists=[{ref:'sca:17', name:'Synthetic artist'}]
        return {items,nextCursor:null,exhausted:true}
      }
      api.search=async()=>[]; api.searchMore=async()=>({artists:[],albums:[],playlists:[]})
      api.localSearch=api.localTracks=offline.pool=async()=>[]
      api.favorites=async()=>[item]; api.recentTracks=async()=>[]
      api.addSearchHistory=api.clearSearchHistory=async()=>{}
      api.searchHistory=async()=>[{kind:'query',query:'Recent search'}]
      searchHistory.add({kind:'query',query:'Recent search'})
      api.resolveLink=async()=>({kind:'track',track:item})
      api.servicesList=async()=>[]
      player.playList=async(tracks,i)=>plays.push(tracks[i].ref)
      player.command=async(cmd)=>plays.push(cmd)
      settings.set('tabs.style','titlebar')
      settings.set('general.similar_autoplay',false)
      window.ux={api,search,plays,calls,offline,router,settings}
    }""")
    field=page.locator('input[data-music-query]')
    back=page.locator('[data-route-history=back]')
    expect(back).to_be_disabled()
    page.get_by_role('button',name='Подбор музыки',exact=True).click()
    expect(back).to_be_enabled()
    back.click()
    expect(back).to_be_disabled()
    assert run('ux.router.page')=='home'
    for i in range(3):
        expect(field).to_have_count(1)
        field.fill('unfinished'+str(i))
        field.press('Enter')
        expect(page.locator('.chips')).to_be_visible()
        field.fill('retained'+str(i))
        # The second focus target is a real platform chip, never a competing input.
        page.get_by_role('radiogroup',name='Источник поиска').get_by_role('radio').nth(1).click()
        expect(field).to_have_value('retained'+str(i))
        assert run('ux.search.query')=='retained'+str(i)
    print('3/3 single field across draft → platform selection', flush=True)
    field.click()
    field.fill('')
    expect(page.get_by_role('option',name='Recent search')).to_be_visible()
    recent=page.get_by_role('option',name='Recent search')
    # The earlier successful queries legitimately join History after debounce.
    for _ in range(10):
        if recent.get_attribute('aria-selected')=='true': break
        field.press('ArrowDown')
    expect(recent).to_have_attribute('aria-selected', 'true')
    field.press('Enter')
    expect(field).to_have_value('Recent search')
    field.fill('Synthe')
    expect(page.get_by_role('option',name='Synthetic Orbit')).to_be_visible()
    field.press('Tab')
    expect(field).to_have_value('Synthetic Orbit')
    field.fill(''); field.press('Escape')
    field.evaluate("""el=>{
      el.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}))
      el.value='仮'
      el.dispatchEvent(new InputEvent('input',{bubbles:true,isComposing:true}))
      el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',isComposing:true,bubbles:true,cancelable:true}))
    }""")
    page.wait_for_timeout(450)
    assert run("ux.search.query === '' && !ux.calls.some(c=>c[0]==='仮') && !ux.plays.length")
    field.evaluate("""el=>{el.value='検索';el.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true}))}""")
    field.press('Enter')
    expect(field).to_have_value('検索')
    # A link resolves to a card, not to autoplay.
    field.fill('https://soundcloud.com/test/synthetic'); field.press('Enter')
    # Class names are not part of this contract. Scope to the search page.
    linkplay=page.locator('main.card .page').get_by_role('button',name='Слушать',exact=True)
    expect(linkplay).to_be_visible()
    assert run('ux.plays.length')==0
    linkplay.click()
    assert run('ux.plays')==['sc:765']
    # Select provider and type-specific search; retry vs reconnect vs no service.
    run("ux.search.submit('sc');ux.search.tab='Артисты'")
    for q, expected in [('missing','Открыть «Сервисы»'),('expired','Открыть «Сервисы»'),('down','Повторить')]:
        field.fill(q); field.press('Enter')
        expect(page.locator('.degraded').get_by_role('button',name=expected).first).to_be_visible()
        if q=='expired': expect(page.locator('.degraded').first).to_contain_text('401')
        if q=='down': expect(page.locator('.degraded').first).to_contain_text('503')
    field.fill('Synthetic'); field.press('Enter')
    tile=page.locator('[data-search-key="artist:sca:17"]')
    expect(tile).to_be_visible(); tile.press('Enter')
    expect(page.locator('[data-route-history=back]')).to_be_enabled()
    page.locator('[data-route-history=back]').press('Enter')
    expect(tile).to_be_focused()
    assert run("[ux.search.query,ux.search.source,ux.search.tab]")==['Synthetic','sc','Артисты']
    page.locator('[data-route-history=forward]').press('Enter')
    assert run('ux.router.key')=='artist:sca:17'
    for style, pos in [('notch','top'),('default','left'),('default','right'),('default','top'),('compact','bottom'),('floating','bottom'),('sonar','left'),('titlebar','top')]:
        run("([s,p])=>{ux.settings.set('tabs.style',s);ux.settings.set('tabs.position',p);ux.router.go('search')}",[style,pos])
        expect(field).to_have_count(1)
        expect(page.locator('[data-route-history=back]')).to_be_visible()
    run("ux.offline.on=true; ux.search.query='local only'")
    count=run('ux.calls.length')
    page.wait_for_timeout(700)
    assert run('ux.calls.length')==count
    expect(page.locator('main.card .scroll > .page')).to_contain_text('В офлайне')
    run("ux.offline.on=false; ux.search.query='';ux.router.go('home'); document.activeElement.blur()")
    page.keyboard.press('Control+k')
    quick=page.get_by_role('dialog',name='Быстрое окно').get_by_role('combobox')
    expect(quick).to_be_focused()
    quick.fill('Играть')
    quick.press('Enter')
    expect(field).to_have_value('Играть')
    assert run('ux.plays')==['sc:765']
    print('PASS: history, completion, IME, link explicit play, 401/503/missing/offline, restore artist, 8 layouts, Ctrl+K default Enter',flush=True)
    browser.close()
