"""Narrow integration contracts at real SwiftUI entry points; not UI automation or acoustic evidence.

Set SONAR_SOURCE_REV to repeat these checks against an unmodified git revision (no checkout).
"""
import os
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]
LAB = 'Features/Settings/Player/SingleOutputPairTestView.swift'


def source(name):
    p = 'ios/Sonar/' + name
    revision = os.environ.get('SONAR_SOURCE_REV')
    if revision:
        r = subprocess.run(['git', 'show', f'{revision}:{p}'], cwd=ROOT, capture_output=True, text=True)
        return r.stdout if r.returncode == 0 else ''
    return (ROOT / p).read_text()


def body(src, decl):
    start = src.find(decl)
    if start < 0:
        return ''
    opening = src.index('{', start)
    depth = 1
    for i in range(opening + 1, len(src)):
        if src[i] == '{':
            depth += 1
        elif src[i] == '}':
            depth -= 1
            if not depth:
                return src[opening+1:i]
    raise ValueError(f'Unterminated declaration: {decl}')


class OwnerOutputEntryTests(unittest.TestCase):
    def test_dev_settings_off_by_default_reach_real_separate_app_root(self):
        card = source('Features/Settings/Player/AudioSettingsView.swift')
        self.assertIn('@AppStorage(SingleOutputLabLaunch.requestKey) private var labRequested = false', card)
        self.assertIn('isOn: $labRequested', body(card, 'if SonarDeep.amDev'))
        app = source('App/SonarApp.swift')
        entry = body(app, 'struct SonarApp: App')
        self.assertIn('SingleOutputLabLaunch.consumeOnLaunch()', entry)
        self.assertRegex(entry, r'if outputLab\s*\{\s*SingleOutputPairTestView\(\)\s*\}\s*else\s*\{\s*SonarMainContent\(')
        self.assertNotIn('PlaybackEngine.shared', entry)
        self.assertNotIn('PlaybackEngine.shared', source(LAB))

    def test_picker_does_not_open_network_media_or_activate_audio_while_preparing(self):
        src = source(LAB)
        prep = body(src, 'private func preparePair()')
        self.assertIn('ForEach(downloads.downloaded)', src)
        for expected in ('guard admitted', 'first != second', 'downloads.localURL(first)', 'downloads.localURL(second)'):
            self.assertIn(expected, prep)
        self.assertNotIn('setActive(', prep)
        guard = 'guard !Task.isCancelled, ticket == current, admitted'
        self.assertIn(guard, prep)
        self.assertLess(prep.index(guard), prep.index('transport.prepare('))
        self.assertIn('guard ready, admitted', body(src, 'private func playTrial()'))
        for expected in ('transport.seek(', 'transport.play()', 'trial += 1'):
            self.assertIn(expected, body(src, 'private func playTrial()'))

    def test_background_or_access_loss_blocks_audio_and_does_not_auto_restart(self):
        src = source(LAB)
        self.assertIn('scenePhase == .active', body(src, 'private var admitted:'))
        self.assertIn('account.banned == nil', body(src, 'private var admitted:'))
        self.assertIn('resetPair()', body(src, '.onChange(of: scenePhase)'))
        self.assertIn('resetPair()', body(src, '.onChange(of: access.permitsUse)'))
        self.assertIn('transport.stop()', body(src, 'private func resetPair()'))
        self.assertIn('access.awaitInitialAuthorization', body(src, '.task(id: scenePhase)'))
        self.assertNotIn('transport.play()', body(src, '.task(id: scenePhase)'))
        self.assertIn('SingleOutputLabLaunch.stopIfActive()', source('Update/InstalledBuildAccess.swift'))
        intents = source('App/SonarIntents.swift')
        for intent in ('struct NextTrackIntent', 'struct ResumePlaybackIntent', 'private func runQuick('):
            self.assertIn('SingleOutputLabLaunch.admitOrdinaryIntent()', body(intents, intent))
        self.assertIn('SingleOutputLabLaunch.stopIfActive()', body(intents, 'struct PausePlaybackIntent'))

    def test_marker_is_human_input_not_a_repair_or_automatic_pcm_success(self):
        src = source(LAB)
        self.assertIn('mark(false)', src)
        self.assertIn('mark(true)', src)
        mark = body(src, 'private func mark(_ heard: Bool)')
        self.assertIn('heard=', mark)
        self.assertIn('guard', mark)
        self.assertIn('transport.isPlaying', mark)
        self.assertIn('transport.transitionStart', mark)
        self.assertIn('trial', mark)
        self.assertIn('position', mark)
        for forbidden in ('transport.seek(', 'transport.pause()', 'transport.play()', 'transport.stop()', 'URLSession'):
            self.assertNotIn(forbidden, mark)
        self.assertNotRegex(src, r'(?:tap|[pP][cC][mM]).{0,30}mark\(true\)')

    def test_transport_uses_real_scheduler_and_cannot_take_over_live_stream(self):
        src = source('Playback/SingleOutputPairTransport.swift')
        self.assertIn('.isFileURL', src)
        self.assertIn('.hasProtectedContent', src)
        self.assertIn('.cursor(at:', body(src, 'private func schedule('))
        self.assertIn('try Task.checkCancellation()', body(src, 'func prepare(first:'))
        self.assertIn('scheduleEpoch == ticket', src)
        for invalidation in ('routeChangeNotification', 'interruptionNotification', 'mediaServicesWereResetNotification'):
            self.assertIn(invalidation, src)
        self.assertNotIn('requestRecordPermission', src)
        self.assertNotIn('inputNode', src)


if __name__ == '__main__':
    unittest.main()
