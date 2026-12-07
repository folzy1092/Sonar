"""Админка «Сборки»: каналы, ветки версий, выдача в бету и релиз, бета-тестеры (WEB_ACCOUNT Э9)."""
from sonar import build_access, builds
from test_build_channels import login
from test_builds import admin, client, gh, pub  # noqa: F401  (фикстуры и выпуск сборки)

DEV = "/admin/builds?p=windows&c=dev"


def post(client, path, token, **data):
    return client.post(path, data={"csrf": token, **data}, follow_redirects=False)


def test_tabs_show_channels_and_branches(client, con, tmp_path, gh):
    admin(client, con)
    pub(con, tmp_path, gh, "windows-v0.1.10", "dev")
    pub(con, tmp_path, gh, "windows-v0.1.11", "dev")
    page = client.get(DEV).text
    for name in ("Для всех", "Бета", "Только мне"):
        assert name in page
    assert "0.1.x — 2 сборки" in page and "<details class=\"branch\" open" in page
    beta = client.get("/admin/builds?p=windows&c=beta").text
    assert "ничего нет" in beta and "0.1.x —" not in beta
    assert "ничего нет" in client.get("/admin/builds?p=ios&c=dev").text


def test_only_fresh_branch_is_open(client, con, tmp_path, gh):
    admin(client, con)
    pub(con, tmp_path, gh, "windows-v0.1.10", "dev")
    newer = pub(con, tmp_path, gh, "windows-v0.1.11", "dev")
    con.execute("UPDATE builds SET version = '0.2.0' WHERE id = ?", (newer.id,))
    page = client.get(DEV).text
    assert page.count('<details class="branch" open') == 1
    assert page.index("0.2.x — 1 сборка") < page.index("0.1.x — 1 сборка")
    assert page.count('<details class="branch"') == 2 and page.index('<details class="branch" open') < page.index("0.2.x")


def test_dev_build_goes_to_beta_then_release_by_buttons(client, con, tmp_path, gh):
    token = admin(client, con)
    b = pub(con, tmp_path, gh, "windows-v0.1.13", "dev")
    page = client.get(DEV).text
    assert "Выдать в бету" in page and "Выпустить всем" in page and "Выпустить свежую" in page
    r = post(client, f"/admin/builds/{b.id}/promote", token, target="beta", p="windows", c="dev")
    assert "m=to_beta" in r.headers["location"] and "c=dev" in r.headers["location"]
    assert builds.pinned(con, "windows", "beta", b.tag) is not None and builds.pinned(con, "windows", "release", b.tag) is None
    assert "Выдать в бету" not in client.get(DEV).text and "уже: Бета" in client.get(DEV).text
    beta = builds.pinned(con, "windows", "beta", b.tag)
    page = client.get("/admin/builds?p=windows&c=beta").text
    assert "Выдать в бету" not in page and "Выпустить всем" in page
    r = post(client, f"/admin/builds/{beta.id}/promote", token, target="release")
    assert "m=promoted" in r.headers["location"]
    assert builds.pinned(con, "windows", "release", b.tag) is not None
    assert "Выпустить всем" not in client.get("/admin/builds?p=windows&c=release").text


def test_fresh_branch_button_releases_latest_build_to_everyone(client, con, tmp_path, gh):
    token = admin(client, con)
    pub(con, tmp_path, gh, "windows-v0.1.10", "dev")
    fresh = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    page = client.get(DEV).text
    assert f'action="/admin/builds/{fresh.id}/promote"' in page and "Выпустить свежую · 0.1.12" in page
    post(client, f"/admin/builds/{fresh.id}/promote", token, target="release")
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.12"
    assert "Выпустить свежую" not in client.get(DEV).text


def test_announce_only_by_checkbox_not_by_promote(client, con, tmp_path, gh):
    token = admin(client, con)
    sent = []
    client.app.state.on_broadcast = lambda html, ids: sent.append(html) or 1
    a = pub(con, tmp_path, gh, "windows-v0.1.10", "dev")
    b = pub(con, tmp_path, gh, "windows-v0.1.11", "dev")
    post(client, f"/admin/builds/{a.id}/promote", token, target="release")
    assert sent == []
    post(client, f"/admin/builds/{b.id}/promote", token, target="release", notify="1")
    assert len(sent) == 1 and "0.1.11" in sent[0]
    c = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    post(client, f"/admin/builds/{c.id}/promote", token, target="beta", notify="1")
    assert len(sent) == 1                                    # в бету Telegram не рассылаем


def test_bad_target_and_csrf_are_explained(client, con, tmp_path, gh):
    token = admin(client, con)
    rel = pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    r = post(client, f"/admin/builds/{rel.id}/promote", token, target="beta")
    assert "e=bad_target" in r.headers["location"]
    assert "только выше по каналам" in client.get("/admin/builds?e=bad_target").text
    assert "e=csrf" in post(client, f"/admin/builds/{rel.id}/promote", "x", target="release").headers["location"]
    assert "e=csrf" in post(client, "/admin/beta/grant", "x", login="lev").headers["location"]
    assert "e=csrf" in post(client, "/admin/beta/revoke", "x", login="lev").headers["location"]


def test_beta_testers_grant_list_revoke(client, con):
    token = admin(client, con)
    login(con, "lev", "t1")
    assert "Бета пока никому не выдана" in client.get("/admin/builds").text
    r = post(client, "/admin/beta/grant", token, login="@LEV")
    assert "m=beta_granted" in r.headers["location"]
    assert [u.login for u in build_access.beta_holders(con)] == ["lev"]
    page = client.get("/admin/builds").text
    assert 'name="login" value="lev"' in page and "Убрать" in page
    post(client, "/admin/beta/revoke", token, login="lev")
    assert build_access.beta_holders(con) == []
    actions = [r[0] for r in con.execute("SELECT action FROM admin_audit WHERE action LIKE 'beta_%' ORDER BY id")]
    assert actions == ["beta_grant", "beta_revoke"]


def test_unknown_login_shows_error_next_to_the_field(client, con):
    token = admin(client, con)
    r = post(client, "/admin/beta/grant", token, login="ghost")
    assert "be=no_user" in r.headers["location"]
    page = client.get(r.headers["location"]).text
    assert "Нет аккаунта с таким логином" in page and 'value="ghost"' in page
    assert 'class="flash err"' not in page


def test_login_in_address_is_escaped(client, con):
    admin(client, con)
    page = client.get('/admin/builds?be=no_user&bl="><script>x</script>').text
    assert "<script>x</script>" not in page


def test_version_rule_hint_is_in_the_publish_form(client, con):
    admin(client, con)
    form = client.get("/admin/builds?tag=windows-v0.1.13").text
    assert "Z — исправления и мелочи, Y — заметные изменения и доработки, X — крупное новое без удаления функций" in form
    assert "Номер сборки CI — отдельно, в версию не входит." in form
