"""After npm run build, switch users on one /account page with old requests in flight."""
import asyncio
import mimetypes
import os
import time
from pathlib import Path
from urllib.parse import urlparse

from playwright.async_api import async_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / 'dist').resolve()


async def check(browser, status):
    page = await browser.new_page(viewport={'width': 1280, 'height': 850}, service_workers='block')
    user = 'first'
    pending = {name: asyncio.Event() for name in ('purchases', 'api-key', 'support/tickets')}
    release = asyncio.Event()
    unexpected = []

    async def serve(route):
        nonlocal user
        u = urlparse(route.request.url)
        if u.hostname != 'sonar.test':
            return await route.abort()
        if u.path.startswith('/api/'):
            path = u.path.removeprefix('/api/web/')
            if path == 'login':
                user = 'second'
            if path in ('me', 'profile'):
                subscription = dict(deep=True, via='own', plan='echo', until=int(time.time() * 1000) + 86400000)
                return await route.fulfill(json={'user': {'username': user,
                    'subscription': subscription if user == 'first' else {'deep': False}}})
            if path == 'support/tickets' and route.request.method == 'GET':
                return await route.fulfill(json={'items': []})
            if path in pending and user == 'first':
                pending[path].set()
                await release.wait()
                value = {'purchases': {'items': []}, 'api-key': {'key': 'fixture-first'}, 'support/tickets': {'id': 71}}
                return await route.fulfill(status=status, json=value[path] if status == 200 else {})
            if path.startswith('support/tickets/'):
                unexpected.append(path)
            if path == 'purchases':
                return await route.fulfill(json={'items': [dict(id='second', kind='order', plan='pod', months=1,
                    amount=425, currency='RUB', method='sbp', status='paid', created_at=1798000000000)]})
            return await route.fulfill(json={})
        f = (DIST / u.path.lstrip('/')).resolve()
        if f.is_dir():
            f /= 'index.html'
        if DIST not in f.parents or not f.is_file():
            return await route.fulfill(status=404, body='')
        return await route.fulfill(path=f, content_type=mimetypes.guess_type(str(f))[0] or 'application/octet-stream')

    async def draft(text):
        await page.locator('[data-sup-new]:visible').first.click()
        await page.locator('[data-sup-kind=idea]').click()
        await page.locator('[data-sup-form] textarea').fill(text)

    await page.route('**/*', serve)
    try:
        await page.goto('https://sonar.test/account/')
        await expect(page.locator('[data-plan-line]')).to_contain_text('до ')
        await page.locator('[data-key-create]').click()
        await page.locator('[data-tab=support]').click()
        await draft('First suggestion')
        await page.locator('[data-sup-submit]').click()
        await asyncio.wait_for(asyncio.gather(*(event.wait() for event in pending.values())), 5)
        await page.locator('[data-logout]:visible').first.click()
        await page.locator('[data-login] [name=login]').fill('second')
        await page.locator('[data-login] [name=password]').fill('fixture-only')
        await page.locator('[data-login-submit]').click()
        await expect(page.locator('[data-stat-nick]')).to_have_text('@second')
        await expect(page.locator('[data-pur-list]')).to_contain_text('425')
        await draft('Draft for second user')
        async with page.expect_response('**/api-key') as key, page.expect_response('**/support/tickets') as ticket, \
                page.expect_response('**/purchases?*') as purchases:
            release.set()
        for response in (key, ticket, purchases):
            await (await response.value).body()
        await page.evaluate('new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))')
        await expect(page.locator('[data-view=app]')).to_be_visible()
        await expect(page.locator('[data-pur-list]')).to_contain_text('425')
        await expect(page.locator('[data-sup-form] textarea')).to_have_value('Draft for second user')
        await expect(page.locator('[data-sup-form-error]')).to_have_text('')
        await page.locator('[data-tab=profile]').click()
        # A paid order in history does not grant an active subscription.
        await expect(page.locator('[data-plan-line]')).to_have_text('Не подключена')
        await expect(page.locator('[data-key-create]')).to_be_visible()
        await expect(page.locator('[data-key-create]')).to_be_enabled()
        await expect(page.locator('[data-key-error]')).to_have_text('')
        assert not unexpected, unexpected
    finally:
        release.set()
        await page.close()


async def main():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), headless=True)
        for status in (200, 401, 503):
            await check(browser, status)
        await browser.close()
    print('PASS: late purchases, profile key and support responses after switching accounts')


if __name__ == '__main__':
    asyncio.run(main())
