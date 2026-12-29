"""Run Vite in windows/ and pass its origin in SONAR_FIXTURE. No network beyond localhost."""
import argparse
import os
from playwright.sync_api import sync_playwright, expect

parser = argparse.ArgumentParser()
parser.add_argument('--baseline', action='store_true', help='record the four original failures')
parser.add_argument('--avatar', action='store_true', help='also validate the integrated avatar-layer fix')
args = parser.parse_args()
origin = os.environ.get('SONAR_FIXTURE','http://127.0.0.1:5492')
if not origin.startswith('http://127.0.0.1:'):
    raise ValueError('localhost fixtures only')

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM','/usr/bin/chromium'))
    p = browser.new_page(viewport={'width':1280,'height':720},reduced_motion='reduce')
    p.set_default_timeout(25000)
    errors = []
    p.on('pageerror',lambda e: (errors.append(str(e)),print('PAGE ERROR:',e,flush=True)))
    # Observe the real canvas, not unrelated RAF callbacks. Time spans cover JS drawing only.
    p.add_init_script('''{
        const proto=CanvasRenderingContext2D.prototype, clear=proto.clearRect, fill=proto.fill
        const stamps=new WeakMap(); window.fieldDraws=[]
        proto.clearRect=function(...a){if(this.canvas.matches('.field'))stamps.set(this,performance.now());return clear.apply(this,a)}
        proto.fill=function(...a){const ret=fill.apply(this,a),start=stamps.get(this);if(start!==undefined){
            window.fieldDraws.push(performance.now()-start);stamps.delete(this)}return ret}
    }''')
    p.route('**/*',lambda r:r.continue_() if r.request.url.startswith(origin+'/') else r.abort())
    def start(case):
        p.goto(origin+'/tests/community-states/fixture.html?case='+case,wait_until='commit',timeout=90000)
        p.wait_for_function('!!window.testUI',timeout=90000)
        print('opened',case,flush=True)
    def reply(prefix,value=None,fail=False,last=False):
        p.wait_for_function('prefix=>testUI.held.some(r=>r.path.startsWith(prefix))',arg=prefix)
        p.evaluate('args=>testUI.resolve(...args)',[prefix,value,fail,last])
    def chart_size():
        return p.locator('.charts .col').first.evaluate('c=>[c.clientWidth,c.querySelector("li").clientWidth]')
    def button(name):return p.get_by_role('button',name=name,exact=True)
    for i in range(3 if args.baseline else 1):
        start('community')
        p.evaluate("testUI.charts('ABCDEFGHIJKLMNOPQRSTUVWXYZ'.repeat(10))")
        w,row=chart_size()
        if args.baseline:assert row>w,(w,row)
        else: assert row<=w+1,(w,row)
        reply('community/playlists',fail=True)
        if args.baseline:
            p.wait_for_function('testUI.community.playlists?.length===0')
            assert p.get_by_role('heading',name='Популярные плейлисты').count()==0
        else:
            shelf=p.get_by_role('heading',name='Популярные плейлисты').locator('..')
            expect(shelf).to_contain_text('Не удалось выполнить')
            shelf.get_by_role('button',name='Повторить').click()
            expect(shelf).to_contain_text('Загружаю')
            reply('community/playlists',{'items':[]})
            expect(shelf).to_contain_text('Пока пусто')
        start('user')
        reply('public/users/peer',{'username':'peer','display_name':'Peer'})
        expect(p.get_by_text('Профиль пока пуст')).to_be_visible()
        if args.baseline: expect(p.get_by_text('Лайкни треки и собери',exact=False)).to_be_visible()
        else: expect(p.get_by_text('Лайкни треки и собери',exact=False)).to_have_count(0)
        if args.baseline or args.avatar:
            start('avatar')
            reply('friends',fail=True)
            p.wait_for_function("testUI.friends.trouble==='error'")
            panel=p.get_by_role('dialog',name='Друзья')
            if args.baseline: expect(panel).to_contain_text('Друзья · …')
            else:
                expect(panel).to_contain_text('Не удалось выполнить')
                panel.get_by_role('button',name='Повторить').click()
                reply('friends',{'friends':[]})
                expect(panel).to_contain_text('0')
        print('pass',i+1,('baseline' if args.baseline else 'fixed'),'chart col/row',w,row,flush=True)
    if not args.baseline:
        start('community&lang=de')
        reply('community/playlists',{'items':[{'code':'abc1234','title':'Fixture list'}]})
        for width,height in ((390,844),(740,768),(1240,900),(1280,720),(1340,1240),(1920,1080)):
            p.set_viewport_size({'width':width,'height':height})
            for scale in (1,1.4):
                p.evaluate("v=>document.documentElement.style.setProperty('--fs',String(v))",scale)
                for title in ('Kurz', 'Ein ziemlich langer Titel mit Leerzeichen '*15,'Abcdefghijklmnopqrstuvwxyz'*20):
                    p.evaluate('s=>testUI.charts(s)',title)
                    for col in p.locator('.charts .col').all():
                        row=col.locator('button')
                        assert row.bounding_box()['width']<=col.bounding_box()['width']+1
                    target=p.locator('.charts .col').nth(1).get_by_role('button')
                    target.click()
                    assert p.evaluate("testUI.plays.at(-1)")== 'sc:2'
        p.set_viewport_size({'width':1280,'height':720})
        start('community')
        reply('community/playlists',{'items':[{'code':'abc1234','title':'List A'}]})
        p.get_by_role('button',name='Все друзья').click()
        assert p.evaluate('testUI.router.page')=='friends'
        p.get_by_role('button',name='Все сообщения').click()
        assert p.evaluate('testUI.router.key')=='social:chat'
        expect(p.get_by_role('button',name='Мой профиль')).to_have_count(0)  # Account editor lives in Settings.
        start('community')
        p.wait_for_function("testUI.held.some(r=>r.path.startsWith('community/playlists'))")
        p.evaluate("testUI.switchOwner('b')")
        p.wait_for_function("testUI.held.filter(r=>r.path.startsWith('community/playlists')).length===2")
        p.evaluate("testUI.switchOwner('a')")
        p.wait_for_function("testUI.held.filter(r=>r.path.startsWith('community/playlists')).length===3")
        reply('community/playlists',{'items':[{'code':'current','title':'Current A'}]},last=True)
        for title in ('Old A','Old B'): reply('community/playlists',{'items':[{'code':'old','title':title}]})
        expect(p.get_by_text('Current A',exact=True)).to_be_visible()
        expect(p.get_by_text('Old B',exact=True)).to_have_count(0)
        start('user')
        reply('public/users/peer',fail=True)
        button('Повторить').click()
        reply('public/users/peer',{'username':'peer','display_name':'Restored'})
        expect(button('Написать')).to_be_visible()
        p.evaluate("testUI.router.go('user','other')")
        p.wait_for_function("testUI.held.some(r=>r.path.endsWith('/other'))")
        p.evaluate("testUI.router.go('user','peer')")
        reply('public/users/peer',{'username':'peer','display_name':'Current peer'})
        reply('public/users/other',{'username':'other','display_name':'Hidden old'})
        expect(p.get_by_text('Current peer',exact=True)).to_be_visible()
        p.evaluate("testUI.offline.on=true")
        expect(p.get_by_text('Офлайн-режим',exact=True)).to_be_visible()
        n=p.evaluate('testUI.requested.length')
        p.evaluate("testUI.router.go('user','offline-peer')")
        p.wait_for_timeout(100)
        assert p.evaluate('testUI.requested.length')==n
        start('own')
        expect(p.get_by_text('Лайкни треки и собери',exact=False)).to_be_visible()
        start('self')
        reply('public/users/owner',{'username':'owner','display_name':'Owner'})
        button('Мой профиль').click()
        assert p.evaluate('testUI.settingsPanel.tab')=='account' and p.evaluate('testUI.settingsPanel.sub')=='profile'
        expect(p.get_by_text('Лайкни треки и собери',exact=False)).to_be_visible()
        start('friendlist')
        reply('friends',fail=True)
        button('Повторить').click()
        reply('friends',{'friends':[]})
        expect(p.get_by_text('Пока никого.',exact=False)).to_be_visible()
        finder=p.get_by_role('textbox')
        for q in ('alpha','bravo','alpha'):
            finder.fill(q)
            p.wait_for_timeout(350)
        reply('users/search?q=alpha',{'users':[{'username':'current','display_name':'Current result'}]},last=True)
        reply('users/search?q=bravo',{'users':[{'username':'stale','display_name':'Stale result'}]})
        reply('users/search?q=alpha',{'users':[{'username':'old','display_name':'Old result'}]})
        expect(p.get_by_text('Current result',exact=True)).to_be_visible()
        expect(p.get_by_text('Old result',exact=True)).to_have_count(0)
        start('mix')
        expect(p.get_by_text('Preview 0',exact=True).first).to_be_visible()
        p.wait_for_function('window.fieldDraws.length>0')
        p.wait_for_timeout(250)
        p.evaluate('window.fieldDraws.length=0')
        p.wait_for_timeout(700)
        assert p.evaluate('window.fieldDraws.length')==0, 'reduced motion should keep the existing frame'
        button('Подбор музыки').click()
        dialog=p.get_by_role('dialog',name='Подбор музыки')
        dialog.get_by_role('button',name='Открытия',exact=False).click()
        dialog.get_by_role('button',name='Английский',exact=True).click()
        dialog.get_by_role('button',name='Рэп и хип-хоп',exact=True).click()
        source=dialog.get_by_role('button',name='Источник',exact=False)
        source.click()
        services=dialog.get_by_role('listbox',name='Источник',exact=True)
        services.get_by_role('option',name='SoundCloud',exact=True).click()
        expect(services).to_have_count(0)
        expect(source).to_contain_text('SoundCloud')
        assert p.evaluate('testUI.wave.source')=='sc'
        dialog.locator('h3').first.locator('..').locator('.chips').first.get_by_role('button').nth(1).click()
        assert p.evaluate('testUI.plays.length')==0
        dialog.get_by_role('button',name='Сбросить фильтры').click()
        assert p.evaluate("testUI.settings.get('wave.track_language')")=='any'
        assert p.evaluate("testUI.settings.get('wave.genre')")=='any'
        assert p.evaluate('testUI.wave.source') is None
        p.evaluate("testUI.wave.preview=[];testUI.wave.shortage='provider'")
        expect(button('Повторить')).to_be_visible()
        button('Повторить').click()
        expect(p.get_by_text('Preview 0',exact=True).first).to_be_visible()
        assert p.evaluate('testUI.plays.length')==0
        button('Слушать').click()
        assert p.evaluate('testUI.plays')==['start']
        print('pass: 36 chart layout combinations and real clicks; pending, retry, offline, ABA, profile actions, Mix controls',flush=True)
    assert not errors,errors
    browser.close()
