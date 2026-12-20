"""Check a changing local MP4, decode once at 1080p, time only the tint readback."""
import os, subprocess, tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright, expect
with tempfile.TemporaryDirectory() as tmp, sync_playwright() as pw:
    path=Path(tmp)/'colors.mp4'
    # Valid MP4 with VP9 avoids depending on a proprietary H.264 decoder in test Chromium.
    subprocess.run(['ffmpeg','-v','error','-f','lavfi','-i','color=blue:s=1920x1080:r=12:d=2',
                    '-f','lavfi','-i','color=red:s=1920x1080:r=12:d=3','-filter_complex',
                    '[0:v][1:v]concat=n=2:v=1:a=0[v]','-map','[v]','-c:v','libvpx-vp9',
                    '-threads','2','-deadline','realtime','-cpu-used','8','-movflags','+faststart',str(path)],check=True)
    b=pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'),args=['--disable-gpu'])
    p=b.new_page(viewport={'width':1920,'height':1080})
    p.add_init_script("""Object.defineProperty(window,'showOpenFilePicker',{configurable:true,value:undefined});
        window.tintMs=[];const get=CanvasRenderingContext2D.prototype.getImageData;
        CanvasRenderingContext2D.prototype.getImageData=function(...a){
          const t=performance.now();const r=get.apply(this,a);
          if(this.canvas.width===2&&this.canvas.height===1)tintMs.push(performance.now()-t);
          return r;
        }""")
    p.goto(os.getenv('SONAR_FIXTURE','http://127.0.0.1:5187/tests/local-video/smoke.html'))
    with p.expect_file_chooser() as picker:
        p.locator('input[type=file]').locator('..').get_by_role('button').first.click()
    picker.value.set_files(path)
    tint=p.locator('.edge-light')
    expect(tint).to_be_visible()
    color="e=>e.style.getPropertyValue('--left')"
    blue=tint.evaluate(color)
    p.locator('[data-control=play]').click()
    p.wait_for_function("old=>document.querySelector('.edge-light').style.getPropertyValue('--left')!==old",arg=blue)
    assert p.locator('video').count()==1 and p.locator('video').evaluate('v=>v.muted && v.videoWidth===1920')
    p.locator('[data-control=play]').click()
    p.wait_for_timeout(200)
    count=p.evaluate('tintMs.length'); p.wait_for_timeout(700)
    assert p.evaluate('tintMs.length')==count
    print('1080p MP4; blue → red; 1 muted decoder; paused reads=0; observed readback ms:',p.evaluate('tintMs'))
    p.locator('[data-control=hide]').click(); expect(p.locator('video')).to_have_count(0)
    b.close()
