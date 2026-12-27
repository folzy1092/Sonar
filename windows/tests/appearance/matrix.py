"""Размеры, доступные имена, контраст и фокус в семи встроенных оформлениях."""
from playwright.sync_api import expect

STYLES = ['classic','sonar','echo','signal','edge','tactile','monolith']
SIZES = [(1280,720),(1340,1240),(1240,900),(1920,1080)]
CONTRAST = """el=>{
    const c = document.createElement('canvas')
    c.width=c.height=1
    const ctx = c.getContext('2d',{willReadFrequently:true})
    const lum = color=>{
        ctx.fillStyle=color
        ctx.fillRect(0,0,1,1)
        const rgb=[...ctx.getImageData(0,0,1,1).data].slice(0,3)
        return rgb.reduce((v,x,i)=>{
            const f=x/255
            return v+[.2126,.7152,.0722][i]*(f<=.04045?f/12.92:((f+.055)/1.055)**2.4)
        },0)
    }
    const ratio = (a,b)=>(Math.max(a,b)+.05)/(Math.min(a,b)+.05)
    const style = getComputedStyle(el)
    // Неактивная опция прозрачна. Сначала рисуем фон списка, затем саму опцию.
    const list = lum(getComputedStyle(el.closest('[role=listbox]')).backgroundColor)
    const bg = lum(style.backgroundColor)
    return [ratio(bg,lum(style.color)),ratio(list,lum(style.outlineColor))]
}"""


def matrix(page,out):
    tests=[]
    for i, style in enumerate(STYLES):
        for j, mode in enumerate(('light','dark')):
            w,h = SIZES[(i+j)%len(SIZES)]
            page.set_viewport_size({'width':w,'height':h})
            page.emulate_media(reduced_motion='reduce' if j else 'no-preference')
            page.evaluate("""([style,mode,j])=>{
                const {settings:s,player:p,theme,settingsPanel} = audit
                const img = document.createElement('canvas'),ctx = img.getContext('2d')
                img.width=img.height=200
                ctx.fillStyle = j?'#18538a':'#ad4329'
                ctx.fillRect(0,0,200,200)
                ctx.fillStyle = j?'#0acdef':'#f9aa16'
                ctx.fillRect(45,50,65,50)
                p.tracks=[{ref:'sc:100',title:'Проверка',artist:'Sonar',artists:[],available:true,cover_url:img.toDataURL(),duration_ms:120000}]
                p.order=[0]
                p.pos=0
                s.set('appearance.animations',!!j)
                s.set('appearance.font_size',j?16:18)
                s.set('appearance.mode',mode)
                s.set('appearance.cover_theme',true)
                s.set('general.language',j?'de':'ru')
                theme.applyStyle(style)
                settingsPanel.show('interface','style')
            }""",[style,mode,j])
            page.wait_for_function('!!audit.theme.accent')
            trigger = page.locator('.panel.open button[aria-haspopup=listbox]').first
            trigger.scroll_into_view_if_needed()
            trigger.press('Enter')
            focus = page.locator('.panel.open [role=option]:focus')
            expect(focus).to_be_visible()
            focus.press('End')
            page.wait_for_timeout(400)
            expect(focus).to_be_in_viewport(ratio=.97)
            box = page.locator('.panel.open [role=listbox]')
            assert box.evaluate("e=>e.scrollWidth<=e.clientWidth+1")
            assert focus.evaluate("""e=>{const b=e.getBoundingClientRect(),st=getComputedStyle(e)
                return b.width>=24 && b.height>=24 && st.outlineStyle!=='none' &&
                  !/transform|scale|all/.test(st.transitionProperty) &&
                  e.contains(document.elementFromPoint(b.x+b.width/2,b.y+b.height/2))}""")
            active = page.evaluate("""()=>document.documentElement.dataset.surface""")
            assert active == ('monolith' if style=='sonar' else style)
            text,ring = focus.evaluate(CONTRAST)
            tests.append((style,mode,w,h,round(text,2),round(ring,2)))
            print(tests[-1])
            if i<2:
                page.screenshot(path=out/f'{style}-{mode}.png')
            page.keyboard.press('Escape')
            expect(trigger).to_be_focused()
    assert all(t>=4.5 and r>=3 for *_,t,r in tests)
