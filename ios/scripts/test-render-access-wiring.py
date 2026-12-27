#!/usr/bin/env python3
"""Source contracts for the Dev/remote owner fence and real graph plain-tail cancellation."""
from pathlib import Path
root = Path(__file__).resolve().parents[1]
e = (root / "Sonar/Playback/PlaybackEngine.swift").read_text()
o = (root / "Sonar/Playback/RenderOutput.swift").read_text()
r = (root / "Sonar/Playback/RemoteControl.swift").read_text()
t = (root / "SonarTests/RenderOutputTests.swift").read_text()

def section(s, a, b):
    return s.split(a, 1)[1].split(b, 1)[0]

start = section(e, "func openRender(", "func pollRender()")
load = section(e, "private func load(autoplay:", "private func capInflatedDuration")
peer = section(e, "func loadRenderPeer(", "func cancelPlain()")
pause = section(e, "func pause()", "func suspendForRemoteControl()")
access = section(e, "var renderAccess:", "func openRender(")
checks = {
    "оба разрешения и вся локальная пара перепроверяются после подготовки, до остановки старых дек":
        "let pair = localRenderPair" in start and "let peer = Self.renderFile(tracks[pair.next].ref)" in start and
        start.index("let pair = localRenderPair") < start.index("await RenderStream.prepare") <
        start.index("activateSession()") < start.index("localRenderPair == pair") <
        start.index("Self.renderAuthorizationCurrent(peer)") < start.rindex("localRenderQueue") <
        start.index("for p in decks") and start.count("guard Self.renderAuthorizationCurrent(file)") == 2,
    "дубликат следующего трека не принимает результат для предыдущего вхождения":
        "let nextIndex = order[target]" in peer and
        "self.queueId == requestedQueue" in peer and "self.order[target] == nextIndex" in peer,
    "actual signed account and current server Dev facts": "AccountStore.shared.signedIn" in access and
        "verifiedDev: SonarDeep.amDev" in access and "remoteActive: RemoteControl.shared.isActive" in access,
    "initial admission and post-await same account checks, even on failed prepare":
        start.index("admission.permits(account: account)") < start.index("await RenderStream.prepare") <
        start.index("guard token == loadToken") < start.index("guard renderAccess.permits(account: account)") <
        start.index("guard let stream = prepared"),
    "revoked candidate parks, no fallback to another owner":
        all(block in start for block in (
            "guard renderAccess.permits(account: account) else {\n            prepared?.cancelled.store(true, ordering: .releasing)\n            parkRenderAdmission(track, at: start)\n            return true",
            "guard renderAccess.permits(account: account) else {\n            stream.cancelled.store(true, ordering: .releasing)\n            parkRenderAdmission(track, at: start)\n            return true")),
    "post-await remote fallback guard before native attachment":
        load.index("await self.openRender") < load.index("PlaybackRenderAccess.blocksLocalStart") < load.index("self.player.insert(item"),
    "remote handshake suspends even pending local resolution":
        "PlaybackEngine.shared.suspendForRemoteControl()" in r and
        "pausesOnRemoteActivation(playing: isPlaying, loading: isLoading" in e and
        "hasRender: rendered != nil, inRoom: inRoom" in e,
    "resume cannot start local while remote active, room exception remains":
        "blocksLocalStart(remoteActive: RemoteControl.shared.isActive, inRoom: inRoom)" in section(e, "func resume()", "func pause()"),
    "paused and running graph revoke on actual account/Dev change or remote":
        "guard checkRenderAccess() else { return }" in section(e, "func pollRender()", "func loadRenderPeer(") and
        "guard checkRenderAccess() else { return }" in section(e, "func resumeRender()", "func rememberRoute()") and
        "self?.checkRenderAccess()" in section(e, "private func observeSubscription()", "private func observeSettings()"),
    "plain peer waits until EOF after failed handoff or protected pause":
        section(e, "func startPlain(", "func promoteRender(").index("if !atEnd && blend.needsSingleDeckFallback(a.file.ref, b.file.ref, on: a)") <
        section(e, "func startPlain(", "func promoteRender(").index("plainNext = nil"),
    "peer and promotion admit only same current Dev account":
        peer.count("renderAccess.permits(account: account)") == 2 and
        "renderAccess.permits(account: account)" in section(e, "func startPlain(", "func promoteRender(") and
        "renderAccess.permits(account: account)" in section(e, "func promoteRender(", "func advanceRender("),
    "real stop before restoring exact position, no auto seek or fallback":
        "pause()\n        blend.abort()\n        stopRender()" in access and
        "parkRenderAdmission(current, at: deck.currentTime)" in access and "PlaybackLegacyOwnership.parkedSeek" in access and
        "load(autoplay:" not in access and
        "seek(" not in access,
    "explicit pause cancels only real plain tail before graph pause":
        pause.index("if renderTail != nil { cancelPlain() }") < pause.index("pauseRender()"),
    "exact old slot removal and active fade completion":
        "output?.cancelPlainTail(renderTail, keeping: rendered)" in e and
        "guard tail !== active, slots[active.slot] === active, slots[tail.slot] === tail" in o and
        "active.voice.finishFadeIn()\n        release(tail)" in o,
    "native integration regression exercises actual command and reuses slot":
        "testPlainTailCancellationBeforePauseDoesNotResumeOldDeck" in t and
        t.count("output.cancelPlainTail(a, keeping: b)") == 2 and
        "XCTAssertEqual(a.currentTime, aAt" in t and "XCTAssertTrue(output.slots[0] === replacement)" in t,
}
assert all(checks.values()), [name for name, result in checks.items() if not result]
print(f"{len(checks)}/{len(checks)} source contracts passed; not native/device proof")
