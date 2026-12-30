"""Only synthetic sessions. No network, private logs, real titles or provider refs."""
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest

from playback_report import session_html
from analyze_playback import analyze, LIMIT, PCM100_COLS, PCM100_SECTION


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
    def test_one_tap_windows_and_seek_are_not_acoustic_results(self):
        for backend in ('avplayer', 'render'):
            r = report(play('output.marker', f'marker=1 backend={backend} route=a2dp'),
                       play('output.seek_begin','marker=1 ticket=8',t=200),
                       play('output.seek_complete','marker=1 ticket=7 finished=1 seekMs=4',t=204),
                       play('output.seek_complete','marker=1 ticket=8 finished=0 seekMs=16',t=216),
                       play('output.post_marker',f'marker=1 backend={backend} sinceMarkMs=2030 mixerFrames=901',t=2130))
            o = r['playback_ops'][0]['observed_output']
            m = o['user_reports'][0]
            self.assertFalse(o['acoustic_measurement'])
            self.assertNotIn('outcome',m)
            self.assertEqual(m['post_snapshot']['sinceMarkMs'],2030)
            self.assertEqual('mixerFrames' in m['post_snapshot'],backend=='render')
            self.assertEqual(m['seek'],{'ticket':8,'beganMs':200,'finished':False,'completedMs':216,'durationMs':16})

    def test_stale_route_item_marker_and_late_post_not_joined(self):
        r = report(play('output.marker','marker=4'),
                   play('output.seek_begin','marker=4 ticket=1'),
                   play('output.seek_complete','marker=5 ticket=1 finished=1 seekMs=20'),
                   play('output.seek_complete','marker=4 ticket=1 finished=1 seekMs=20', op=2),
                   play('output.post_marker','marker=4 sinceMarkMs=9000',t=9100),
                   play('output.post_missed','marker=4 sinceMarkMs=9000',t=9100))
        m=r['playback_ops'][0]['observed_output']['user_reports'][0]
        self.assertNotIn('finished',m['seek'])
        self.assertNotIn('post_snapshot',m)
        self.assertEqual(m['post_missed_ms'],9000)

    def test_post_pcm100_actual_window_both_decks_rejects_outside_row(self):
        header='PCM100 v1 op=1 gen=2 phase={phase} marker=4 atMs=90000 slot=1 path=0 serial=6 epoch=2 graphAgeMs=20000 windowMs=2401 otherGraph=0 edge=0 dropTotal=0 rows=1 omitted=0'
        row='B,-2300,-2220,1,0,0,1,0,0,0,-12,-12,10,10,-2225,0,0,0,0,0'
        chunks = [header.format(phase=12), PCM100_COLS, row, header.format(phase=13), PCM100_COLS, row.replace('-2300','-2402')]
        result=analyze(io.BytesIO(PCM100_SECTION+b'\n'+'\n'.join(chunks).encode()), include_pcm100=True)['pcm100']
        self.assertEqual([(r['phase'],r['valid_rows'],r['complete_encoding']) for r in result],[(12,1,True),(13,0,False)])

    def test_cancelled_window_keeps_original_marker_and_reason(self):
        r=report(play('output.marker','marker=7'),play('output.post_missed','marker=7 sinceMarkMs=280 reason=route_changed',t=380))
        m=r['playback_ops'][0]['observed_output']['user_reports'][0]
        self.assertEqual((m['post_missed_reason'],m['post_missed_ms']),('route_changed',280))
        self.assertNotIn('post_snapshot',m)

    def test_listener_marker_survives_tap_signal_and_later_recovery(self):
        data = report(play('output.marker', 'marker=1 route=a2dp sampleScope=current sampleAgeMs=40 outDb=-2 condition=liveTap title=PRIVATE'),
                      play('output.outcome', 'marker=1 markOp=1 nowOp=1 sameItem=1 heard=1'),
                      play('output.monitor', 'sampleScope=current sampleAgeMs=5000 outDb=-18 route=speaker', op=2))
        page = session_html('iPhone16,1', '2118', data)
        self.assertIn('Тишина подтверждена слушателем. Причина неизвестна.', page)
        self.assertIn('Затем звук вернулся', page)
        self.assertIn('Bluetooth A2DP', page)
        self.assertIn('-2 дБ', page)
        self.assertIn('Динамик', page)
        self.assertIn('Слышимость не проверена.', page)
        self.assertNotIn('-18 дБ', page)
        self.assertNotIn('PRIVATE', page)

    def test_output_report_has_no_implicit_success_or_free_text(self):
        page = session_html('Simulator', 'fc01ee6f', report())
        self.assertIn('Нет меток или контрольных точек', page)
        for model, build in [('private phone', '2118'), ('iPad12,1', '<script>')]:
            with self.assertRaises(ValueError):
                session_html(model, build, report())

    def test_pcm100_csv_numeric_only_boundary_order_and_unknown_values(self):
        chunk='PCM100 v1 op=3 gen=2 phase=6 marker=1 atMs=90000 slot=1 path=0 serial=6 epoch=2 graphAgeMs=20000 windowMs=40000 otherGraph=1 edge=0 dropTotal=2 rows=2 omitted=5'
        # Accounting: 2 valid = one unmeasured + one post-DSP signal; signed FourCC, '?' and zero are different.
        v='B,-650,-625,2,1,1,1,0,0,0,?,-20,130,20,-635,12,?,2,-2147483648,1'
        fixture='\n'.join([PCM100_SECTION.decode(),chunk,PCM100_COLS,v,v.replace('-650','-150').replace('-625','-125'),
                             'B,SECRET','ACTIONS','ignored private event'])
        summary=report(fixture)
        one=summary['pcm100'][0]; self.assertEqual((one['valid_rows'],one['malformed_rows'],one['omitted']), (2,1,5))
        self.assertNotIn('data',one); self.assertFalse(one['complete_encoding'])
        expanded=analyze(io.BytesIO(fixture.encode()),include_pcm100=True)
        self.assertIsNone(expanded['pcm100'][0]['data'][0][9])
        self.assertNotIn('SECRET',json.dumps(expanded))
        # Invalid samples must never become legitimate signals or false times.
        for bad in [v.replace(',-20,',',35,'), v.replace('1,1,0,0,0','1,0,0,0,0'), v.replace('-2147483648','-2147483649'),
                    v.replace('-650','-40001'), v.replace('12,?,','12,X,')]:
            c=report(PCM100_SECTION.decode(),chunk,PCM100_COLS,bad)['pcm100'][0]
            self.assertEqual((c['valid_rows'],c['malformed_rows']),(0,1))
        self.assertEqual(report(PCM100_SECTION.decode(),chunk.replace('phase=6','phase=1'),PCM100_COLS,v)['pcm100'],[])

    def test_flight_orders_events_and_marks_same_track_with_separate_gaps(self):
        op = report(play('rate.result','step=2 requestedMilli=1000 writeMs=440 protectedMute=0',t=600),
            play('rate.result','step=1 requestedMilli=1030 writeMs=0 protectedMute=1',t=100),
            play('output.flight','phase=6 marker=1 captureMs=3000 path=0 fenceAgeMs=2000 seekPending=0 route=a2dp'),
            play('output.flight','phase=6 marker=1 fromMs=-1000 toMs=0 bins=8 valid=10 signal=10 drops=0 otherGraph=0'),
            play('output.flight','phase=6 marker=1 detail=1 firstMs=-650 cadenceMs=130 budgetMs=20 inputMaxDb=-20 outputMaxDb=-48'),
            play('output.flight','phase=6 marker=1 detail=1 firstMs=-210 cadenceMs=105 budgetMs=19'))['playback_ops'][0]
        self.assertEqual([r['step'] for r in op['control_timeline']], [1,2])
        f=op['flights'][0]
        self.assertEqual([r['firstMs'] for r in f['hotspots']],[-650,-210])
        self.assertEqual(f['hotspots'][0]['outputMaxDb'],-48)
        self.assertEqual(f['localization'],'nonquiet_output_seen_at_tap_device_unobservable')
        self.assertEqual(f['physical_output'],'not_measured')

    def test_2118_a2dp_stereo_at_unity_is_not_an_acoustic_probe(self):
        def event(fields):
            return play('output.flight', 'phase=6 marker=1 '+fields, op=6, gen=4, t=23135)
        op = report(event('captureMs=23135 path=0 slot=0 serial=4 epoch=8 route=a2dp channels=2 '
                          'sampleRate=48000 systemVolumeMilli=450 interrupted=0 rateMilli=1000 muted=0 '
                          'hold=0 duck=0 ramp=0 fenceAgeMs=23135 seekPending=0'),
                    event('fromMs=-1000 toMs=0 bins=10 valid=12 signal=12 drops=0 otherGraph=0'))['playback_ops'][0]
        self.assertEqual(op['flights'][0]['localization'], 'nonquiet_output_seen_at_tap_device_unobservable')
        self.assertEqual(op['flights'][0]['physical_output'], 'not_measured')

    def test_missing_dropped_preseek_and_retiring_never_become_audible(self):
        for record in ['fromMs=-1000 toMs=0 bins=0', 'fromMs=-1000 toMs=0 bins=4 invalid=2 drops=3 otherGraph=0',
                       'fromMs=-2000 toMs=-1000 bins=5 atten=3 drops=0 otherGraph=0']:
            f=report(play('output.flight','phase=6 marker=1 captureMs=3000 path=0 fenceAgeMs=400 seekPending=0'),
                     play('output.flight','phase=6 marker=1 '+record))['playback_ops'][0]['flights'][0]
            self.assertEqual(f['localization'],'insufficient_signal_coverage')
        fs=report(play('output.flight','phase=2 marker=0 captureMs=360 oldOp=6 path=0'),
                  play('output.flight','phase=2 marker=0 oldOp=6 fromMs=-1000 toMs=0 bins=5 atten=8'))['playback_ops'][0]['flights']
        self.assertEqual(fs[0]['scope'],'old_deck_only')
        self.assertNotIn('localization',fs[0])

    def test_correlated_source_dsp_and_unknown_no_false_mark(self):
        for extra,path,answer in [('invalid=1 sourceCode=1718449215',0,'source_or_format_error_observed_near_mark'),
                                  ('atten=3 reduced=2',0,'attenuation_between_tap_input_and_output_near_mark'),
                                  ('quiet=10',1,'insufficient_signal_coverage')]:
            f=report(play('output.flight',f'phase=6 marker=3 captureMs=5000 path={path} fenceAgeMs=2200 seekPending=0'),
                     play('output.flight','phase=6 marker=3 fromMs=-1000 toMs=0 bins=8 drops=0 otherGraph=0 '+extra))['playback_ops'][0]['flights'][0]
            self.assertEqual(f['localization'],answer)
            if path==0 and 'invalid' in extra: self.assertEqual(f['bins'][0]['sourceCode'],1718449215)
        f=report(play('output.flight','phase=8 marker=0 captureMs=100 path=1 url=SECRET route=SECRET'),
                 play('output.flight','phase=8 marker=0 omitted=6'),
                 play('output.flight','phase=6 marker=2 detail=1 firstMs=-200'))['playback_ops'][0]['flights'][0]
        self.assertNotIn('SECRET',json.dumps(f));self.assertNotIn('localization',f)
        self.assertEqual(f['rows_omitted'],6);self.assertEqual(f['hotspots'],[])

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

    def test_rate_return_readiness_is_bounded_and_privacy_filtered(self):
        p = report(play('rate.result', 'phase=pcm_fresh preWrite=route_settling readinessWaitMs=300'))['playback_ops'][0]
        for where in (p['rate_result'], p['control_timeline'][0]):
            self.assertEqual(where['preWrite'], 'route_settling')
            self.assertEqual(where['readinessWaitMs'], 300)
        p = report(play('rate.result', 'phase=timeout preWrite=SECRET readinessWaitMs=-1'))['playback_ops'][0]
        for where in (p['rate_result'], p['control_timeline'][0]):
            self.assertNotIn('SECRET', str(where))
            self.assertNotIn('readinessWaitMs', where)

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

    def test_promoted_session_keeps_identity_and_output_without_claiming_sound(self):
        def row(stage, fields, op=10, t=0):
            return play(stage, fields, op=op, gen=6, track=8, t=t).replace('lane=blendB', 'lane=promoted')
        t = 't4-16a5'
        r = report(blend('05:21:41.679', 'PROMOTE_PRIMARY_DECK_SWITCHED', 18342, tid=t),
                   row('handoff', 'blendId=' + t),
                   row('output.attached', 'condition=settling sampleScope=preEpoch outDb=-999 slot=0'),
                   row('output.released', 'condition=liveTap sampleScope=current outDb=-5 slot=0 audioTracks=1 enabledAudio=1 tappedEnabled=1 route=a2dp', t=372),
                   row('output.monitor', 'condition=liveTap sampleScope=current outDb=-3 slot=0 route=a2dp', t=15088),
                   row('output.monitor', 'condition=noBlock sampleScope=missing outDb=-999 slot=1', op=11, t=16000))
        self.assertEqual(r['playback_ops'][0]['blend_id'], t)
        o = r['playback_ops'][0]['observed_output']
        self.assertNotIn('outDb', o['checkpoints']['output.attached'])
        self.assertEqual(o['checkpoints']['output.released']['tappedEnabled'], 1)
        self.assertEqual((o['checkpoints']['output.monitor']['elapsedMs'], o['checkpoints']['output.monitor']['outDb']), (15088, -3))
        self.assertNotIn('blend_id', r['playback_ops'][1])
        self.assertFalse(o['acoustic_measurement'])

    def test_handoff_correlation_strict_privacy_and_legacy_no_guess(self):
        secret = 'NOT-A-TRANSITION'
        r = report(play('handoff', 'blendId=t5-fafe'),  # blendB cannot certify a handoff
                   play('handoff', 'blendId='+secret, op=2).replace('lane=blendB','lane=promoted'),
                   play('handoff', op=3).replace('lane=blendB','lane=promoted'),
                   play('output.released', 'sampleScope=invalid inDb=-10 outDb=-15 route='+secret, op=3))
        self.assertNotIn(secret, json.dumps(r))
        self.assertTrue(all('blend_id' not in p for p in r['playback_ops']))
        self.assertNotIn('outDb', r['playback_ops'][-1]['observed_output']['checkpoints']['output.released'])

    def test_two_silent_markers_survive_seek_and_later_positive_answer(self):
        r = report(play('output.marker','marker=1 sampleScope=current outDb=0', t=1000),
                   play('output.outcome','marker=1 markOp=1 nowOp=1 heard=0',t=2000),
                   play('output.marker','marker=2 sampleScope=current outDb=0',t=3000),
                   play('output.outcome','marker=2 markOp=1 nowOp=1 heard=0',t=4000),
                   play('output.marker','marker=3 sampleScope=current outDb=0',t=5000),
                   play('output.action','marker=3 nowOp=1 action=seek',t=6000),
                   play('output.outcome','marker=3 markOp=1 nowOp=1 heard=1',t=7000),
                   play('output.marker','marker=4 sampleScope=current outDb=-120',t=8000),
                   play('output.outcome','marker=4 markOp=1 nowOp=2 heard=1',t=9000))
        reports = r['playback_ops'][0]['observed_output']['user_reports']
        self.assertEqual([x['outcome'] for x in reports],['0','0','1','different_op'])
        self.assertEqual(reports[2]['last_action'], {'kind':'seek', 'atMs':6000})

    def test_host_rejected_is_not_missing_pcm(self):
        deck = 'state=playing render=PCM(age_ms=12,in=1,out=1)'
        for reason in ('нет_вывода_B', 'сменилась_дека'):
            t = report(blend('05:00:00.001','PROMOTE_REJECTED',1,deck,'reason=ownership'),
                       blend('05:00:00.002','TRANSITION_FAILED',2,deck,'reason='+reason))['transitions'][0]
            self.assertEqual((t['reason'], t['host_refusal_at_ms'], t['first_b_pcm_signal_at_ms']), ('сменилась_дека',1,1))

    def test_legacy_marker_snapshot_has_same_scope_filter_and_load_action(self):
        for scope,db in [('preEpoch',-9),('seekPending',-999),('invalid',0),('current',-999),('missing',-11),('current',-10)]:
            o = report(play('output.marker',f'marker=1 slot=0 sampleScope={scope} inDb={db} outDb={db}'),
                       play('output.action','marker=1 action=load nowOp=1'))['playback_ops'][0]['observed_output']
            for snap in [o['marker_snapshot'],o['user_reports'][0]['snapshot']]:
                self.assertEqual('outDb' in snap, scope=='current' and db != -999)
                self.assertEqual('inDb' in snap, scope=='current' and db != -999)
            self.assertEqual(o['user_reports'][0]['last_action']['kind'],'load')

    def test_same_epoch_but_paused_old_sample_is_not_attributed_to_marker(self):
        for age in (-1, 1500, 16730):
            o = report(play('output.marker',f'marker=1 sampleScope=current condition=inactive sampleAgeMs={age} inDb=-120 outDb=-120'))['playback_ops'][0]['observed_output']
            for snap in (o['marker_snapshot'],o['user_reports'][0]['snapshot']):
                self.assertEqual(snap['sampleAgeMs'],age)
                self.assertNotIn('outDb',snap)

    def test_outcome_snapshot_only_for_measured_original_attempt(self):
        for now_op, age, expect in [(1, 21, True), (1, 1700, False), (2, 20, False)]:
            p = report(play('output.marker','marker=1', t=100),
                       play('output.outcome',f'marker=1 markOp=1 nowOp={now_op} heard=1 condition=liveTap sampleScope=current sampleAgeMs={age} outDb=-3 route=a2dp',t=200))['playback_ops'][0]
            r = p['observed_output']['user_reports'][0]
            self.assertEqual('outcome_snapshot' in r, now_op == 1)
            self.assertEqual('outDb' in r.get('outcome_snapshot',{}), expect)
            if now_op == 1:
                self.assertEqual(r['outcome_snapshot']['elapsedMs'], 200)
                self.assertEqual(r['outcome_snapshot']['route'], 'a2dp')
        changed = report(play('output.marker','marker=1'), play('output.outcome','marker=1 markOp=1 nowOp=1 sameItem=0 heard=1'))['playback_ops'][0]['observed_output']
        self.assertEqual(changed['user_reports'][0]['outcome'], 'different_item')
        self.assertNotIn('last_user_outcome', changed)
        old = report(play('output.marker','marker=1'),play('output.outcome','marker=1 markOp=1 nowOp=1 heard=1'))
        self.assertNotIn('outcome_snapshot', old['playback_ops'][0]['observed_output']['user_reports'][0])

    def test_interruption_events_are_ordered_per_attempt_not_commanded_play(self):
        rows = [play('session.interruption.began', 'reason=2', t=210),
                play('session.interruption.ended','shouldResume=1',t=230),
                play('session.interruption.began', t=240),
                play('session.interruption.ended','shouldResume=0',t=260,op=2,gen=3)]
        one, two = report(*rows)['playback_ops']
        self.assertEqual(one['interruptions'], [{'atMs':210,'phase':'began','reason':2},
                          {'atMs':230,'phase':'ended','shouldResume':True}, {'atMs':240,'phase':'began'}])
        self.assertEqual(two['interruptions'], [{'atMs':260,'phase':'ended','shouldResume':False}])
        self.assertNotIn('play.requested', one['first_ms'])
        self.assertEqual(len(report(*rows[:1]*12)['playback_ops'][0]['interruptions']), 8)

    def test_session_signals_redact_names_bound_history_and_read_legacy(self):
        rows = [play('session.volume', 'systemVolumeMilli=300', t=t) for t in range(20)]
        rows += [play('session.route','route=hfp previous=a2dp reason=3 channels=1', t=21),
                 play('session.media_lost', t=22), play('session.media_reset', t=23),
                 play('session.route','route=PRIVATE previous=PRIVATE reason=999999 systemVolumeMilli=-5', t=24)]
        events = report(*rows)['playback_ops'][0]['session_signals']
        self.assertEqual(len(events), 16)
        self.assertEqual(events[0]['systemVolumeMilli'], 300)
        self.assertEqual(events[-4], {'atMs':21,'event':'session.route','previous':'a2dp','route':'hfp','reason':3,'channels':1})
        self.assertEqual(events[-3]['event'], 'session.media_lost')
        self.assertEqual(events[-2]['event'], 'session.media_reset')
        self.assertNotIn('PRIVATE', json.dumps(events))
        self.assertNotIn('reason', events[-1])
        old = report(play('session.route','outputs=1 channels=2'))['playback_ops'][0]['session_signals'][0]
        self.assertNotIn('route', old)  # can't infer A2DP from stereo alone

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
