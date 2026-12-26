"""Run after `npm run build` in site/. Local-only Chromium checks for support issues #8 and #11."""
import asyncio
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlparse

from playwright.async_api import async_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / 'dist').resolve()
ORIGIN = 'https://sonar.test'
NOW = 1_798_000_000_000


def ticket(i):
    return dict(id=i, kind='support', topic='question', platform='web', status='waiting',
                created_at=NOW, updated_at=NOW, preview=f'Ticket {i}', last_message_id=i,
                messages=[dict(id=i, author='user', text=f'Message {i}', created_at=NOW, files=[])])


async def check(browser, status):
    page = await browser.new_page(viewport={'width': 1280, 'height': 850}, service_workers='block')
    started, release = asyncio.Event(), asyncio.Event()
    second_posts = []

    async def serve(route):
        u = urlparse(route.request.url)
        if u.hostname != 'sonar.test':
            return await route.abort()
        p = u.path
        if p == '/api/web/support/tickets/1/messages':
            started.set()
            await release.wait()
            return await route.fulfill(status=status, json={} if status < 400 else {'error': {'code': 'closed'}})
        if p == '/api/web/support/tickets/2/messages':
            second_posts.append(route.request.post_data_json)
            return await route.fulfill(status=201, json={})
        if p == '/api/web/support/uploads':
            return await route.fulfill(status=201, json={'id': 'test-file', 'name': 'draft.png', 'mime': 'image/png', 'size': 3})
        if p == '/api/web/support/tickets':
            return await route.fulfill(json={'items': [ticket(1), ticket(2)], 'next_before': None})
        if p in {'/api/web/support/tickets/1', '/api/web/support/tickets/2'}:
            if status is None and p.endswith('/1'):
                started.set()
                await release.wait()
            return await route.fulfill(json=ticket(int(p[-1])))
        # Кабинет пропускает к обращениям только после корректного ответа /me.
        if p in ('/api/web/me', '/api/web/profile'):
            return await route.fulfill(json={'user': {'username': 'support-fixture'}})
        if p.startswith('/api/'):
            return await route.fulfill(json={})
        f = (DIST / p.lstrip('/')).resolve()
        if f.is_dir():
            f = f / 'index.html'
        if DIST not in f.parents or not f.is_file():
            return await route.fulfill(status=404, body='')
        return await route.fulfill(path=f, content_type=mimetypes.guess_type(str(f))[0] or 'application/octet-stream')

    await page.route('**/*', serve)
    try:
        await page.goto(ORIGIN + '/account/#support/1', wait_until='domcontentloaded')
        if status is None:
            # The GET finishes after changing cabinet tabs. Invisible content is not a read receipt.
            await asyncio.wait_for(started.wait(), 5)
            await page.locator('[data-tab="profile"]').click()
            await expect(page.locator('[data-panel="support"]')).to_be_hidden()
            release.set()
            await expect(page.locator('[data-sup-msgs]')).to_contain_text('Message 1')
            seen = "!!JSON.parse(localStorage.getItem('sonar.support.seen')).seen['1']"
            assert not await page.evaluate(seen), 'hidden ticket was marked as seen'
            await page.locator('[data-tab="support"]').click()
            await page.locator('[data-sup-msgs]').scroll_into_view_if_needed()
            await expect(page.locator('[data-sup-msgs]')).to_be_visible()
            await page.wait_for_function(seen, timeout=3000)
            return
        reply = page.locator('[data-sup-reply]')
        body, send = reply.locator('textarea'), page.locator('[data-sup-reply-submit]')
        await expect(page.locator('[data-sup-msgs]')).to_contain_text('Message 1')
        await body.fill('Reply in A')
        await send.click()
        await asyncio.wait_for(started.wait(), 5)
        await page.evaluate("location.hash = 'support/2'")
        await expect(page.locator('[data-sup-msgs]')).to_contain_text('Message 2')
        await body.fill('Draft in B')
        async with page.expect_response('**/support/uploads'):
            await reply.locator('input[type=file]').set_input_files({'name': 'draft.png', 'mimeType': 'image/png', 'buffer': b'abc'})
        async with page.expect_response('**/tickets/1/messages') as sent:
            release.set()
        await (await sent.value).body()
        await page.evaluate('new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))')
        await expect(body).to_have_value('Draft in B')
        await expect(reply.locator('.up__item')).to_contain_text('draft.png')
        await expect(page.locator('[data-sup-reply-error]')).to_have_text('')
        await expect(page.locator('[data-sup-msgs]')).to_contain_text('Message 2')
        async with page.expect_response('**/tickets/2/messages'):
            await send.click()
        assert second_posts == [{'text': 'Draft in B', 'files': ['test-file']}]
    finally:
        release.set()
        await page.close()


async def main():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), headless=True)
        for status in (None, 201, 409):
            await check(browser, status)
        await browser.close()
    print('PASS: visibility of incoming replies and both stale-POST outcomes')


if __name__ == '__main__':
    asyncio.run(main())
