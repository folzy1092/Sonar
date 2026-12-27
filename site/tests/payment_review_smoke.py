"""Форма и возврат с оплаты. Только тестовые ответы в изолированном браузере."""
import mimetypes
import os
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

DIST = Path(os.environ.get('SONAR_SITE_DIST', Path(__file__).resolve().parents[1] / 'dist')).resolve()
ORIGIN = 'https://sonar.test'
ORDER = 'p_abcdefghijklmnopqrstuv'


def check(browser):
    page = browser.new_page(viewport={'width': 375, 'height': 812}, reduced_motion='reduce')
    errors, reads, writes, external = [], [], [], []
    page.on('pageerror', lambda error: errors.append(str(error)))
    mode = 'off'
    order = 'pending'
    returned_id = ORDER
    until = 4102444800000
    methods = [{'id': 2, 'key': 'sbp'}, {'id': 3, 'key': 'unknown'}]
    user = 'first'
    # Только для теста длинного ожидания. Число попыток и обработка настоящего ответа не меняются.
    page.add_init_script("""{
      const defer = window.setTimeout
      window.setTimeout = (fn, ms, ...args) => defer(fn, ms === 3000 ? 15 : ms, ...args)
    }""")

    def handle(route):
        request = route.request
        url = urlsplit(request.url)
        if url.hostname != 'sonar.test':
            if request.is_navigation_request():
                external.append(request.url)
            return route.abort()
        if url.path == '/api/config':
            return route.fulfill(status=503 if mode == '503' else 200, json={'payments': {
                'enabled': mode != 'off', 'methods': methods[1:] if mode == 'unsupported' else methods}})
        if url.path in ('/api/web/me', '/api/web/profile'):
            return route.fulfill(json={'user': {'id': user, 'username': user, 'display_name': user}})
        if url.path.startswith('/api/pay/orders/'):
            reads.append((request.method, url.path))
            return route.fulfill(json={'id': returned_id, 'status': order, 'username': 'demo', 'deep_until': until})
        if url.path == '/api/pay/orders':
            writes.append(route)
            return
        if url.path.startswith('/api/'):
            return route.fulfill(json={})
        file = (DIST / url.path.lstrip('/')).resolve()
        if file.is_dir():
            file /= 'index.html'
        if DIST not in file.parents or not file.is_file():
            return route.fulfill(status=404)
        return route.fulfill(path=file, content_type=mimetypes.guess_type(str(file))[0])

    def next_order():
        # Событие request может опередить перехват route на один оборот цикла.
        for _ in range(200):
            if writes:
                return writes.pop(0)
            page.wait_for_timeout(10)
        raise AssertionError("Не перехвачен заказ")

    page.route('**/*', handle)
    pay = page.locator('[data-pay-btn]')
    agree = page.locator('[data-agree]')
    result = page.locator('[data-pay-result]')
    retry = page.locator('[data-pay-recheck]')
    choose = page.locator('[data-pay-new]')
    form = page.locator('[data-pay-form]')
    url = ORIGIN + '/pay/?u=demo&period=1m'
    try:
        for mode in ('off', 'unsupported', '503'):
            with page.expect_response('**/api/config'):
                page.goto(url + "&case=" + mode)
            if mode == 'off':
                page.locator('[data-cookie-ok]').click()
            expect(pay).to_be_disabled()
            expect(agree).to_be_disabled()
            expect(page.locator('[data-pay-soon]')).to_contain_text('нет доступных способов оплаты')
            expect(page.locator('input[name="method"]:enabled')).to_have_count(0)
        mode = 'on'
        page.goto(url)
        expect(page.locator('[data-pay-review]')).to_be_visible()
        expect(page.locator('[data-review-total]')).to_have_text('150 ₽')
        expect(page.locator('[data-review-selection]')).to_contain_text('СБП')
        expect(page.locator('[data-review-account]')).to_contain_text('@demo')
        expect(page.locator('[data-method="crypto"]')).to_be_hidden()
        expect(page.locator('[data-method="crypto"] input')).to_be_disabled()
        expect(pay).to_be_disabled()
        page.locator('label:has(input[name="period"][value="3m"])').click()
        expect(page.locator('[data-review-total]')).not_to_have_text('150 ₽')
        assert page.locator('[data-review-total]').inner_text() == page.locator('[data-sum-total]').first.inner_text()
        agree.check()
        expect(pay).to_be_enabled()
        with page.expect_request('**/api/pay/orders'):
            pay.click()
        expect(pay).to_be_disabled()
        expect(agree).to_be_disabled()
        expect(page.locator('[data-user]')).to_be_disabled()
        first = next_order()
        attempt = first.request.post_data_json["checkout_id"]
        first.fulfill(status=502, json={'error': {'code': 'provider_error'}})
        expect(pay).to_be_enabled()
        expect(page.locator('[data-pay-error]')).to_be_visible()

        expect(page.locator('[data-pay-error]')).to_contain_text('Касса не подтвердила заказ')
        with page.expect_request('**/api/pay/orders'):
            pay.click()
        recovered = next_order()
        assert recovered.request.post_data_json["checkout_id"] == attempt
        recovered.fulfill(status=409, json={'error': {'code': 'checkout_exists'}})
        expect(page.locator('[data-pay-error]')).to_contain_text('Заказ уже отправлен')
        page.locator('label:has(input[name="period"][value="1m"])').click()
        agree.check()
        with page.expect_request('**/api/pay/orders'):
            pay.click()
        fresh = next_order()
        original = attempt
        attempt = fresh.request.post_data_json['checkout_id']
        assert attempt != original
        # Тестовый возврат на локальную страницу, без внешней навигации.
        fresh.fulfill(status=201, json={'url': url + '&order=' + ORDER, 'order_id': ORDER})
        page.wait_for_url(url + '&order=' + ORDER)
        assert attempt in page.evaluate("JSON.stringify(sessionStorage)")
        expect(result).to_have_attribute('data-state', 'pending')
        expect(form).to_be_hidden()
        expect(pay).to_be_disabled()
        expect(choose).to_be_hidden()
        expect(retry).to_be_visible(timeout=12000)
        assert len(reads) == 40 and not writes
        expect(result).to_contain_text('не заплатить дважды')
        returned_id = 'p_foreignabcdefghijklmnop'
        order = 'paid'
        retry.click()
        expect(result).to_have_attribute('data-state', 'unknown')
        expect(choose).to_be_hidden()
        assert attempt in page.evaluate("JSON.stringify(sessionStorage)")
        returned_id = ORDER
        order = 'disputed'
        retry.click()
        expect(result).to_have_attribute('data-state', 'disputed')
        expect(result).to_contain_text('Платёж оспорен')
        expect(choose).to_be_hidden()
        assert attempt in page.evaluate("JSON.stringify(sessionStorage)")
        order = 'failed'
        retry.click()
        expect(result).to_have_attribute('data-state', 'failed')
        page.wait_for_function("attempt=>!JSON.stringify(sessionStorage).includes(attempt)", arg=attempt)
        assert original in page.evaluate("JSON.stringify(sessionStorage)")
        expect(choose).to_be_visible()
        expect(retry).to_be_visible()
        order = 'paid'
        until = 1
        retry.click()
        expect(result).to_have_attribute('data-state', 'receipt')
        expect(result).to_contain_text('Заказ оплачен')
        until = 4102444800000
        retry.click()
        expect(result).to_have_attribute('data-state', 'paid')
        expect(result).to_contain_text('@demo')
        expect(retry).to_be_hidden()
        assert reads == [('GET', '/api/pay/orders/' + ORDER)] * 45
        assert not writes
        choose.click()
        expect(form).to_be_visible()
        assert not agree.is_checked() and ORDER not in page.url

        # Запоздалый ответ старого кабинета не открывает оплату после смены владельца.
        page.goto(ORIGIN + '/account/#subscription')
        page.locator('[data-sub-agree]').check()
        with page.expect_request('**/api/pay/orders'):
            page.locator('[data-sub-pay]').click()
        expect(page.locator('[data-sub-agree]')).to_be_disabled()
        user = 'second'
        page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
        expect(page.locator('[data-name]')).to_have_text('second')
        expect(page.locator('[data-sub-payto]')).to_contain_text('@second')
        next_order().fulfill(json={'url': 'https://mock-checkout.invalid/old'})
        page.wait_for_timeout(300)
        assert not writes and not external and not errors
        assert page.url.startswith(ORIGIN + '/account/')
    finally:
        page.close()


if __name__ == '__main__':
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.getenv('SONAR_CHROMIUM'), args=['--mute-audio'])
        check(browser)
        browser.close()
    print('Payment review, unavailable methods, 40 attempts, rejection, delayed success and changed owner OK')
