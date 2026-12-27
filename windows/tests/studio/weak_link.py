"""O06. Реальный дек Helium, WAV с тишиной по локальному HTTP. Окно выдачи общее с фоновой очередью."""
import io
import os
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5274')
assert urlsplit(base).hostname == '127.0.0.1'
wav = io.BytesIO()
with wave.open(wav, 'wb') as file:
    file.setparams((1, 2, 16000, 0, 'NONE', ''))
    file.writeframes(bytes(32000 * 18))
data = wav.getvalue()
yielded, resumed = Event(), Event()
pressure = []


class Channel(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        assert self.path == '/audio.wav'
        self.send_response(200)
        self.send_header('Content-Type', 'audio/wav')
        self.send_header('Access-Control-Allow-Origin', base)
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        # Канал 64 КБ/с. Пока две фоновые передачи занимают оба слота, звуку
        # достаётся лишь заголовок. После восстановления остаётся один фоновый слот.
        self.wfile.write(data[:44])
        if not yielded.wait(12):
            return
        pos = 44
        try:
            while pos < len(data):
                chunk = 2000 if resumed.is_set() else 3200
                self.wfile.write(data[pos:pos + chunk])
                pos += chunk
                time.sleep(0.05)
        except (BrokenPipeError, ConnectionResetError):
            pass


def signal(hold):
    pressure.append((hold, time.monotonic()))
    if hold:
        yielded.set()
    elif yielded.is_set():
        resumed.set()


with ThreadingHTTPServer(('127.0.0.1', 0), Channel) as server, sync_playwright() as pw:
    Thread(target=server.serve_forever, daemon=True).start()
    url = 'http://127.0.0.1:%s/audio.wav' % server.server_port
    browser = pw.chromium.launch(executable_path=os.environ.get('SONAR_CHROMIUM'), args=['--mute-audio'])
    page = browser.new_page()
    page.set_default_timeout(25000)
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.route('**/*', lambda r: r.continue_() if r.request.url == url or r.request.url.startswith((base+'/', 'data:', 'blob:')) else r.abort())
    page.expose_function('priority', signal)
    page.goto(base + '/tests/studio/lists.html', wait_until='commit')
    page.wait_for_function('window.listFixture && window.fixture?.settings.loaded && fixture.player.media')
    page.evaluate("""url => {
        const p=fixture.player, a=p.media
        for(const key of ['play','pause','seek','toggle']) delete p[key]
        p.tracks=[{ref:'local:probe',title:'Probe',artist:'Sonar',artists:[],duration_ms:18000,available:true}]
        p.entryIds=[1]; p.pos=0; p.order=[0]
        p.rateSource={el:a,ref:p.current.ref}
        window.events=[]
        window.stopPressure=listFixture.watchDownloadPressure(p, hold=>window.priority(hold))
        for(const e of ['playing','waiting','pause','error']) a.addEventListener(e,()=>events.push([e,a.currentTime]))
        a.muted=true
        a.src=url
        void a.play()
    }""", url)
    try:
        page.wait_for_function('fixture.player.media.currentTime >= 5')
        assert yielded.is_set() and resumed.is_set(), pressure
        assert [x[0] for x in pressure] == [False, True, False], pressure
        assert not errors, errors
    finally:
        print('timing', [(v, round(t-pressure[0][1],3)) for v,t in pressure], page.evaluate('events'))
        page.evaluate('stopPressure();fixture.player.media.pause()')
        browser.close()
        server.shutdown()
