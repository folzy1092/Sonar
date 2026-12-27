"""Q04–Q06, Q08. Смена прав и карточек на открытой странице комнаты."""
import os
from playwright.sync_api import expect, sync_playwright

origin = os.getenv("SONAR_FIXTURE", "http://127.0.0.1:5271").rstrip("/")
with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("SONAR_CHROMIUM"),
                                 args=["--disable-gpu", "--no-proxy-server"])
    for width, height, lang, scale, style in [
        (1280, 720, "ru", 1, "classic"), (375, 820, "de", 1.25, "classic"),
        (1340, 1240, "uk", 1.25, "edge"), (1240, 900, "pl", 1, "classic"),
        (1920, 1080, "es", 1, "edge"), (720, 640, "en", 1, "edge"),
    ]:
        errors = []
        page = browser.new_page(viewport={"width": width, "height": height}, locale=lang, reduced_motion="reduce")
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.route("https://**", lambda route: route.abort())
        page.goto(f"{origin}/tests/rooms/preview.html?controls&lang={lang}&style={style}", wait_until="domcontentloaded")
        page.wait_for_function("!!window.fixture", timeout=20000)
        run = page.evaluate
        run("""scale => {
            document.documentElement.style.setProperty('--fs', scale)
            window.members = (edit, vote=null, ready=null) => snapshot({
                members: fixture.roomLive.confirmed.members.map(m => ({
                    ...m, queue_editor: m.username === 'me' && edit,
                    vote_entry: m.username === 'me' ? vote : 'q2',
                    next_ready: m.username === 'me' ? ready : true,
                }))
            })
        }""", str(scale))
        votes = page.locator(".queue ol button[aria-pressed]")
        remove = page.locator(".queue ol button.icon")
        promote = page.locator(".queue ol button.pill:not([aria-pressed])")
        ready = page.locator(".members button[aria-pressed]")
        expect(votes).to_have_count(0)
        run("members(true)")
        expect(remove).to_have_count(2)
        expect(promote).to_be_visible()
        expect(votes).to_have_count(2)
        votes.last.press("Enter")
        assert run("fixture.commands.at(-1).op") == {"type": "queue.vote", "entry_id": "q2", "on": True}
        run("members(true, 'q2')")
        expect(votes.last).to_have_attribute("aria-pressed", "true")
        expect(votes.last).to_have_text("2")
        ready.last.press("Space")
        assert run("fixture.commands.at(-1).op") == {"type": "queue.ready", "entry_id": "q1", "ready": False}
        run("members(true, 'q2', false)")
        expect(page.locator(".role-ready")).to_have_count(2)
        expect(ready.last).to_have_attribute("aria-pressed", "true")
        assert run("fixture.roomLive.room.playing && !fixture.roomLive.localPaused")
        promote.focus()
        run("members(false, 'q2', false)")
        expect(remove).to_have_count(0)
        expect(promote).to_have_count(0)
        expect(votes.last).to_have_attribute("aria-pressed", "true")
        page.keyboard.press("Enter")
        assert run("fixture.commands.length") == 2
        assert run('document.querySelector("#screen").scrollWidth <= innerWidth+1'), lang

        run("""async () => {
            const {account} = await import('/src/lib/account.svelte.ts')
            const {settings} = await import('/src/lib/settings.svelte.ts')
            const {privateSession} = await import('/src/lib/private-session.svelte.ts')
            const {roomSelection} = await import('/src/lib/rooms/room-selection.svelte.ts')
            const {api} = await import('/src/lib/api.ts')
            account.user = {username: 'me'}
            account.checked = account.reachable = account.signedIn = true
            settings.verifiedProfileStamp = () => 'demo'
            const get = settings.get.bind(settings)
            settings.get = key => ['privacy.room_visible','privacy.now_playing'].includes(key) ? 'friends' : get(key)
            const before = fixture.roomLive.confirmed
            const cards = new Map(fixture.roomLive.tracks)
            const [a,b,c] = before.queue.map(q => q.ref)
            cards.set(c, {...cards.get(c),available:false})
            api.cachedTracks = async refs => refs.filter(ref => ref !== a).map(ref => cards.get(ref))
            window.finish = (privateMode, kicked) => {
                privateSession.set(privateMode)
                roomSelection.enter(before.id)
                roomSelection.finish(before, {...before, closed:!kicked, rev:before.rev+1,
                    members:kicked ? [] : before.members}, cards, false)
                return roomSelection.current?.tracks.map(t=>t.ref) ?? []
            }
            window.enterPrivate = () => privateSession.set(true)
            window.refs = [a,b]
        }""")
        selection = page.locator(".room-selection")
        assert run("finish(true,false)") == []
        assert run("finish(false,true)") == []
        expect(selection).to_have_count(0)
        assert run("finish(false,false)") == run("refs")
        expect(selection.locator("li")).to_have_count(2)
        await_save = selection.get_by_role("button").last
        await_save.press("Enter")
        expect(selection.locator("li")).to_have_count(1)
        expect(selection.get_by_role("status")).to_be_visible()
        run("enterPrivate()")
        expect(selection).to_have_count(0)
        assert not errors, errors
        print(lang, width, style, "vote, readiness, revocation, selection", flush=True)
        page.close()
    browser.close()
