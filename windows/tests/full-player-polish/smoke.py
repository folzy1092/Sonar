"""Real App with its shipped clip policy. Embedded video, when available, uses a local mock."""
import json
import os
from pathlib import Path
from urllib.parse import urlparse
from playwright.sync_api import expect, sync_playwright

BASE = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5199').rstrip('/')
SHOTS = os.environ.get('SONAR_SHOTS')
RELEASED = json.loads((Path(__file__).resolve().parents[2] / 'src/lib/clips/release-enabled.json').read_text())
HOST_FRAME = """
<!doctype html><meta charset="utf-8"><body style="background:#211313;color:#fff">Тестовый кадр
<script>
window.calls = [];
window.send = (event,info) => parent.postMessage(JSON.stringify({event,info}), '*');
window.at = seconds => send('infoDelivery',{currentTime:seconds,duration:80});
let ready = false;
addEventListener('message', e => {
  const cmd = JSON.parse(e.data);
  if (cmd.event === 'listening' && !ready) {ready = true;send('onReady');at(22);}
  if (cmd.event !== 'command') return;
  calls.push(cmd);
  if (cmd.func === 'playVideo') send('onStateChange',1);
  if (cmd.func === 'pauseVideo') send('onStateChange',2);
  if (cmd.func === 'seekTo') at(cmd.args[0]);
});
</script>"""
GEOMETRY = """root => Object.fromEntries([...root.querySelectorAll('.credits,.timeline,.frame,.ttl,.artists,.cover-credits h1,.cover-credits .artist')]
  .map(e=>{ const r=e.getBoundingClientRect();return [e.classList.contains('timeline')?'timeline':e.className,[r.x,r.y,r.width,r.height]]; }))"""


HIT_TEST = """e => {
  const slider = e.querySelector('input'), r = slider.getBoundingClientRect();
  const style = getComputedStyle(e);
  const hits = e.contains(document.elementFromPoint(r.x+r.width/2, r.y+r.height/2));
  slider.focus({preventScroll:true});
  const focuses = document.activeElement===slider;
  if (focuses) slider.blur();
  return {inert:e.inert, hits, focuses, opacity:Number(style.opacity), delay:style.transitionDelay};
}"""


def wake(page):
    page.mouse.move(42, 153)
    page.mouse.move(47, 159)


def idle_cycle(page, full, reduced):
    wake(page)
    page.wait_for_function("!document.querySelector('.fs').classList.contains('away')")
    timeline = full.locator('.timeline')
    page.wait_for_function("""() => getComputedStyle(document.querySelector('.timeline')).opacity==='1' &&
      [...document.querySelectorAll('.fs,.fs .col,.fs .clip-main,.fs .frame')].every(e=>
        e.getAnimations().every(a=>a.playState!=='running'))
    """)
    before = full.evaluate(GEOMETRY)
    assert 'timeline' in before and before['timeline'][3] > 8, before
    commands = page.evaluate('fixture.music.slice()')
    page.evaluate(f"""() => {{
      const root=document.querySelector('.fs'), probe={HIT_TEST};
      window.hiding=null;
      const watch=new MutationObserver(() => {{
        if (!root.classList.contains('away')) return;
        window.hiding=probe(root.querySelector('.timeline'));
        watch.disconnect();
      }});
      watch.observe(root,{{attributes:true,attributeFilter:['class']}});
    }}""")
    page.wait_for_function('window.hiding!==null')
    result = page.evaluate('hiding')
    assert result['inert'] and not result['hits'] and not result['focuses'], result
    assert (result['opacity']==0) if reduced else (result['opacity']>0), result
    assert timeline.evaluate("e=>e.inert && getComputedStyle(e).pointerEvents==='none'")
    page.wait_for_function("getComputedStyle(document.querySelector('.timeline')).opacity==='0'")
    current = full.evaluate(GEOMETRY)
    assert current == before, (before, current)
    page.evaluate(f"""() => {{
      const root=document.querySelector('.fs'), probe={HIT_TEST};
      window.waking=null;
      const watch=new MutationObserver(() => {{
        if (root.classList.contains('away')) return;
        window.waking=probe(root.querySelector('.timeline'));
        watch.disconnect();
      }});
      watch.observe(root,{{attributes:true,attributeFilter:['class']}});
    }}""")
    wake(page)
    page.wait_for_function('window.waking!==null')
    result = page.evaluate('waking')
    assert result == ({'delay': '0s', 'opacity': 1, 'inert': False, 'hits': True, 'focuses': True} if reduced else
                      {'delay': '0.09s', 'opacity': 0, 'inert': True, 'hits': False, 'focuses': False}), result
    current = full.evaluate(GEOMETRY)
    assert current == before, (before, current)
    page.wait_for_function("()=>{const t=document.querySelector('.timeline'); return !t.inert && Number(getComputedStyle(t).opacity)>0}")
    result = timeline.evaluate(HIT_TEST)
    assert result['hits'] and result['focuses'] and result['opacity']>0, result
    expect(timeline.get_by_role('slider')).to_be_visible()
    assert page.evaluate('fixture.music.slice()') == commands


def inspect_heart(page, full):
    heart = full.locator('.g-btn.heart')
    page.wait_for_function("getComputedStyle(document.querySelector('.fs footer')).opacity==='1'")
    layout = """e=>[e.offsetLeft,e.offsetTop,e.offsetWidth,e.offsetHeight]"""
    box = heart.evaluate(layout)
    page.mouse.move(14,150)
    assert heart.evaluate("""e=>{const svg=e.querySelector('.ic > svg');return !e.matches(':hover') &&
      svg.getAttribute('width')==='18' && parseFloat(getComputedStyle(svg).strokeWidth)>0 &&
      getComputedStyle(e.querySelector('.heart-fill')).opacity==='0';}""")
    heart.click()
    expect(heart).to_have_attribute('aria-pressed','true')
    page.mouse.move(15,152)
    page.wait_for_function("getComputedStyle(document.querySelector('.fs .heart-fill')).opacity==='1'")
    assert heart.evaluate("e=>e.querySelector('.heart-fill path').getAttribute('fill')==='currentColor'")
    assert heart.evaluate(layout)==box
    assert page.evaluate('fixture.likes.slice(-1)')==[['sc:1',True]]


def run(pw, mode, reduced):
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=[
        '--disable-gpu','--disable-software-rasterizer','--disable-breakpad','--disable-crash-reporter',
        '--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
    page = browser.new_page(viewport={'width': 1322,'height':761}, locale='ru-RU',
                            reduced_motion='reduce' if reduced else 'no-preference')
    errors = []
    page.on('pageerror',lambda e: errors.append(str(e)))
    video_requests = []
    def check_request(request):
        host = urlparse(request.url).hostname or ''
        if 'youtube' in host or 'ytimg.com' in host:
            video_requests.append(request.url)
    page.on('request',check_request)
    page.route('https://**',lambda route:route.abort())
    page.route('https://www.youtube-nocookie.com/embed/**',lambda route:
               route.fulfill(status=200,content_type='text/html',body=HOST_FRAME))
    page.route('https://i.ytimg.com/vi/**/hqdefault.jpg',lambda route:
               route.fulfill(status=200,content_type='image/svg+xml',
                             body='<svg xmlns="http://www.w3.org/2000/svg" width="160" height="90"><rect width="100%" height="100%" fill="#673120"/></svg>'))
    page.goto(BASE+'/tests/full-player-polish/smoke.html',wait_until='commit',timeout=90000)
    page.wait_for_function("window.fixture?.settings.loaded",timeout=90000)
    page.evaluate('m=>fixture.setup(m)', mode)
    page.wait_for_function("fixture.lyrics.status==='ready'")
    expect(page.locator('.pane-slot .pane')).to_be_visible()
    page.locator('.player-slot').get_by_role('button',name='Полноэкранный плеер').click()
    full=page.locator('.fs')
    expect(full).to_be_visible()
    page.wait_for_function("document.documentElement.classList.contains('light') === "+str(mode=='light').lower())
    speed=full.locator('.speed-slot .speed')
    expect(speed).to_have_text('Reverb')
    gap = speed.evaluate("""e=>e.closest('.speed-slot').getBoundingClientRect().right-e.getBoundingClientRect().right""")
    assert 8<=gap<=12, gap
    page.evaluate('fixture.player.playing=true')
    idle_cycle(page,full,reduced)
    page.evaluate('fixture.player.playing=false')
    pos=full.get_by_role('slider',name='Позиция',exact=True)
    pos.focus()
    pos.press('ArrowRight')
    assert isinstance(page.evaluate('fixture.music.at(-1)'),int)
    page.evaluate('fixture.player.positionMs=6000; fixture.player.playing=true; document.activeElement?.blur()')

    assert page.evaluate('fixture.clips.released') is RELEASED
    if RELEASED:
        check_embedded_clip(page,full,speed,mode,reduced)
    else:
        check_player_without_clips(page,full,speed)

    page.set_viewport_size({'width':1058,'height':609})
    expect(full.locator('.clip-lines' if RELEASED else '.lyrics-col')).to_be_visible()
    page.evaluate("fixture.player.pos=1")
    page.wait_for_function("fixture.lyrics.status==='none' && fixture.lyrics.ref==='sc:2'")
    page.evaluate("fixture.stale()")
    expect(full.locator('.lyrics-col,.clip-lines,.clip-poster')).to_have_count(0)
    if RELEASED:
        assert not full.locator('.bg canvas').count()
    full.get_by_role('button',name='Вид и текст',exact=True).click()
    panel=full.get_by_role('dialog',name='Вид и текст',exact=True)
    expect(panel).to_be_visible()
    expect(panel.locator('.sample-line')).to_have_count(0)
    page.evaluate("fixture.absent()")
    expect(panel.get_by_text('Текст не найден',exact=True)).to_be_visible()
    assert page.evaluate("fixture.lyrics.view==='both' && !fixture.writes.includes('lyrics.view')")
    if not RELEASED:
        expect(full.locator('iframe')).to_have_count(0)
        assert page.evaluate("fixture.clipSearches===0 && fixture.clips.view.kind==='off' && !fixture.clips.driving")
        assert not video_requests,video_requests
    assert not errors, errors
    browser.close()
    print(f'{mode}: actual App, clip policy={RELEASED}, timeline, heart, transport, no stale text',flush=True)


def check_player_without_clips(page,full,speed):
    # WINDOWS_CLIP_LYRICS_UI.md. Отказ не должен перехватывать управление треком.
    expect(full.get_by_role('button',name='Клипы')).to_have_count(0)
    commands=page.evaluate('fixture.music.slice()')
    assert page.evaluate('fixture.clip()') is False
    expect(full.locator('iframe,.clip-body,.clip-poster')).to_have_count(0)
    assert page.evaluate("fixture.player.playing && fixture.player.current.ref==='sc:1' && !fixture.clips.driving")
    assert page.evaluate('fixture.music.slice()')==commands
    assert not speed.evaluate("e=>!!e.closest('[inert]')")
    inspect_heart(page,full)
    full.get_by_role('button',name='Пауза',exact=True).click()
    expect(full.get_by_role('button',name='Играть',exact=True)).to_be_visible()
    assert page.evaluate('fixture.music.slice()')==commands+['pause']
    full.get_by_role('button',name='Вид и текст',exact=True).click()
    panel=full.get_by_role('dialog',name='Вид и текст',exact=True)
    expect(panel.locator('.sample-line')).to_have_text('Строка 0')
    expect(panel.locator('[aria-controls=lyrics-video]')).to_have_count(0)
    expect(panel.get_by_role('textbox',name='Ссылка на YouTube')).to_have_count(0)
    page.keyboard.press('Escape')
    expect(panel).to_have_count(0)
    page.evaluate('fixture.visibility(true); fixture.visibility(false)')
    assert page.evaluate('fixture.music.slice()')==commands+['pause']


def check_embedded_clip(page,full,speed,mode,reduced):
    assert page.evaluate('fixture.clip()')
    expect(full.locator('iframe')).to_have_count(1)
    page.wait_for_function("fixture.clips.driving && fixture.clips.videoDurationMs===80000")
    clip=page.frame(url='https://www.youtube-nocookie.com/embed/abcdefghijk')
    if not clip:
        clip=next(f for f in page.frames if '/embed/abcdefghijk' in f.url)
    # The iframe takes over only after its PLAYING signal. User-selected intro/time + text offset share one clock.
    assert page.evaluate("fixture.music.filter(x=>x==='pause').length")==1
    assert 8<=speed.evaluate("e=>e.closest('.speed-slot').getBoundingClientRect().right-e.getBoundingClientRect().right")<=12
    assert speed.evaluate("e=>!!e.closest('[inert]')")
    page.evaluate('fixture.clips.setIntroSec(12); fixture.lyrics.offset=.5')
    expect(full.locator('.clip-lines .cur')).to_have_text('Строка 10')
    page.evaluate('fixture.lyrics.offset=-2')
    expect(full.locator('.clip-lines .cur')).to_have_text('Строка 5')
    page.evaluate('fixture.lyrics.offset=.5')
    clip.evaluate('at(33)')
    expect(full.locator('.clip-lines .cur')).to_have_text('Строка 20')
    page.wait_for_function("document.querySelector('.clip-poster')?.classList.contains('loaded')")
    assert full.locator('.clip-poster').evaluate("e=>e.src.includes('/abcdefghijk/') && getComputedStyle(e).filter.includes('blur')")
    assert not full.locator('.bg canvas').count()
    before = clip.evaluate("calls.filter(c=>['playVideo','pauseVideo','seekTo'].includes(c.func)).length")
    idle_cycle(page,full,reduced)
    assert clip.evaluate("calls.filter(c=>['playVideo','pauseVideo','seekTo'].includes(c.func)).length")==before
    inspect_heart(page, full)
    if SHOTS:
        out=Path(SHOTS);out.mkdir(parents=True,exist_ok=True)
        page.screenshot(path=str(out/f'clip-sonar-lines-{mode}.png'),animations='disabled')
    full.get_by_role('button',name='Пауза',exact=True).click()
    page.wait_for_function("!fixture.clips.videoPlaying")
    assert clip.evaluate("calls.some(c=>c.func==='pauseVideo')")
    assert page.evaluate("fixture.music.filter(x=>x==='pause').length")==1
    video_pos=full.get_by_role('slider',name='Позиция в клипе',exact=True)
    before = clip.evaluate("calls.filter(c=>c.func==='seekTo').length")
    video_pos.press('End')
    clip.wait_for_function("c=>calls.filter(x=>x.func==='seekTo').length===c+1",arg=before)
    assert page.evaluate("fixture.music.filter(x=>typeof x==='number').length")==1

    # Text-choice uses the existing Sonar menu, not the iframe/YouTube CC; explicit cover opt-out persists in clip.
    trigger=full.get_by_role('button',name='Вид и текст',exact=True)
    trigger.click()
    panel=full.get_by_role('dialog',name='Вид и текст',exact=True)
    panel.get_by_role('button',name='Только обложка',exact=True).click()
    expect(full.locator('.clip-lines')).to_have_count(0)
    page.keyboard.press('Escape')
    expect(panel).to_have_count(0)
    # A hidden window temporarily yields the official player, but does not exit the clip view preference.
    page.evaluate('fixture.visibility(true)')
    page.wait_for_function("fixture.clips.view.kind==='idle' && fixture.player.current.ref==='sc:1'")
    expect(full.locator('iframe')).to_have_count(0)
    page.evaluate('fixture.visibility(false)')
    page.wait_for_function("fixture.clips.view.kind==='video' && fixture.clips.view.ref==='sc:1'")
    expect(full.locator('iframe')).to_have_count(1)
    expect(full.locator('.clip-lines')).to_have_count(0)
    trigger.click()
    expect(panel.get_by_role('button',name='Только обложка',exact=True)).to_have_attribute('aria-pressed','true')
    page.keyboard.press('Escape')
    expect(panel).to_have_count(0)
    # Exiting, unlike hiding the same window, returns to the ordinary pref and a fresh clip choice.
    page.evaluate('fixture.clips.ctl.disable()')
    page.wait_for_function("fixture.clips.view.kind==='off'")
    expect(full.locator('iframe')).to_have_count(0)
    # С обложкой трека показываем её, а не постер YouTube. При смене трека фон должен исчезнуть.
    cover = 'data:image/svg+xml,<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"><rect width="64" height="64" fill="gray"/></svg>'
    page.evaluate('url=>{const p=fixture.player; p.tracks=[{...p.tracks[0],cover_url:url},p.tracks[1]]}', cover)
    assert page.evaluate('fixture.clip()')
    expect(full.locator('.clip-lines')).to_have_count(1)
    expect(full.locator('iframe')).to_have_count(1)
    backdrop = full.locator('.clip-poster.loaded')
    expect(backdrop).to_have_attribute('src', cover)
    assert backdrop.evaluate("e=>getComputedStyle(e).filter.includes('blur') && !e.getAnimations().length")


with sync_playwright() as pw:
    for mode,reduced in [('dark',False),('light',True)]:
        if os.getenv('SONAR_CASE') in (None, mode):
            run(pw,mode,reduced)
