"""Cloud Chromium QA: production Home and mini-player; no accounts or live music.

Run Vite, then SONAR_FIXTURE=http://127.0.0.1:5196 SONAR_CHROMIUM=/tmp/chromium
python windows/tests/home-player-polish/smoke.py
"""
import os
from playwright.sync_api import expect, sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
screens = os.environ.get('SONAR_SCREENSHOT_DIR')

# Canvas converts active CSS colors (including theme OKLCH) to sRGB and
# composites translucent plates on the actual opaque test surface.
STYLE = """(button, {selection, minHeight, radius}) => {
  const panel = button.closest('[data-local-menu]');
  const cs = getComputedStyle(button);
  const c = window.polishColorContext ??= (() => {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = 1;
    return canvas.getContext('2d',{willReadFrequently:true});
  })();
  const rgb = (...colors) => {
    c.clearRect(0,0,1,1);
    for(const color of colors){c.fillStyle=color;c.fillRect(0,0,1,1);}
    return Array.from(c.getImageData(0,0,1,1).data).slice(0,3);
  };
  const under = getComputedStyle(panel).backgroundColor;
  const bg = selection ? getComputedStyle(panel.querySelector(selection)).backgroundColor : cs.backgroundColor;
  const lum = rgb => rgb.map(x => x/255).map(x => x<=.04045?x/12.92:((x+.055)/1.055)**2.4)
                        .reduce((a,c,i)=>a+c*[.2126,.7152,.0722][i],0);
  const ratio = (x,y) => (Math.max(x,y)+.05)/(Math.min(x,y)+.05);
  const background = lum(rgb(under,bg));
  const foreground = lum(rgb(under,bg,cs.color));
  const icon = button.querySelector('svg');
  const label = button.querySelector('span') || button;
  const range = new Range(); range.selectNodeContents(label);
  const box = button.getBoundingClientRect();
  const lines = [...range.getClientRects()];
  const hint = button.querySelector('small');
  const labelFits = lines.every(r => r.left >= box.left - 1 && r.right <= box.right + 1);
  const hintRatio = hint ? ratio(background,
    lum(rgb(under,bg,'color-mix(in srgb,'+getComputedStyle(hint).color+' '+parseFloat(getComputedStyle(hint).opacity)*100+'%,transparent)'))) : null;
  return {ratio:ratio(background,foreground), hintRatio, surface:ratio(background,lum(rgb(under))),
    fg:cs.color, bg, paletteOn:cs.getPropertyValue('--on-text'), cls:button.className,
    minHeight:button.offsetHeight >= minHeight, width:button.offsetWidth, radius:radius === null || cs.borderRadius===radius,
    image:cs.backgroundImage, labelFits, outline:parseFloat(cs.outlineWidth), outlineStyle:cs.outlineStyle, focusVisible:button.matches(":focus-visible"),
    visibleIcon:icon ? icon.getBoundingClientRect().width > 0 && icon.querySelector('path')?.getBBox().width > 0 : null};
}"""


def art(button, selected=False, min_height=34, radius='9px', indicator=None):
    if indicator:
        button.page.wait_for_function(
            """group => {
                const b=document.querySelector(group), ind=b?.querySelector('.tab-ind');
                const on=b?.querySelector(':scope > button.on');
                return !!on && !!ind && ind.offsetWidth===on.offsetWidth && Math.abs(
                    ind.getBoundingClientRect().x-on.getBoundingClientRect().x)<1;
            }""", arg=indicator)
    # The moving reference indicator and foreground can finish on separate animation frames.
    button.evaluate("""async e => {
        await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)));
        getComputedStyle(e).color;
        await Promise.allSettled(e.getAnimations().map(a=>a.finished));
    }""")
    x = button.evaluate(STYLE, {'minHeight': min_height, 'radius': radius, 'selection': indicator + ' .tab-ind' if indicator else None})
    assert x['ratio'] >= 4.5, (button.inner_text(), x)
    if x['hintRatio'] is not None:
        assert x['hintRatio'] >= 4.5, (button.inner_text(), x)
    assert x['minHeight'] and x['radius'] and x['labelFits'] and x['image'] == 'none', (button.inner_text(), x)
    if selected:
        assert x['surface'] >= 4.5, (button.inner_text(), x)
    return x


def run_case(pw, mode, preset, zoom):
    browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=[
        '--disable-gpu', '--disable-dev-shm-usage', '--disable-breakpad', '--disable-crash-reporter', '--no-proxy-server',
        '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
    page = browser.new_page(viewport={'width': 1297, 'height': 850}, locale='ru-RU', reduced_motion='reduce')
    page.route('https://**', lambda route: route.abort())
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.goto(base+'/tests/home-player-polish/fixture.html', wait_until='commit', timeout=90000)
    page.locator('.hero .listen').wait_for(timeout=90000)
    mini = page.locator('footer.mini')
    mood_trigger = page.get_by_role('button', name='Настроение Sonar Mix', exact=True)
    music_trigger = page.get_by_role('button', name='Подбор музыки', exact=True)
    kind = page.locator('.hero .kind')
    page.evaluate("([m,p,z])=>polish(m,p,z)", [mode, preset, zoom])
    page.evaluate("document.fonts.ready")
    expect(page.locator('html')).to_have_attribute('data-surface', 'classic')
    assert page.evaluate('document.documentElement.classList.contains("light")') == (mode == 'light')
    if preset == 'crimson':
        assert page.evaluate("getComputedStyle(document.documentElement).getPropertyValue('--bg')").lstrip().startswith('oklch(')
    assert kind.evaluate("e=>parseFloat(getComputedStyle(e).fontSize)") == 15
    mood_trigger.press('Enter')
    mood = page.get_by_role('dialog', name='Настроение Sonar Mix', exact=True)
    plain = mood.get_by_role('button', name='Обычное', exact=True)
    expect(plain).to_be_focused()
    expect(plain.locator('svg.i-waveform')).to_be_visible()
    assert art(plain, selected=True)['visibleIcon']
    if screens and preset == 'crimson' and zoom == 1.25:
        mood.screenshot(path=os.path.join(screens,'classic-crimson-mood-125.png'))
    page.keyboard.press('Tab')
    fun = mood.get_by_role('button', name='Весёлое', exact=True)
    expect(fun).to_be_focused()
    focus = art(fun)
    assert focus['focusVisible'] and focus['outlineStyle']=='solid' and focus['outline']>=1.0, focus
    page.keyboard.press('Shift+Tab')
    expect(plain).to_be_focused()
    focus = art(plain, selected=True)
    assert focus['focusVisible'] and focus['outlineStyle']=='solid' and focus['outline']>=1.0, focus
    page.keyboard.press('Tab')
    page.keyboard.press('Space')
    expect(fun).to_have_attribute('aria-pressed', 'true')
    expect(plain).to_have_attribute('aria-pressed', 'false')
    page.keyboard.press('Escape')
    expect(mood_trigger).to_be_focused()
    expect(mood).to_have_count(0)
    music_trigger.press('Enter')
    music = page.get_by_role('dialog', name='Подбор музыки', exact=True)
    expect(music).to_be_visible()
    for group in music.locator('fieldset').all():
        art(group.locator('button[aria-pressed=true]'), selected=True)
        for other in group.locator('button[aria-pressed=false]').all():
            art(other)
    for box in music.locator('fieldset button').all():
        assert box.evaluate('e=>e.getBoundingClientRect().right<=e.closest(".panel").getBoundingClientRect().right')
    language_choice = music.locator('fieldset').nth(1).locator('button').nth(1)
    language_choice.press('Space')
    expect(language_choice).to_have_attribute('aria-pressed', 'true')
    art(language_choice, selected=True)
    if screens and preset == 'crimson' and zoom == 1.25:
        music.screenshot(path=os.path.join(screens,'classic-crimson-music-125.png'))
    page.keyboard.press('Escape')
    expect(music_trigger).to_be_focused()
    expect(music).to_have_count(0)
    heart = mini.locator('.left > .icon-btn')
    player_center_before = mini.locator('.center').bounding_box()
    assert heart.evaluate("""e=>[e.offsetWidth,e.offsetHeight,e.querySelector('svg').getAttribute('width'),
        e.querySelector('svg').getAttribute('fill'),parseFloat(getComputedStyle(e.querySelector('svg')).strokeWidth)]
        """) == [34, 34, '18.5', 'none', 1.75]
    before = len(page.evaluate("likeCalls"))
    heart.click()
    expect(heart).to_have_attribute('aria-label', 'Удалить из Любимых')
    assert heart.evaluate("e=>e.querySelector('path').getAttribute('fill')") == 'currentColor'
    assert len(page.evaluate("likeCalls")) == before + 1
    assert mini.locator('.center').bounding_box() == player_center_before
    page.mouse.move(1,1)
    if screens and preset == 'crimson' and zoom == 1.25:
        mini.screenshot(path=os.path.join(screens,'classic-crimson-mini-125.png'))
        # Same theme/hitbox and playback state. Compare just the previous 17px SVG.
        svg = heart.locator('svg')
        svg.evaluate("e=>{ e.setAttribute('width','17'); e.setAttribute('height','17'); }")
        mini.screenshot(path=os.path.join(screens,'classic-crimson-mini-125-size17.png'))
        svg.evaluate("e=>{ e.setAttribute('width','18.5'); e.setAttribute('height','18.5'); }")
    heart.press('Enter')
    expect(heart).to_have_attribute('aria-label', 'В Любимые')
    blend_trigger = mini.get_by_role('button', name='Сведение', exact=True)
    blend_trigger.press('Enter')
    blend = mini.locator('[data-local-menu=blend]')
    expect(blend).to_be_visible()
    # The quick panel uses the same neutral settings choice as the Audio page.
    modes = blend.get_by_role('group', name='Переход между треками')
    choice = modes.get_by_role('button', name='Сведение', exact=True)
    choice.press('Space')
    expect(choice).to_have_attribute('aria-pressed', 'true')
    kinds = blend.get_by_role('group', name='Вид сведения')
    selected_kind = kinds.locator('button[aria-pressed=true]')
    expect(selected_kind).to_have_count(1)
    art(selected_kind, min_height=30, radius=None,
        indicator='[data-local-menu=blend] [role=group][aria-label="Вид сведения"]')
    blend_trigger.click()
    expect(blend).to_have_count(0)

    speed_trigger = mini.get_by_role('button', name='Скорость и тональность', exact=True)
    speed_trigger.press('Enter')
    speed = mini.locator('[data-local-menu=speed]')
    expect(speed).to_be_visible()
    normal_rate = speed.get_by_role('button', name='x1.0', exact=True)
    art(normal_rate, selected=True, indicator='[data-local-menu=speed] .presets')
    fast_rate = speed.get_by_role('button', name='x1.25', exact=True)
    art(fast_rate)
    fast_rate.press('Space')
    expect(fast_rate).to_have_attribute('aria-pressed','true')
    expect(normal_rate).to_have_attribute('aria-pressed','false')
    art(fast_rate, selected=True, indicator='[data-local-menu=speed] .presets')
    if screens and preset == 'crimson' and zoom == 1.25:
        speed.screenshot(path=os.path.join(screens,'classic-crimson-speed-125.png'))
    page.keyboard.press('Escape')
    expect(speed_trigger).to_be_focused()
    expect(speed).to_have_count(0)

    eq_trigger = mini.get_by_role('button', name='Эквалайзер', exact=True)
    eq = mini.locator('[data-local-menu=eq]')
    eq_trigger.press('Enter')
    expect(eq).to_be_visible()
    enhance = eq.get_by_role('button', name='Улучшение', exact=True)
    genre = eq.get_by_role('button', name='Жанры', exact=True)
    # EqButton deliberately remembers the last opened group.
    if enhance.get_attribute('aria-pressed') != 'true':
        enhance.press('Space')
    expect(enhance).to_have_attribute('aria-pressed','true')
    art(enhance, selected=True, indicator='[data-local-menu=eq] .tabs')
    art(genre)
    genre.press('Space')
    expect(genre).to_have_attribute('aria-pressed','true')
    art(genre, selected=True, indicator='[data-local-menu=eq] .tabs')
    eq.locator('button.pick').first.click()
    expect(eq.locator('button.pick').first).to_have_attribute('aria-pressed','true')
    eq_trigger.click()
    expect(eq).to_have_count(0)
    print(f'{mode}/{preset} {zoom*100:.0f}%: Mix/Mood/Speed/EQ, focus, selection, 18.5px Classic heart with 34px hitbox', flush=True)

    if preset == 'crimson' and zoom == 1.25:
        page.set_viewport_size({'width': 890, 'height': 850})
        page.evaluate("polish('dark','crimson',1.25,22,'de'); document.fonts.ready")
        page.locator('.hero .actions button[aria-haspopup=dialog]').nth(1).press('Enter')
        music = page.locator('[data-local-menu=wave]')
        expect(music).to_be_visible()
        for box in music.locator('fieldset button').all():
            art(box, selected=box.get_attribute('aria-pressed') == 'true')
        assert music.evaluate('e=>e.scrollWidth<=e.clientWidth+1')
        page.keyboard.press('Escape')
        expect(music).to_have_count(0)  # Wait for the existing inert outro before opening the other panel.
        page.emulate_media(forced_colors='active')
        page.locator('.hero .actions button[aria-haspopup=dialog]').first.press('Enter')
        mood = page.locator('[data-local-menu=wave]')
        expect(mood.locator('button[aria-pressed=true] svg.i-waveform')).to_be_visible()
        selected, unselected = mood.locator('button[aria-pressed=true]'), mood.locator('button[aria-pressed=false]').first
        assert selected.evaluate('e=>getComputedStyle(e).backgroundColor') != unselected.evaluate('e=>getComputedStyle(e).backgroundColor')
        print('Long localized labels at large font and forced colors passed.', flush=True)
    assert not errors, errors
    browser.close()


with sync_playwright() as pw:
    cases = [(m,p,z) for m,p in [('dark','neutral'),('light','neutral'),('dark','crimson')] for z in (.9,1.25)]
    if subset := os.environ.get('SONAR_CASE'):
        cases = [(m,p,z) for m,p,z in cases if f'{m}/{p}/{z}' == subset]
        assert cases, f'Unknown SONAR_CASE: {subset}'
    for mode, preset, zoom in cases:
        run_case(pw, mode, preset, zoom)
