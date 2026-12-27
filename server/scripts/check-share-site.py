"""W03 и R08. Реальная сборка сайта и TestClient без сетевых запросов или аккаунта владельца."""
import os
import sys
import tempfile
from pathlib import Path
from urllib.parse import urlsplit

from fastapi.testclient import TestClient
from playwright.sync_api import expect, sync_playwright

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from sonar.config import Settings
from sonar.db import connect
from sonar.web import create_app


def check():
    with tempfile.TemporaryDirectory() as tmp, sync_playwright() as pw:
        db = connect(":memory:")
        app = create_app(db, Settings(data_dir=Path(tmp)), site=ROOT.parent / "site/dist")
        client = TestClient(app, base_url="http://testserver")
        token = client.post("/api/auth/register", json={
            "login": "studio_test", "password": "studio-only-123",
            "device": {"id": "test1", "name": "PC", "platform": "windows"},
        }).json()["session"]
        headers = {"Authorization": "Bearer " + token}
        raw = {"kind": "playlist", "name": "Название стенда", "source": "pl:q",
               "tracks": [{"ref": "sc:123", "title": "Сигнал стенда", "artist": "Исполнитель стенда"}]}
        code = client.post("/api/share", headers=headers, json=raw).json()["code"]
        path = "/api/share/p/" + code
        browser = pw.chromium.launch(executable_path=os.environ.get("SONAR_CHROMIUM"), args=["--mute-audio"])
        page = browser.new_page(viewport={"width": 360, "height": 800}, reduced_motion="reduce")
        page.clock.install()
        methods = []

        def forward(route):
            url = urlsplit(route.request.url)
            if url.hostname != "testserver" or route.request.method not in ("HEAD", "GET"):
                return route.abort()
            if url.path == path:
                methods.append(route.request.method)
            r = client.request(route.request.method, url.path)
            return route.fulfill(status=r.status_code, body=r.content, content_type=r.headers.get("content-type", "text/plain"))

        page.route("**/*", forward)
        page.add_init_script("sessionStorage.setItem('sonar-open','1')")
        page.goto("http://testserver/p/" + code)
        expect(page.locator("[data-title]")).to_have_text(raw["name"])
        assert client.delete(path, headers=headers).status_code == 200
        page.clock.fast_forward(61_000)
        expect(page.locator('[data-denied="closed"]')).to_be_visible()
        assert methods == ["GET", "HEAD", "GET"], methods
        for url in (None, "http://testserver/en/p/" + code):
            if url:
                assert page.goto(url).status == 403
                expect(page.locator('[data-denied="closed"]')).to_be_visible()
            assert not any(value in page.content() for value in ("стенда", "studio_test"))
            assert page.locator("iframe, [data-backdrop][src], [data-rows] li, [data-open][href]").count() == 0
        browser.close()
        client.close()
        db.close()
        print("PASS W03/R08 GET → HEAD → GET, отзыв на открытой странице и повторное открытие")


if __name__ == "__main__":
    check()
