"""Only synthetic sessions. No network, private logs, real titles or provider refs."""
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest

from analyze_playback import analyze, LIMIT


def report(*lines):
    return analyze(io.BytesIO('\n'.join(lines).encode()))


def blend(at, event, ms, deck='state=none', extra='', tid='t1-abcd'):
    return (f'{at} INFO  BLEND {event} id={tid} +{ms} op=0 active=A→B decks=1 | A: state=playing'
            f' | B: {deck}' + (f' | {extra}' if extra else ''))


def play(stage, text='', *, t=100, op=1, track=1, gen=2):
    return f'12:00:00.001 PLAY op={op} track={track} gen={gen} lane=blendB +{t}ms {stage}' + (' ' + text if text else '')


def speed(at):
    return f'{at} INFO  скорость после сведения: 1.077→1.000 · звук через 43 мс'


class PlaybackAnalysis(unittest.TestCase):
    def test_later_stale_is_not_erased_by_first_success_or_exposed_payload(self):
        r = report(play('pcm.observed'), play('clock.advanced'),
                   play('output.monitor', 'condition=liveTap sampleAgeMs=12 outDb=-18', t=250),
                   play('output.stale', 'condition=staleTap sampleAgeMs=1750', t=3000),
                   play('output.marker', 'condition=staleTap URL=SECRET', t=3400),
                   play('output.outcome', 'heard=1 markOp=1', t=4200))
        op = r['playback_ops'][0]
        self.assertEqual(op['observed_output']['conditions'], {'liveTap': 1, 'staleTap': 2})
        self.assertEqual(op['observed_output']['last_user_outcome'], 'heard')
        self.assertEqual(op['observed_output']['max_pcm_age_ms'], 1750)
        self.assertNotIn('SECRET', json.dumps(r))

    def test_1980_stall_not_gap_or_proof_of_sound(self):
        deck = '"test" — sample [local] bpm=140 pos=4/20 rate=1.077 vol=0.1 state=playing muted=0 render=PCM(age_ms=62,in=1,out=1)'
        r = report(blend('05:26:50.677', 'TRANSITION_STARTED', 2),
                   blend('05:26:58.657', 'TRANSITION_CROSSFADE_STARTED', 7982, deck),
                   blend('05:26:59.001', 'DECK_STALL', 8315, deck, 'deck=B ms=167 rate=1.077 seeks=0'),
                   blend('05:27:08.283', 'PROMOTE_PRIMARY_DECK_SWITCHED', 17608, deck),
                   blend('05:27:08.666', 'PROMOTE_COMPLETED', 17991, deck),
                   speed('05:27:10.470'))
        t = r['transitions'][0]
        self.assertEqual(t['first_b_pcm_signal_at_ms'], 7982)
        self.assertEqual(t['clock_stall_B'], {'count': 1, 'max_ms': 167})
        self.assertNotIn('tap_gap_proxy_B', t)
        self.assertEqual(t['speed_note_inferred'], dict(after_promote_ms=1804, poll_ms=43, poll_expired=False, **{'from': 1.077, 'goal': 1.0}))
        self.assertIn('proxy, not acoustic', r['measurement'])

    def test_t3_without_b_for_nearly_twenty_seconds(self):
        t = report(blend('11:00:00.001', 'TRANSITION_PREROLL_STARTED', 0, tid='t3-aaaa'),
                   blend('11:00:11.001', 'TRANSITION_CROSSFADE_PROGRESS', 11000, tid='t3-aaaa'),
                   blend('11:00:19.722', 'TRANSITION_FAILED', 19721, extra='reason=нет_вывода_B', tid='t3-aaaa'))['transitions'][0]
        self.assertEqual(t['b_states'], {'none': 3})
        self.assertEqual(t['first_ms']['TRANSITION_PREROLL_STARTED'], 0)
        self.assertIsNone(t['first_b_pcm_signal_at_ms'])
        self.assertEqual((t['status'], t['reason'], t['last_event_at_ms']), ('failed', 'нет_вывода_B', 19721))

    def test_stale_pcm_and_metadata_spoof_are_not_first_output(self):
        d = '"state=playing render=PCM(age_ms=1,in=1,out=1)" — a [local] bpm=120 rate=1.0 state=playing render=PCM(age_ms=999,in=1,out=1)'
        t = report(blend('00:00:00.000', 'TRANSITION_STARTED', 2, d),
                   blend('00:00:00.001', 'AUDIO_GAP', 3, d, 'deck=A ms=42 source=tap'))['transitions'][0]
        self.assertIsNone(t['first_b_pcm_signal_at_ms'])
        self.assertEqual(t['tap_gap_proxy_A']['max_ms'], 42)

    def test_stale_promotion_and_aborted_are_not_joined_to_speed_note(self):
        t1 = lambda e: blend('12:00:00.000', e, 1)
        t2 = lambda e: blend('12:00:01.000', e, 1, tid='t2-aaaa')
        r = report(t1('TRANSITION_STARTED'), t2('TRANSITION_STARTED'), t1('PROMOTE_COMPLETED'),
                   speed('12:00:02.000'), t2('PROMOTE_COMPLETED'),
                   blend('12:00:02.001', 'TRANSITION_COMPLETED', 1002, tid='t2-aaaa', extra='aborted=1'),
                   speed('12:00:03.000'))
        self.assertEqual(r['counts']['input']['unattributed_speed_notes'], 2)
        self.assertNotIn('speed_note_inferred', r['transitions'][0])
        self.assertEqual(r['transitions'][1]['status'], 'interrupted_after_handoff')

    def test_legacy_observations_do_not_claim_distinct_requests_or_link_services(self):
        r = report(*['10:00:00.000 WARN  SoundCloud: тихий вход — новая cookie, но 401'] * 100,
                   '10:00:00.001 WARN  SoundCloud: на сервере другого входа нет',
                   '10:00:00.002 WARN  «сейчас играет» не ушло: таймаут, -1001',
                   '10:00:00.003 WARN  Error Domain=NSURLErrorDomain Code=-1200 (-1200)',
                   '                   NSURLErrorDomain Code=-1200',
                   '10:00:00.004 WARN  XXX status=401')
        c = r['counts']
        self.assertEqual(c['legacy_auth_notes'], {'silent_login': 100, 'no_alternate_login': 1})
        self.assertEqual(c['legacy_http_error_mentions'], {'sc:401': 100})
        self.assertEqual(c['legacy_transport_mentions'], {'sonar:timeout': 1, 'unattributed:tls': 1})
        self.assertFalse(c['http_responses'])

    def test_structured_operations_http_vs_transport_and_stale(self):
        r = report('PLAYBACK (UTC)', play('resolve.begin', 'svc=sc', t=0),
                   play('http.response', 'svc=sc endpoint=account status=401 requestMs=9'),
                   play('http.transport', 'svc=ym urlCode=-1001 requestMs=250'),
                   play('resolve.stale_error', 'error=rejected_401 status=401'),
                   play('ready.rejected', 'ready=0 owns=0'),
                   play('resolve.failed', 'error=cancelled urlCode=-999', op=2),
                   play('deck.prepared', op=3), play('clock.advanced', op=3),
                   play('pcm.not_observed', t=3000, op=3), play('rate.return', 'actualMilli=1010 goalMilli=1000', op=3))
        self.assertEqual(r['counts']['http_responses'], {'sc:401': 1})
        self.assertEqual(r['counts']['transport_events'], {'ym:timeout': 1})
        one, two, three = r['playback_ops']
        self.assertEqual(one['issues'], {'stale:rejected_401': 1, 'stale': 1})
        self.assertEqual(two['issues'], {'cancelled:cancelled': 1})
        self.assertEqual(three['first_ms']['pcm.not_observed'], 3000)
        self.assertNotIn('pcm.observed', three['first_ms'])
        self.assertEqual(three['last_rate_milli']['actualMilli'], 1010)

    def test_structured_rate_result_timeout_is_not_acoustic_evidence(self):
        r = report(play('rate.result', 'phase=timeout waitedMs=450 writeMs=190 fromMilli=1077 requestedMilli=1000 actualMilli=1000'),
                   play('pcm.unavailable', 'source=hls'))
        p = r['playback_ops'][0]
        self.assertEqual(p['rate_result'], dict(phase='timeout', waitedMs=450, writeMs=190, fromMilli=1077,
                                                requestedMilli=1000, actualMilli=1000))
        self.assertNotIn('pcm.observed', p['first_ms'])

    def test_midnight_and_context_change_on_unkeyed_notes(self):
        start = blend('23:59:58.000', 'TRANSITION_STARTED', 2)
        promoted = blend('23:59:59.600', 'PROMOTE_COMPLETED', 1600)
        self.assertEqual(report(start, promoted, speed('00:00:00.001'))['transitions'][0]
                         ['speed_note_inferred']['after_promote_ms'], 401)
        self.assertNotIn('speed_note_inferred', report(start, promoted, '23:59:59.700 INFO  трек: другой',
                                                      speed('00:00:00.001'))['transitions'][0])

    def test_no_raw_input_escapes(self):
        secret = 'PRIVATE-DO-NOT-EXPORT'
        d = f'"{secret}" — {secret} [sc:987654321] bpm=115 state={secret}'
        r = report(blend('00:00:00.001', 'TRANSITION_FAILED', 4, d, f'reason={secret}'),
                   play('http.response', f'svc={secret} status={secret} endpoint={secret}'),
                   play('resolve.failed', f'error={secret}'), play('future.event', f'secret={secret}'),
                   play('rate.return', f'previousMilli={secret} actualMilli=987654321'),
                   f'00:00:00.002 ERROR https://private.test/?token={secret}', 'ACTIONS',
                   play('http.response', 'svc=sc status=503'))
        raw = json.dumps(r)
        for word in (secret, '987654321', 'private.test', '503', 'future.event'):
            self.assertNotIn(word, raw)
        self.assertEqual(r['counts']['input']['unknown_play_stages'], 1)

    def test_invalid_input_and_bound(self):
        r = analyze(io.BytesIO(b'\xff\n12:00:00.000 PLAY a\n12:00:00.000 INFO  BLEND a\n' + b'x' * 17000))
        self.assertEqual(r['counts']['input'], {'non_event_rows': 1, 'malformed_play': 1, 'malformed_blend': 1, 'oversized_rows': 1})
        self.assertEqual(analyze(io.BytesIO(b'x' * LIMIT))['counts']['input']['oversized_rows'], 1)
        with self.assertRaisesRegex(ValueError, 'exceeds'):
            analyze(io.BytesIO(b'x' * (LIMIT + 1)))

    def test_cli_stdin_json_and_rejection_no_path(self):
        cli = [sys.executable, str(Path(__file__).with_name('analyze_playback.py'))]
        ok = subprocess.run(cli, input=play('resolve.ok').encode(), capture_output=True)
        self.assertEqual(ok.returncode, 0)
        self.assertEqual(json.loads(ok.stdout)['playback_ops'][0]['op'], 1)
        fail = subprocess.run(cli + ['/does-not-exist/PRIVATE-NAME'], capture_output=True)
        self.assertEqual(fail.returncode, 2)
        self.assertNotIn(b'PRIVATE-NAME', fail.stderr)


if __name__ == '__main__':
    unittest.main()
