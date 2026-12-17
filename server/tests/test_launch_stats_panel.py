import re

from fastapi.testclient import TestClient
from sonar.db import now_ms
from sonar.events import Device
from test_admin_payments import site, _panel_helper
from test_launch_telemetry import add_build, event, store

URL = "/admin/launch-stats"
DAY = 86_400_000


def _add(con, build, os_major=11, platform="windows"):
    now = now_ms()
    add_build(con, platform=platform, build=int(build), version=f"1.0.1+{build}", tag=f"{platform}-v1.0.1+{build}")
    family = "windows_pc" if platform == "windows" else "iphone"
    start = event(occurred_at=now, build_id=build, os_major=os_major, platform=platform, device_family=family)
    store(con, [start], now, dev=Device("user-1", f"dev-{platform}", platform))


def _figure(html, label):
    """Число из карточки с подписью `label`."""
    found = re.search(r'<div class="label">' + re.escape(label) + r'</div>\s*<div class="figure[^"]*">([^<]*)</div>', html)
    assert found, label
    return found.group(1).strip()


def _daily(con, app_version, fingerprint, day=None, **over):
    """Строка закрытого дня с группой сбоев выше порогов показа (3 установки, 5 событий)."""
    row = dict(day=day if day is not None else now_ms() // DAY * DAY - DAY, platform="windows", build_id="1442",
               channel="release", os_major=11, device_family="windows_pc", category="native", starts=5, clean=0,
               crashes=5, unknown=0, installations=3, clean_installations=0, crashes_installations=3,
               unknown_installations=0, app_version=app_version, fingerprint=fingerprint)
    row.update(over)
    cols = ",".join(row)
    con.execute(f"INSERT INTO telemetry_launch_daily ({cols}) VALUES ({','.join('?' * len(row))})", tuple(row.values()))


def test_owner_sees_numbers_guest_and_helper_denied(site, con):
    for _ in range(3):
        _add(con, "1442", 11)
    guest = TestClient(site.app, base_url="http://testserver")
    assert guest.get(URL, follow_redirects=False).status_code in (302, 303)
    assert _panel_helper(site).get(URL, follow_redirects=False).status_code == 403
    page = site.owner.get(URL)
    assert page.status_code == 200
    assert _figure(page.text, "Старты") == "3"
    assert _figure(page.text, "Ожидают исхода") == "3"
    assert _figure(page.text, "Сбои") == "0"
    assert _figure(page.text, "Доля без сбоев") == "—"
    assert "только с согласия" in page.text and "до 15 суток" in page.text and "90 суток" in page.text


def test_platform_filter_narrows_numbers(site, con):
    for _ in range(3):
        _add(con, "1442", 11)
    for _ in range(2):
        _add(con, "77", 17, platform="ios")
    assert _figure(site.owner.get(URL).text, "Старты") == "5"
    assert _figure(site.owner.get(URL + "?platform=windows").text, "Старты") == "3"
    page = site.owner.get(URL + "?platform=ios&days=30")
    assert _figure(page.text, "Старты") == "2"
    assert '<option value="ios" selected>' in page.text


def test_unknown_params_and_bad_days_do_not_break_page(site, con):
    _add(con, "1442")
    base = site.owner.get(URL)
    for query in ("?days=13", "?days=abc", "?days=", "?nonsense=1&sql=%27%3B--", "?build_id=" + "x" * 500,
                  "?os_major=%27+OR+1%3D1", "?days=7&days=30"):
        page = site.owner.get(URL + query)
        assert page.status_code == 200, query
    assert site.owner.get(URL + "?days=13").text == base.text
    assert site.owner.get(URL + "?nonsense=1").text == base.text
    assert _figure(site.owner.get(URL + "?days=90").text, "Старты") == "1"


def test_values_and_fingerprints_are_escaped(site, con):
    payload = "<script>alert(1)</script>"
    _daily(con, payload, payload + "f" * 40)
    page = site.owner.get(URL)
    assert page.status_code == 200
    assert "<script>alert(1)</script>" not in page.text
    assert "&lt;script&gt;alert(1)&lt;/script&gt;" in page.text
    # фильтр по значению с тегом тоже выводится экранированным
    filtered = site.owner.get(URL + "?app_version=%3Cscript%3Ealert(1)%3C/script%3E")
    assert filtered.status_code == 200 and "<script>alert(1)</script>" not in filtered.text


def test_groups_other_and_new_fingerprints(site, con):
    _daily(con, "1.0.1", "a" * 64)
    _daily(con, "1.0.1", "b" * 64, crashes=2, crashes_installations=1)
    page = site.owner.get(URL)
    assert ">" + "a" * 12 + "<" in page.text and 'title="' + "a" * 64 + '"' in page.text
    assert "b" * 12 not in page.text
    assert "прочее: 2 событий в 1 группах" in page.text
    assert "сравнение недоступно" not in page.text
    # окно 7 суток: предыдущий период ещё в хранении, отпечаток из него не считается новым
    _daily(con, "1.0.1", "c" * 64, day=now_ms() // DAY * DAY - 10 * DAY)
    assert "сравнение недоступно" not in site.owner.get(URL).text


def test_comparison_unavailable_for_90_days(site, con):
    page = site.owner.get(URL + "?days=90")
    assert "сравнение недоступно: предыдущий период старше хранения" in page.text
