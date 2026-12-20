"""Render two unapplied Home alternatives from the real component and identical offline fixtures."""
import argparse, io, os
from pathlib import Path
from PIL import Image
from playwright.sync_api import sync_playwright

parser=argparse.ArgumentParser()
parser.add_argument("output",type=Path)
opts=parser.parse_args()
opts.output.mkdir(parents=True,exist_ok=True)
base=os.getenv("SONAR_FIXTURE","http://127.0.0.1:5173").rstrip("/")
css="""
.hero,.block.lead { isolation:isolate; }
html[data-preview=A] :is(.hero,.block.pins),html[data-preview=B] .block.lead {
  background:var(--surface-1,var(--surface-0)); padding-inline:clamp(12px,2vw,24px); }
html[data-preview=A] .hero { border-radius:18px 18px 0 0; }
html[data-preview=A] .block.pins { border-radius:0 0 18px 18px; border-bottom:1px solid var(--card-line); padding-bottom:18px; }
html[data-preview=B] .hero h1 { font-size:clamp(32px,5.6cqi,64px); }
html[data-preview=B] .block.lead { padding-block:16px; border-radius:18px; }
"""
def lum(pixel):
    rgb=[(c/255/12.92 if c<=10 else ((c/255+.055)/1.055)**2.4) for c in pixel[:3]]
    return sum(c*k for c,k in zip(rgb,[.2126,.7152,.0722]))
with sync_playwright() as pw:
    browser=pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"),args=["--disable-gpu","--no-proxy-server"])
    page=browser.new_page(locale="ru-RU",reduced_motion="reduce")
    page.route("https://**",lambda route:route.abort())
    page.goto(base+"/tests/home-controls/fixture.html",wait_until="domcontentloaded",timeout=90000)
    page.locator(".hero .listen").wait_for(timeout=90000)
    page.evaluate("window.seedHome()")
    page.add_style_tag(content=css)
    page.evaluate("""async () => {
      const {mixes}=await import('/src/pages/mixes.svelte.ts')
      const {home}=await import('/src/pages/home-data.svelte.ts')
      const {settings}=await import('/src/lib/settings.svelte.ts')
      const names=['Море','Линии','Ночной эфир','Луна'], artists=['Север','Контур','Волна','Спектр']
      const tracks=home.recent.slice(0,4).map((t,i)=>({...t,title:names[i],artist:artists[i]}))
      mixes.capsule=tracks.slice(0,1);mixes.newTracks=tracks.slice(1,2);mixes.fresh=tracks.slice(2,3);mixes.like=tracks.slice(3)
      settings.set('tabs.pins',[{ref:'liked',title:'',cover:null},{ref:'wave',title:'',cover:null},{ref:'scpl:12',title:'В дороге',cover:null}])
    }""")
    page.locator('.mix').nth(3).wait_for()
    # The fixture has no personal catalog; preview album tiles are identical on both surfaces.
    page.evaluate("""() => {document.querySelectorAll('.mix .art').forEach((art,i)=>{
       const colors=[['#d98d58','#313d54'],['#578f8d','#242c43'],['#b58091','#382f4b'],['#889c56','#32423e']]
       const [a,b]=colors[i%colors.length];art.style.background='linear-gradient(130deg,'+b+' 33%,'+a+' 34%,'+a+' 56%,'+b+' 57%)'
       art.querySelector('.ph')?.style.setProperty('background','transparent')
    })}""")
    for theme in ['dark','light']:
        page.evaluate("t=>testTheme(t)",theme)
        for width in [1280,920]:
            page.set_viewport_size({"width":width,"height":1140})
            for variant in ["A","B"]:
                page.evaluate("v=>document.documentElement.dataset.preview=v",variant)
                page.evaluate("document.fonts.ready")
                page.wait_for_timeout(200)
                scroller=page.locator('main.card > .scroll')
                scroller.evaluate("e=>e.scrollTop=0")
                assert scroller.evaluate("e=>e.scrollWidth<=e.clientWidth+1")
                heading=page.locator(".hero h1")
                rendered=Image.open(io.BytesIO(heading.screenshot())).convert("RGB")
                heading.evaluate("e=>e.style.visibility='hidden'")
                # visibility:hidden makes Playwright omit the box; reserve it before hiding instead.
                box=heading.evaluate("e=>{const r=e.getBoundingClientRect();return {x:r.x,y:r.y,width:r.width,height:r.height}}")
                background=Image.open(io.BytesIO(page.screenshot(clip=box))).convert("RGB").resize(rendered.size)
                heading.evaluate("e=>e.style.removeProperty('visibility')")
                contrast=max((max(a,b)+.05)/(min(a,b)+.05) for a,b in
                             ((lum(f),lum(g)) for f,g in zip(rendered.getdata(),background.getdata())))
                assert contrast>=3, (theme,width,variant,contrast)
                name=f"Home-{variant}-{theme}-{width}.png"
                scroller.screenshot(path=str(opts.output/name))
                print(name, "heading contrast",round(contrast,2))
    browser.close()
