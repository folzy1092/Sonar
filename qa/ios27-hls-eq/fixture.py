"""Generate and serve only original, unencrypted test tones. No input media URLs."""
import argparse
import re
import subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


def generate(directory):
    directory.mkdir(parents=True, exist_ok=True)
    subprocess.run([
        "ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
        "aevalsrc=0.075*sin(2*PI*250*t)+0.075*sin(2*PI*4000*t):s=48000:d=7.8",
        "-c:a", "aac", "-b:a", "96k", "-movflags", "+faststart", str(directory / "tones.m4a"),
    ], check=True)
    subprocess.run([
        "ffmpeg", "-nostdin", "-v", "error", "-y", "-i", str(directory / "tones.m4a"),
        "-c:a", "copy", "-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod",
        "-hls_segment_filename", str(directory / "segment%d.ts"), str(directory / "tones.m3u8"),
    ], check=True)
    load(directory)


def load(directory):
    formats = {
        "/tones.m3u8": "application/vnd.apple.mpegurl",
        "/tones.m4a": "audio/mp4",
        **{f"/segment{i}.ts": "video/mp2t" for i in range(4)},
    }
    contents = {
        name: (kind, (directory / name.removeprefix("/")).read_bytes())
        for name, kind in formats.items()
    }
    manifest = contents["/tones.m3u8"][1].decode()
    names = [line for line in manifest.splitlines() if not line.startswith("#") and line.strip()]
    durations = [float(duration) for duration in re.findall(r"^#EXTINF:([\d.]+),", manifest, re.M)]
    if (names != [f"segment{i}.ts" for i in range(4)] or len(durations) != 4
            or not all(1.7 < sec < 2.2 for sec in durations) or "#EXT-X-KEY" in manifest
            or "#EXT-X-ENDLIST" not in manifest or not all(body for _, body in contents.values())):
        raise ValueError("Expected exactly four unencrypted local VOD segments of about 2 seconds")
    return contents


def server(directory, address):
    contents = load(directory)

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.serve(write_body=True)

        def do_HEAD(self):
            self.serve(write_body=False)

        def serve(self, write_body):
            route = urlsplit(self.path).path
            if route not in contents:
                self.send_error(404)
                return
            mime, full = contents[route]
            start, end = 0, len(full) - 1
            byte_range = self.headers.get("Range")
            if byte_range is not None:
                match = re.fullmatch(r"bytes=([0-9]{1,10})-([0-9]{0,10})", byte_range)
                if match is None:
                    self.send_error(416)
                    return
                start = int(match[1])
                end = min(end, int(match[2])) if match[2] else end
                if end < start:
                    self.send_error(416)
                    return
            self.send_response(206 if byte_range is not None else 200)
            self.send_header("Content-Type", mime)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - start + 1))
            if byte_range is not None:
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(full)}")
            self.end_headers()
            if write_body:
                self.wfile.write(full[start:end + 1])

        def log_request(self, code="-", size="-"):
            route = urlsplit(self.path).path
            if route in contents:
                print(f"{self.command} {route} {code}", flush=True)

    return ThreadingHTTPServer(address, Handler)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["generate", "serve"])
    parser.add_argument("directory", type=Path)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18767)
    args = parser.parse_args()
    if args.command == "generate":
        generate(args.directory)
    else:
        with server(args.directory, (args.bind, args.port)) as http:
            print(f"FIXTURE_PORT={http.server_port}", flush=True)
            http.serve_forever()
