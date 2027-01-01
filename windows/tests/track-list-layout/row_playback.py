"""Проверка запуска трека после выделения заголовка в настоящем PlaylistPage.

Из windows запусти npm run dev, затем python tests/track-list-layout/row_playback.py.
SONAR_CHROMIUM и SONAR_FIXTURE позволяют указать браузер и адрес фикстуры.
"""
import os
import re
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright


base = os.environ.get('SONAR_FIXTURE', 'http://127.0.0.1:5173').rstrip('/')
assert urlsplit(base).hostname in ('127.0.0.1', 'localhost', '::1')
with sync_playwright() as pw:
    browser = pw.chromium.launch(
        executable_path=os.environ.get('SONAR_CHROMIUM'),
        args=['--disable-gpu', '--mute-audio'],
    )
    page = browser.new_page(viewport={'width': 1280, 'height': 720})
    outside = re.compile(rf'^(?!(?:{re.escape(base)}/|data:|blob:))')
    page.route(outside, lambda route: route.abort())
    page.goto(base + '/tests/track-list-layout/fixture.html?mode=playlist', wait_until='commit', timeout=90000)

    rows = page.locator('[data-track-row]')
    expect(rows).to_have_count(4, timeout=120000)
    page.evaluate("""async () => {
        const { player } = await import('/src/player/player.svelte.ts')
        window.starts = []
        player.playList = async (rows, index, context) => {
            starts.push([rows[index].ref, rows[index].item_id, context])
        }
    }""")
    rows.nth(1).locator('.art').click()
    assert page.evaluate('starts') == [['sc:2', '1', 'playlist:pl_fixture']]

    heading = page.locator('h1.selectable')
    box = heading.bounding_box()
    y = box['y'] + box['height'] / 2
    page.mouse.move(box['x'] + 2, y)
    page.mouse.down()
    page.mouse.move(box['x'] + 50, y, steps=8)
    page.mouse.up()
    assert page.evaluate('getSelection().toString()'), 'Не удалось выделить заголовок мышью'

    rows.nth(2).locator('.art').click()
    assert page.evaluate('starts.at(-1)') == ['sc:3', '2', 'playlist:pl_fixture']
    rows.nth(3).locator('.title').click()
    rows.nth(1).press('Enter')
    assert page.evaluate('starts') == [
        ['sc:2', '1', 'playlist:pl_fixture'],
        ['sc:3', '2', 'playlist:pl_fixture'],
        ['sc:4', '3', 'playlist:pl_fixture'],
        ['sc:2', '1', 'playlist:pl_fixture'],
    ]
    assert page.evaluate('getSelection().toString()'), 'Запуск трека не должен сбрасывать выделение'
    print('PASS: обложка, название и Enter запускают выбранное вхождение при выделенном заголовке.')
