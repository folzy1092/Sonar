"""A03. macOS, Swift 6 и ffmpeg. Настоящие AVQueuePlayer, KVO, AVAudioMix,
MTAudioProcessingTap и HLS только через loopback. Измеряется удержание ресурсов
при установке и снятии без play, нажатий и оценки слышимости.
"""
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import tempfile
import threading

root = Path(__file__).resolve().parents[1]
playback = root / "Sonar/Playback"
engine = (playback / "PlaybackEngine.swift").read_text()
tap = (playback / "AudioTap.swift").read_text()


def method(needle):
    start = engine.index(needle)
    return engine[start:engine.index('\n    }', start) + 6]


# Оригинальные attach, создание и финализация tap. Нет чтения реальных аудиоданных.
attach = tap[tap.index('enum AudioTap {'):tap.index('\n}', tap.index('enum AudioTap {')) + 2]
start = attach.index('            prepare: {')
end = attach.index('        // SDK', start)
attach = attach[:start] + '''            prepare: { _, _, _ in }, unprepare: { _ in },
            process: { tap, n, _, buffers, out, flags in
                if MTAudioProcessingTapGetSourceAudio(tap, n, buffers, flags, nil, out) != noErr { out.pointee = 0 }
            }
        )
''' + attach[end:]
probe = (root / 'scripts/test-blend-lifecycle.swift').read_text()
probe = probe.replace('// ATTACH', attach)
probe = probe.replace('// INSTALL', method('private func installBlendStandby('))
probe = probe.replace('// RELEASE', method('func release(_ deck:'))


class Media(SimpleHTTPRequestHandler):
    extensions_map = {'.m3u8': 'application/vnd.apple.mpegurl', '.ts': 'video/mp2t'}

    def log_message(self, *args):
        pass


with tempfile.TemporaryDirectory() as work:
    directory = Path(work)
    fixtures = directory / 'media'
    fixtures.mkdir()
    program = directory / 'Probe.swift'
    program.write_text(probe)
    exe = directory / 'lifecycle'
    subprocess.run(['swiftc', '-swift-version', '6', '-parse-as-library', str(program), '-o', str(exe)], check=True)
    wav = fixtures / 'stereo.wav'
    subprocess.run(['ffmpeg', '-loglevel', 'error', '-f', 'lavfi', '-i',
                    'aevalsrc=0.06*sin(2*PI*330*t)|0.04*sin(2*PI*550*t):s=48000:d=40', str(wav)], check=True)
    subprocess.run(['ffmpeg', '-loglevel', 'error', '-i', str(wav), '-t', '2', '-codec:a', 'aac', '-hls_time', '1',
                    '-hls_playlist_type', 'vod', str(fixtures / 'stream.m3u8')], check=True)
    with ThreadingHTTPServer(('127.0.0.1', 0), partial(Media, directory=fixtures)) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            subprocess.run([str(exe), f'http://127.0.0.1:{server.server_port}/stream.m3u8', str(wav)],
                           check=True, timeout=300)
        finally:
            server.shutdown()
            thread.join()
