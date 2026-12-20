"""Render real variant A from Home with the production CSS and an offline sample catalog."""
import argparse
import io
import os
from datetime import datetime
from pathlib import Path
from PIL import Image
from playwright.sync_api import sync_playwright

parser=argparse.ArgumentParser()
parser.add_argument('output',type=Path)
opts=parser.parse_args()
opts.output.mkdir(parents=True,exist_ok=True)
base=os.getenv('SONAR_FIXTURE','http://127.0.0.1:5173').rstrip('/')

def lum(rgb):
    return sum(k*(c/255/12.92 if c<=10 else ((c/255+.055)/1.055)**2.4) for c,k in zip(rgb,[.2126,.7152,.0722]))

def rendered_contrast(page, locator):
    rendered=Image.open(io.BytesIO(locator.screenshot())).convert('RGB')
    box=locator.bounding_box()
    locator.evaluate("e=>e.style.visibility='hidden'")
    background=Image.open(io.BytesIO(page.screenshot(clip=box))).convert('RGB').resize(rendered.size)
    locator.evaluate("e=>e.style.removeProperty('visibility')")
    return max((max(a,b)+.05)/(min(a,b)+.05) for a,b in
               ((lum(f),lum(g)) for f,g in zip(rendered.getdata(),background.getdata())))

with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu','--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost'])
    page=browser.new_page(locale='ru-RU',timezone_id='UTC',reduced_motion='reduce')
    page.clock.set_fixed_time(datetime.fromisoformat('2026-12-20T14:00:00+00:00'))
    page.goto(base+'/tests/home-controls/fixture.html',wait_until='commit',timeout=90000)
    page.locator('.hero .listen').wait_for(timeout=90000)
    page.evaluate('seedHome().then(()=>{sampleHome(); testPins(3)})')
    page.locator('.mix').nth(3).wait_for()
    queue=page.locator('.player-slot').get_by_role('button',name='Очередь',exact=True)
    for theme in ['dark','light']:
        page.evaluate('v=>testTheme(v)',theme)
        for width,height,n in [(1297,820,1),(1297,820,2),(1297,820,3),(1500,920,3),(1280,920,3),(920,920,3)]:
            page.evaluate('n=>testPins(n)', n)
            page.set_viewport_size(dict(width=width,height=height))
            for state in ['closed','open'] if width!=1297 else ['closed']:
                if state=='open': queue.click()
                page.evaluate('document.fonts.ready')
                page.wait_for_function('[document.querySelector("main.card > .scroll"), ...document.querySelectorAll(".pins li")].every(e=>e.getAnimations().every(a=>a.playState==="finished"))')
                page.locator('main.card > .scroll').evaluate('e=>e.scrollTop=0')
                name=f'Home-A-{theme}-{width}-{n}pins-{state}.png'
                page.screenshot(path=str(opts.output/name))
                if width==1297:
                    measurements=[rendered_contrast(page,page.locator(selector)) for selector in ('.hero h1 em','.hero .kind','.resume-main b','.resume-main small')]
                    assert min(measurements)>=4.5, (theme, name, measurements)
                    print(name, 'nick, Mix label, resume label, detail contrast:', *(f'{value:.2f}' for value in measurements))
                else: print(name)
                if state=='open': queue.click()
    browser.close()
