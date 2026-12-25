#!/usr/bin/env python3
"""Source wiring checks only. Native XCTest, actual AVPlayer and audibility are separate gates."""
from pathlib import Path
root = Path(__file__).resolve().parents[1] / 'Sonar'
engine = (root / 'Playback/PlaybackEngine.swift').read_text()
policy = (root / 'Playback/PlaybackSerialPolicy.swift').read_text()
ui = (root / 'Features/Settings/Player/AudioSettingsView.swift').read_text()
retire = (root / 'Playback/PlaybackStagedRetire.swift').read_text()

def section(a, b):
    return engine.split(a, 1)[1].split(b, 1)[0]

load = section('private func load(autoplay:', 'private func capInflatedDuration(')
advance = section('private func advance(to next:', 'private func stopOutgoing()')
preload = section('private func preloadNext()', 'private func needsSingleDeckFallback(')
blend = section('fileprivate func considerBlend(', 'func now()')
blend_load = section('func load(_ ref: String, startSec:', 'private static let blendReadySec')
promote = section('func promote(_ deck:', 'func preparePlainNext(')
end = section('private func itemEnded(', 'private func topUpFixedTempo()')
marker = section('func markMissingSound()', 'func retryMarkedOutput()')
snapshot = section('private func noteOutput(', 'private static func traceRouteFamily(')
flight = section('private func recordFlight(', 'private func currentFlight(')
adopt = section('private func adoptSerialPlaybackIfIdle()', '@ObservationIgnored private var normalize')
owner = section('private func serialOwnerFacts()', 'private static func traceRouteFamily(')
checks = {
    'request local and off by default': '@AppStorage(PlaybackSerialPolicy.requestKey) private var serialRequested = false' in ui
        and 'requestKey = "diag.serialPlayback"' in policy and 'requested && !inRoom' in policy,
    'boundary sample at track load or actual promotion': engine.count('sampleSerialPlayback()') == 3
        and 'sampleSerialPlayback()' in load and 'sampleSerialPlayback()' in advance,
    'explicit load may drain inactive peer, never seeks as mitigation': 'if serialPlaybackActive, !standby.items().isEmpty || standby.rate != 0' in load
        and 'standby.pause()\n            standby.removeAllItems()' in load,
    'stored source selection unchanged': 'blend: self.blendOn, trace: trace' in load and 'var blendOn: Bool { blendRequested' in engine,
    'no standard overlap even with crossfade setting': 'PlaybackSerialPolicy.overlap(requested: crossfade > 0 ? crossfade : (blendOn ? BlendPrefs.crossfadeDefaultSec : 0)' in engine
        and 'serial ? 0 : requested' in policy,
    'no native gapless or ordinary standby preparation': 'guard !serialAdmissionBlocked' in preload
        and '!self.serialAdmissionBlocked && self.preloadLease.owns(lease)' in preload
        and 'requested && !serial' in policy,
    'ordinary crossfade admission guarded': 'private func startCrossfade(span: Double) {\n        guard !serialAdmissionBlocked' in engine,
    'no new DJ planning but already accepted transition is allowed to finish': 'if serialAdmissionBlocked' in blend and 'return blend.isActive || blend.phase == .prerolling' in blend,
    'async DJ admission and actual promotion guarded': 'guard !serialAdmissionBlocked' in blend_load
        and '!self.serialPlaybackActive && self.preloadLease.owns(lease)' in blend_load
        and 'guard !serialPlaybackActive' in promote,
    'natural end discards stale preload and uses ordinary queue load': 'if serialPlaybackActive || preloaded?.forBlend == true || (serialRequestedForSession && preloaded?.onStandby == true) { dropPreload() }' in end
        and 'pos = target\n        load(autoplay: true)' in end,
    'marker is read-only and retry remains explicit': all(k not in marker for k in ['seek(', '.play()', '.pause()', 'activateSession('])
        and 'guard canRetryMarkedOutput else { return }\n        seek(to: currentSeconds())' in engine,
    'current peer and rate/session facts, no port UID or names': all(f'"{k}"' in snapshot for k in ['serialExclusive', 'peerItems', 'peerState', 'peerSerial', 'peerRateMilli', 'activeItems', 'retireArmed', 'retiring', 'routeSampleRateHz', 'routeBufferUsec', 'systemMono', 'otherAudioPlaying'])
        and 'var hasOwner: Bool { owner != nil }' in retire and 'port.uid' not in snapshot,
    'request immediately fences admission, idle adoption no current media writes': 'active || requested' in policy
        and 'serialRequestedForSession' in adopt and 'preloaded == nil' in adopt and 'player.currentItem === currentItem' in adopt
        and 'blend.phase == .idle || blend.phase == .planned || blend.phase == .fallback' in adopt
        and all(k not in adopt for k in ['seek(', '.play()', '.pause()', 'removeAllItems()', 'dropPreload()']),
    'exclusive marker verifies exact active item and no retiring or outgoing peer': 'serialPlaybackActive && currentItem != nil && player.currentItem === currentItem' in owner
        and 'stagedPair == nil && !stagedRetire.hasOwner && outgoing == nil && !blendHold && !blend.isActive' in owner
        and 'peer.timeControlStatus == .paused' in owner,
    'manual retained flight keeps contemporaneous ownership': 'ownerFacts = serialOwnerFacts()' in flight and 'state + live + ownerFacts' in flight,
    'user-facing limitations and local only': 'Возможна пауза' in ui and 'не гарантирует устранение тишины' in ui
        and 'Только на этом iPhone' in ui and 'isOn: $serialRequested' in ui,
}
for label, ok in checks.items():
    print('PASS' if ok else 'FAIL', label)
assert all(checks.values())
print(f'{sum(checks.values())}/{len(checks)} source checks')
