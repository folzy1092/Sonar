"""Offline summarizer for one iPhone Sonar session. Output only allowlisted fields."""
import argparse
from collections import Counter
import json
import re
import sys

LIMIT = 2 * 1024 * 1024
ROW = re.compile(r'^([0-2][0-9]):([0-5][0-9]):([0-5][0-9])\.([0-9]{3}) (INFO|WARN|ERROR|CRASH|PLAY) +(.+)$')
BLEND = re.compile(r'^BLEND ([A-Z_]{1,48}) id=(t[0-9]{1,9}-[a-fA-F0-9]{4}) \+([0-9]{1,9}) op=[0-9]{1,9} active=[AB]→[AB] decks=[0-2] \| A: .*? \| B: (.*)$')
PLAY = re.compile(r'^op=([0-9]{1,9}) track=([0-9]{1,9}) gen=([0-9]{1,9}) lane=(current|preload|blendB|promoted) \+([0-9]{1,9})ms ([a-z._]{1,40})(?: (.*))?$')
RATE = re.compile(r'^скорость после сведения: ([0-9]\.[0-9]{3})→([0-9]\.[0-9]{3}) · звук через ([0-9]{1,6}) мс')
PCM = re.compile(r'\brender=PCM\(age_ms=([0-9]{1,9}),in=[01?],out=([01?])\)')
REASONS = {'нет_вывода_B', 'потерян_вывод_B', 'таймаут_подготовки_B', 'прервано', 'нет_PCM_HLS',
           'поздняя_загрузка', 'ошибка_B', 'сменилась_дека'}
ISSUES = {'cancelled', 'offline', 'connection_lost', 'timeout', 'dns', 'connect', 'transport',
          'rejected_401', 'http', 'av', 'media', 'audio', 'other', 'unknown'}
SERVICES = {'sc', 'ym', 'yt', 'vk', 'sp', 'local'}
TRANSPORT = {-999: 'cancelled', -1001: 'timeout', -1003: 'dns', -1004: 'connect',
             -1005: 'connection_lost', -1006: 'dns', -1009: 'offline', -1200: 'tls'}
PLAYS = {'resolve.begin', 'resolve.ok', 'resolve.failed', 'resolve.retry', 'retry.failed', 'resolve.stale',
         'resolve.stale_error', 'retry.stale_error', 'resolve.discarded', 'blend.cancelled', 'blend.hls_natural_end',
         'http.begin', 'http.response', 'http.transport', 'ready.wait', 'ready.rejected', 'seek.begin',
         'seek.rejected', 'deck.prepared', 'clock.advanced', 'clock.not_observed', 'pcm.observed',
         'pcm.not_observed', 'pcm.unavailable', 'handoff', 'rate.return', 'rate.result', 'item.status', 'item.attached',
         'session.route', 'session.volume', 'session.media_lost', 'session.media_reset',
         'session.interruption.began', 'session.interruption.ended', 'session.category.failed', 'session.activate.failed', 'player.control',
         'play.requested', 'play.not_requested', 'output.flight', 'output.monitor', 'output.stale', 'output.dsp_silent', 'output.unknown',
         'output.post_marker', 'output.post_missed', 'output.seek_begin', 'output.seek_complete',
         'output.recovered', 'output.marker', 'output.outcome', 'output.action', 'output.attached', 'output.unheld', 'output.released',
         'retire.armed','retire.ineligible','retire.park','retire.pause','retire.detach','retire.legacy','output.retire_park','output.retire_pause'}
ROUTE_FAMILIES = {'a2dp','hfp','bt_le','speaker','receiver','headphones','none','other'}
OUTPUT_STATES = {'inactive', 'hls', 'settling', 'seeking', 'noTap', 'invalidBuffer', 'noBlock', 'staleTap', 'quietInput',
                 'attenuated', 'liveTap', 'unmeasured', 'delayedPoll'}


def fields(text):
    return dict(word.split('=', 1) for word in text.split() if '=' in word)


def number(value):
    return int(value) if re.fullmatch(r'-?[0-9]{1,9}', value or '') else None


def allowed(value, vocabulary):
    return value if value in vocabulary else 'other'


def measurement(summary, key, value):
    if value is not None and value >= 0:
        item = summary.setdefault(key, {'count': 0, 'max_ms': 0})
        item['count'] += 1
        item['max_ms'] = max(item['max_ms'], value)


def blend_row(transitions, match):
    event, tid, elapsed, tail = match.groups()
    t = transitions.setdefault(tid, {'id': tid, 'status': 'incomplete', 'b_states': Counter(),
                                     'first_b_pcm_signal_at_ms': None, 'last_event_at_ms': None})
    elapsed = int(elapsed)
    t['last_event_at_ms'] = elapsed
    # Display metadata precedes the final ' bpm=' marker; never inspect a title as deck telemetry.
    deck, _, extra = tail.partition(' | ')
    telemetry = deck.rsplit(' bpm=', 1)[-1] if ' bpm=' in deck else (deck if deck.startswith('state=') else '')
    state = fields(telemetry).get('state', '').split('(', 1)[0]
    state = allowed(state, {'playing', 'paused', 'waiting', 'buffering', 'released', 'none', 'stopped'})
    t['b_states'][state] += 1
    pcm = PCM.search(telemetry)
    if pcm and int(pcm[1]) <= 250 and pcm[2] == '1' and state == 'playing':
        if t['first_b_pcm_signal_at_ms'] is None:
            t['first_b_pcm_signal_at_ms'] = elapsed
    f = fields(extra)
    if event in ('TRANSITION_STARTED', 'TRANSITION_PREROLL_STARTED', 'TRANSITION_SECOND_DECK_STARTED',
                 'TRANSITION_CROSSFADE_STARTED', 'PROMOTE_PRIMARY_DECK_SWITCHED'):
        t.setdefault('first_ms', {}).setdefault(event, elapsed)
    elif event == 'TRANSITION_PREROLL_COMPLETED' and f.get('ok') in ('0', '1'):
        t['preroll_ok'] = f['ok'] == '1'
        t['preroll_done_at_ms'] = elapsed
    elif event == 'PROMOTE_REJECTED' and f.get('reason') == 'ownership':
        t['host_refusal_at_ms'] = elapsed
    elif event == 'TRANSITION_FAILED':
        t.update(status='failed', reason=allowed(f.get('reason'), REASONS))
        # Older controllers used the generic no-output reason even after a synchronous host refusal.
        if 'host_refusal_at_ms' in t and t['reason'] == 'нет_вывода_B':
            t['reason'] = 'сменилась_дека'
        if f.get('reason') == 'прервано':
            t['status'] = 'interrupted'
    elif event == 'TRANSITION_COMPLETED':
        t['status'] = 'interrupted_after_handoff' if f.get('aborted') == '1' else 'completed'
    elif event == 'PROMOTE_COMPLETED':
        t['promote_done_at_ms'] = elapsed
    elif event in ('DECK_STALL', 'AUDIO_GAP'):
        side = allowed(f.get('deck'), {'A', 'B', 'current'})
        if event == 'DECK_STALL' or f.get('source') == 'tap':
            key = 'clock_stall' if event == 'DECK_STALL' else 'tap_gap_proxy'
            measurement(t, key + '_' + side, number(f.get('ms')))
    return tid, event


def output_snapshot(f, elapsed):
    # Scalar allowlist. Retain the tap source time vs. item clock independently of user-reported sound.
    snap = {'elapsedMs': elapsed}
    for key in ('slot','epoch','deckSerial','owner','itemOwner','hasMix','audioTracks','enabledAudio','tappedTracks',
                'tappedEnabled','sampleAgeMs','posMs','deltaMs','state','rateMilli','volumeMilli','systemVolumeMilli',
                'muted','intent','channels','sessionPrepared','interrupted','hold','duck','externalPlayback',
                'categoryPlayback','modeDefault','secondaryHint','routeLatencyMs','prepares','unprepares','validBlocks','badBlocks'):
        if (v := number(f.get(key))) is not None:
            snap[key] = v
    for key, vocab in (('condition', OUTPUT_STATES), ('sampleScope', {'current','preEpoch','invalid','missing','seekPending'}),
                       ('route', ROUTE_FAMILIES)):
        if key in f:
            snap[key] = allowed(f[key], vocab)
    # A same-epoch sample can be seconds old (e.g. a marker pressed on pause).
    # Match the native stale threshold. Older partial rows without an age retain their explicit scope.
    age = snap.get('sampleAgeMs')
    if snap.get('sampleScope') == 'current' and (age is None or 0 <= age < 1500) and snap.get('condition') != 'staleTap':
        for key in ('inDb','outDb'):
            if (v := number(f.get(key))) is not None and -120 <= v <= 24:
                snap[key] = v
        for key in ('tapSourceMs','tapMinusItemMs','dipMilli','fxMask','program'):
            if (v := number(f.get(key))) is not None:
                snap[key] = v
    if f.get('backend') in ('avplayer', 'render'):
        snap['backend'] = f['backend']
    if f.get('backend') == 'render':
        for k in ('mixerFrames', 'peakLeftMilli', 'peakRightMilli', 'underruns', 'seeking'):
            v = number(f.get(k))
            if v is not None and v >= 0:
                snap[k] = v
    return snap


FLIGHT_PHASES = {1:'incoming_handoff', 2:'outgoing_retirement', 3:'early', 4:'middle', 5:'late',
                 6:'marked_no_sound', 7:'outcome', 8:'manual_export',9:'peer_at_mark',10:'peer_at_outcome',11:'peer_at_export',
                 12:'after_marker',13:'peer_after_marker'}
FLIGHT_INTS = set('''voiceGainMilli voicePlaying sampleAgeMs inDb outDb underruns oldOp path slot deckSerial epoch graphAgeMs fenceAgeMs seekPending posMs state rateMilli
volumeMilli muted intent interrupted hold duck ramp systemVolumeMilli captureMs livePhase liveAgeMs
bufferAheadMs itemStatus empty keepUp ranges fromMs toMs bins otherGraph crossEdge dropTotal
firstMs lastMs valid invalid unknown quiet atten signal frames requested drops cadenceMs budgetMs sourceMs
dspMs cadenceEndMs sourceCode firstMediaMs lastMediaMs programBlocks dipBlocks geomMask sourceFlags inputMaxDb outputMaxDb reduced omitted detail heard routeChannels systemMono routeSampleRateHz routeBufferUsec routeLatencyUsec
channelMask layoutMask prePairs preRejected preLDb preRDb preCorrMilli preHotLMilli preHotRMilli postPairs postRejected postLDb postRDb postCorrMilli postHotLMilli postHotRMilli'''.split())
RATE_PREWRITE_STATES = {'steady', 'transport_waiting', 'pcm_stale', 'route_settling', 'next_transition'}
CONTROL_EVENTS = {'handoff','player.control','item.status','resolve.begin','resolve.ok','resolve.failed','ready.rejected',
                  'rate.result','rate.return','output.action','output.marker','output.outcome','session.volume',
                  'session.route','session.interruption.began','session.interruption.ended','session.media_lost',
                  'session.media_reset','play.requested','play.not_requested',
                  'retire.armed','retire.ineligible','retire.park','retire.pause','retire.detach','retire.legacy','output.retire_park','output.retire_pause'}


def bounded_scalar(key, raw):
    if key in {'sourceCode','sourceFlags'}:
        if not re.fullmatch(r'-?[0-9]{1,10}',raw or ''):
            return None
        n = int(raw)
        lo, hi = (-2**31,2**31-1) if key=='sourceCode' else (0,2**32-1)
        return n if lo<=n<=hi else None
    n = number(raw)
    if n is None:
        return None
    if key in {'inDb','outDb','inputMaxDb','outputMaxDb','preLDb','preRDb','postLDb','postRDb'}:
        return n if -120<=n<=24 else None
    if key in {'preCorrMilli','postCorrMilli'}:
        return n if -1000<=n<=1000 else None
    if key in {'preHotLMilli','preHotRMilli','postHotLMilli','postHotRMilli'}:
        return n if 0<=n<=1000 else None
    if key in {'muted','intent','interrupted','hold','duck','ramp','seekPending','keepUp','empty','shouldResume','sameItem','detail','protectedMute','applied','forced','delayedPause','systemMono'}:
        return n if n in (0,1) else None
    if key in {'slot','path','state','itemStatus','livePhase','heard','phase'}:
        return n if -1 <= n <= 8 else None
    if key in {'systemVolumeMilli','volumeMilli'}:
        return n if 0 <= n <= 1000 else None
    if key in {'actualMilli','goalMilli','temporaryMilli','previousMilli','fromMilli','requestedMilli','rateMilli'}:
        return n if -1 <= n <= 10000 else None
    if key == 'readinessWaitMs':
        return n if 0 <= n <= 86_400_000 else None
    if key in {'reason','geomMask','sourceFlags','channels','step'}:
        return n if -1 <= n <= 512 else None
    if key in {'firstMs','lastMs','fromMs','toMs','cadenceEndMs'}:
        return n if -46000 <= n <= 0 else None
    return n if -1 <= n <= 86_400_000 else None


def view_control(p, event, f, elapsed):
    if event not in CONTROL_EVENTS:
        return
    t = p.setdefault('control_timeline', [])
    row = {'atMs':elapsed, 'event':event}
    for k in ('rateMilli','previousMilli','actualMilli','goalMilli','temporaryMilli','systemVolumeMilli',
              'heard','marker','nowOp','markOp','sameItem','reason','shouldResume','state','channels',
              'bufferAheadMs','keepUp','itemStatus','empty','ranges','waitedMs','writeMs','step','protectedMute',
              'requestedMilli','fromMilli','applied','forced','delayedPause','tailMediaMs','readinessWaitMs'):
        if (v := bounded_scalar(k,f.get(k))) is not None:
            row[k] = v
    for k, vocab in (('waiting',{'buffer_rate','minimize_stalls','no_item','none','other'}),('route', ROUTE_FAMILIES),
                     ('previous',ROUTE_FAMILIES),('action',{'seek','resume','pause','load','next','previous'}),
                     ('source',{'local','file','hls'}),('phase',{'pcm_fresh','hls_transport','timeout','stopped'}),
                     ('preWrite',RATE_PREWRITE_STATES)):
        if k in f:
            row[k] = allowed(f[k], vocab)
    t.append(row)
    if len(t) > 96:
        del t[0]
        p['control_events_omitted'] = p.get('control_events_omitted', 0) + 1


def flight_row(p, f, elapsed):
    phase, marker = number(f.get('phase')), number(f.get('marker'))
    if phase not in FLIGHT_PHASES or marker is None or marker < 0:
        return
    flights = p.setdefault('flights', [])
    # Native writer emits one complete chunk atomically. Never associate a bin with a different mark.
    if 'captureMs' in f:
        v = {'phase':FLIGHT_PHASES[phase], 'marker':marker, 'recordedMs':elapsed, 'bins':[], 'hotspots':[],
             'host':{k:v for k in FLIGHT_INTS if k in f and (v := bounded_scalar(k,f[k])) is not None}}
        v['host']['route'] = allowed(f.get('route'), ROUTE_FAMILIES)
        flights.append(v)
        if len(flights) > 24:
            del flights[0]
            p['flights_omitted'] = p.get('flights_omitted',0)+1
        return
    if not flights:
        return
    v = flights[-1]
    if v['phase'] != FLIGHT_PHASES[phase] or v['marker'] != marker or v['recordedMs'] != elapsed:
        return
    if (missing := number(f.get('omitted'))) is not None and missing > 0:
        v['rows_omitted'] = missing
    elif 'fromMs' in f or f.get('detail') == '1':
        dst = v['hotspots'] if 'detail' in f else v['bins']
        if len(dst) < 12:
            dst.append({k:v for k in FLIGHT_INTS if k in f and (v := bounded_scalar(k,f[k])) is not None})


def finish_flight(v):
    h, bins = v['host'], v['bins']
    tests = []
    # Observations are for this one deck/window. They are not diagnoses of the whole acoustic mix.
    if h.get('path') == 3:
        tests.append('player_item_mismatch_at_capture')
    if h.get('interrupted') == 1:
        tests.append('session_interrupted_at_capture')
    if h.get('state') == 1 and h.get('empty') == 1 and h.get('bufferAheadMs',-1) == 0:
        tests.append('player_waiting_empty_buffer_at_capture')
    if h.get('muted') == 1 or h.get('volumeMilli') == 0 or h.get('systemVolumeMilli') == 0:
        tests.append('mute_or_zero_volume_at_capture')
    if h.get('path') == 1:
        tests.append('hls_no_tap_measurement')
    if h.get('livePhase') in (1,2) and h.get('liveAgeMs',-1) >= 500:
        tests.append('source_call_pending_at_capture' if h['livePhase']==1 else 'post_source_callback_pending_at_capture')
    if any(b.get('invalid',0)>0 for b in bins):
        tests.append('invalid_source_or_buffer_observed')
    if any(b.get('atten',0)>0 for b in bins):
        tests.append('input_to_output_attenuation_observed')
    if any(b.get('budgetMs',-1)>0 and b.get('cadenceMs',0) > b['budgetMs']+20 for b in bins):
        tests.append('callback_cadence_gap_observed')
    if any(b.get('signal',0)>0 for b in bins):
        tests.append('paired_digital_signal_in_observed_blocks')
    age = h.get('fenceAgeMs',-1)
    for b in bins:
        b['fence_scope'] = ('unknown' if age < 0 or 'toMs' not in b or 'fromMs' not in b else
                            'before' if b['toMs'] < -age else 'straddles' if b['fromMs'] < -age else 'after')
    v['observations'] = tests
    # Narrow the scope only when there is a human "no sound" marker. A checkpoint without a marker
    # is not an incident, and a single healthy tap cannot absolve later or unobserved segments.
    if v['phase']=='marked_no_sound':
        recent = [b for b in bins if b.get('fence_scope')=='after' and -2100 <= b.get('fromMs',-100000)
                  and b.get('bins',0)>0 and b.get('drops')==0 and b.get('otherGraph')==0]
        if h.get('path')==3:
            answer='host_item_ownership_mismatch'
        elif h.get('interrupted')==1:
            answer='session_interruption_present'
        elif h.get('state')==1 and h.get('empty')==1 and h.get('bufferAheadMs')==0:
            answer='player_waiting_with_empty_buffer'
        elif h.get('muted')==1 or h.get('volumeMilli')==0 or h.get('systemVolumeMilli')==0:
            answer='mute_or_zero_level_present'
        elif h.get('path')!=0 or h.get('seekPending')!=0:
            answer='insufficient_signal_coverage'
        elif any(b.get('invalid',0)>0 for b in recent):
            answer='source_or_format_error_observed_near_mark'
        elif any(b.get('atten',0)>0 for b in recent):
            answer='attenuation_between_tap_input_and_output_near_mark'
        elif recent and any(b.get('signal',0)>0 for b in recent):
            answer='nonquiet_output_seen_at_tap_device_unobservable'
        else:
            answer='insufficient_signal_coverage'
        v['localization'] = answer

    v['coverage'] = 'sampled_bins_with_unknown_intervals' if any(b.get('bins',0)>0 for b in bins) else 'no_matching_bins'
    if h.get('path') == 5:
        v['coverage'] = 'render_voice_snapshot_only'
    v['physical_output'] = 'not_measured'
    if v['phase'].startswith('peer_'):
        v['scope']='peer_deck_only'
    if v['phase']=='outgoing_retirement':
        v['scope'] = 'old_deck_only'


def playback_row(ops, counters, match):
    op, track, gen, lane, elapsed, event, tail = match.groups()
    # Do not silently combine different operations, even from a malformed/concatenated export.
    key = (int(op), int(track), int(gen), lane)
    p = ops.setdefault(key, {'op': key[0], 'local_track': key[1], 'gen': key[2], 'lane': lane,
                             'first_ms': {}, 'issues': Counter()})
    if event not in PLAYS:
        counters['input']['unknown_play_stages'] += 1
        return
    elapsed = int(elapsed)
    p['first_ms'].setdefault(event, elapsed)
    f = fields(tail or '')
    if event == 'output.flight':
        flight_row(p, f, elapsed)
        return
    view_control(p, event, f, elapsed)
    if event == 'handoff' and lane == 'promoted' and re.fullmatch(r't[0-9]{1,9}-[a-f0-9]{4}', f.get('blendId','')):
        p['blend_id'] = f['blendId']  # explicit only; never join via timestamp, slot reuse or nearby metadata
    if event in ('session.route', 'session.volume', 'session.media_lost', 'session.media_reset'):
        entries = p.setdefault('session_signals', [])
        entry = {'atMs': elapsed, 'event': event}
        for name, upper in (('reason', 255), ('channels', 128), ('systemVolumeMilli', 1000)):
            if (v := number(f.get(name))) is not None and 0 <= v <= upper:
                entry[name] = v
        for name in ('route', 'previous'):
            if name in f:
                entry[name] = allowed(f[name], ROUTE_FAMILIES)
        entries.append(entry)
        del entries[:-16]
        return
    if event in ('session.interruption.began', 'session.interruption.ended'):
        entries = p.setdefault('interruptions', [])
        entry = {'atMs': elapsed, 'phase': event.rsplit('.', 1)[1]}
        if entry['phase'] == 'began' and (v := number(f.get('reason'))) is not None and 0 <= v <= 255:
            entry['reason'] = v  # optional, supplied by iOS; not the identity of another app
        if entry['phase'] == 'ended' and f.get('shouldResume') in ('0', '1'):
            entry['shouldResume'] = f['shouldResume'] == '1'  # OS hint, not proof of resumption
        entries.append(entry)
        del entries[:-8]
        return
    if event.startswith('output.'):
        o = p.setdefault('observed_output', {'conditions': Counter(), 'acoustic_measurement': False})
        if 'condition' in f:
            o['conditions'][allowed(f['condition'], OUTPUT_STATES)] += 1
        age = number(f.get('sampleAgeMs'))
        if age is not None and age >= 0:
            o['max_pcm_age_ms'] = max(o.get('max_pcm_age_ms', 0), age)
        if event in ('output.attached','output.unheld','output.released','output.monitor','output.stale','output.unknown','output.dsp_silent','output.retire_park','output.retire_pause'):
            o.setdefault('checkpoints', {})[event] = output_snapshot(f, elapsed)  # latest per fixed stage
        marker = number(f.get('marker'))
        if event == 'output.marker' and marker is not None and marker > 0:
            reports = o.setdefault('user_reports', [])
            reports.append({'marker': marker, 'snapshot': output_snapshot(f, elapsed)})
            del reports[:-8]  # bounded history, not just the final "heard" response
        elif event in ('output.post_marker','output.post_missed','output.seek_begin','output.seek_complete') and marker is not None:
            row = next((r for r in reversed(o.get('user_reports', [])) if r['marker'] == marker), None)
            if row and elapsed >= row['snapshot']['elapsedMs']:
                since, ticket = number(f.get('sinceMarkMs')), number(f.get('ticket'))
                if event == 'output.post_marker' and since is not None and 2000 <= since <= 3000:
                    row['post_snapshot'] = {**output_snapshot(f, elapsed), 'sinceMarkMs': since}
                elif event == 'output.post_missed' and since is not None and since >= 0:
                    row['post_missed_ms'] = since
                    row['post_missed_reason'] = allowed(f.get('reason'), {'owner_changed','new_marker','route_changed','interruption','media_lost','media_reset','graph_changed','late_wake'})
                elif event == 'output.seek_begin' and ticket is not None and ticket > 0:
                    row['seek'] = {'ticket':ticket, 'beganMs':elapsed}
                elif event == 'output.seek_complete' and row.get('seek', {}).get('ticket') == ticket and ticket is not None:
                    duration = number(f.get('seekMs'))
                    if f.get('finished') in ('0','1') and duration is not None and duration >= 0 and elapsed >= row['seek']['beganMs']:
                        row['seek'].update(finished=f['finished']=='1', completedMs=elapsed, durationMs=duration)
        elif event in ('output.action','output.outcome') and marker is not None:
            report = next((r for r in reversed(o.get('user_reports', [])) if r['marker'] == marker), None)
            if report is not None:
                # A deferred answer may belong to a different song. Never credit this item's recovery.
                same_op = number(f.get('nowOp')) == key[0] and f.get('sameItem', '1') == '1'
                if event == 'output.action' and same_op:
                    report['last_action'] = {'kind': allowed(f.get('action'), {'seek','resume','pause','load','next','previous'}), 'atMs': elapsed}
                if event == 'output.outcome' and number(f.get('markOp')) == key[0]:
                    if same_op and 'condition' in f:
                        report['outcome_snapshot'] = output_snapshot(f, elapsed)
                    report['outcome'] = allowed(f.get('heard'), {'-1','0','1'}) if same_op else ('different_item' if number(f.get('nowOp')) == key[0] else 'different_op')
        if event == 'output.outcome' and f.get('sameItem', '1') == '1' and f.get('heard') in ('0', '1', '-1') and (
                'nowOp' not in f or (number(f.get('nowOp')) == key[0] and number(f.get('markOp')) == key[0])):
            o['last_user_outcome'] = {'1': 'heard', '0': 'still_silent', '-1': 'unspecified'}[f['heard']]
        if event == 'output.marker':
            # Values at the human-reported incident, not an alleged root cause.
            o['last_mark_ms'] = elapsed
            safe = output_snapshot(f, elapsed)
            o['marker_snapshot'] = {k: safe[k] for k in ('slot','sampleAgeMs','inDb','outDb','systemVolumeMilli','deltaMs','sampleScope') if k in safe}
        return
    service = allowed(f.get('svc'), SERVICES)
    if event == 'http.response':
        status = number(f.get('status'))
        label = str(status) if status is not None and 100 <= status <= 599 else 'unknown'
        counters['http_responses'][service + ':' + label] += 1
    if event == 'http.transport':
        reason = TRANSPORT.get(number(f.get('urlCode')), 'other')
        counters['transport_events'][service + ':' + reason] += 1
    if event in ('resolve.failed', 'retry.failed', 'ready.rejected', 'seek.rejected',
                 'resolve.stale_error', 'retry.stale_error', 'resolve.discarded', 'resolve.stale', 'blend.cancelled'):
        stale = event in ('resolve.stale_error', 'retry.stale_error', 'resolve.stale') or f.get('owns') == '0'
        why = allowed(f.get('error'), ISSUES)
        group = 'stale' if stale else 'cancelled' if why == 'cancelled' or event == 'blend.cancelled' else event
        p['issues'][group + (':' + why if 'error' in f else '')] += 1
    if event == 'rate.result':
        p['rate_result'] = {'phase': allowed(f.get('phase'), {'pcm_fresh', 'hls_transport', 'timeout', 'stopped'})}
        if 'preWrite' in f:
            p['rate_result']['preWrite'] = allowed(f.get('preWrite'), RATE_PREWRITE_STATES)
        for name in ('waitedMs', 'writeMs', 'fromMilli', 'requestedMilli', 'actualMilli', 'readinessWaitMs'):
            n = number(f.get(name))
            if n is not None and 0 <= n <= (86400000 if name.endswith('Ms') else 10000):
                p['rate_result'][name] = n
    if event == 'rate.return':
        p['last_rate_milli'] = {k: v for k in ('previousMilli', 'actualMilli', 'goalMilli', 'temporaryMilli')
                                if (v := number(f.get(k))) is not None and -1 <= v <= 10000}


def legacy_notice(counters, msg):
    # Counts of stamped lines, NOT distinct requests and NOT joined to a nearby transition.
    service = 'sc' if msg.startswith('SoundCloud:') else 'sonar' if msg.startswith('«сейчас играет» не ушло:') else 'unattributed'
    if service == 'sc':
        reason = ('silent_login' if msg.startswith('SoundCloud: тихий вход') else
                  'no_alternate_login' if 'на сервере другого входа нет' in msg else None)
        if reason:
            counters['legacy_auth_notes'][reason] += 1
    if service in ('sc', 'sonar'):
        code = re.search(r'(?:\bHTTP |^SoundCloud: |но )([45][0-9]{2})\b', msg)
        if code:
            counters['legacy_http_error_mentions'][service + ':' + code[1]] += 1
    # Only an explicit network-error context. Provider refs/titles can also contain negative numbers.
    if service == 'sonar' or 'NSURLErrorDomain' in msg or ('APIError' in msg and 'network' in msg):
        code = re.search(r'(?<![0-9])(-[0-9]{3,4})(?![0-9])', msg)
        why = TRANSPORT.get(int(code[1]), 'other') if code else None
        if why or ('network' in msg and 'APIError' in msg):
            counters['legacy_transport_mentions'][service + ':' + (why or 'unspecified')] += 1


# PCM100 v1 is a sparse numeric CSV. Explicit section and exact known header/columns; do not
# echo unexpected text (possibly copied provider metadata). The default JSON is a small index.
PCM100_SECTION = b'PCM100 (relative ms; no acoustic output)'
PCM100_KEYS = 'op gen phase marker atMs slot path serial epoch graphAgeMs windowMs otherGraph edge dropTotal rows omitted'.split()
PCM100_COLS = 'firstMs,lastMs,valid,invalid,unknown,signal,quiet,reduced,atten,inputMaxDb,outputMaxDb,cadenceMs,budgetMs,cadenceEndMs,sourceMs,dspMs,drops,sourceCode,geomMask'
PCM100_V2_COLS = PCM100_COLS + ',channelMask,layoutMask,prePairs,preRejected,preLDb,preRDb,preCorrMilli,preHotLMilli,preHotRMilli,postPairs,postRejected,postLDb,postRDb,postCorrMilli,postHotLMilli,postHotRMilli'
def pcm100_index(lines, include):
    idx, cur, columns, active, last = [], None, False, False, None
    for line in lines:
        if line == b'ACTIONS':
            break
        if line == PCM100_SECTION:
            active, cur, columns = True, None, False
            continue
        if not active:
            continue
        if line.startswith((b'PCM100 v1 ', b'PCM100 v2 ')):
            schema = PCM100_V2_COLS if line.startswith(b'PCM100 v2 ') else PCM100_COLS
            cur, columns, last = None, False, None
            if len(line)>768 or len(idx)>=8:
                continue
            words = line.split()[2:]
            if len(words) != len(PCM100_KEYS):
                continue
            nums=[]
            for key, word in zip(PCM100_KEYS,words):
                prefix = key.encode() + b'='
                if not word.startswith(prefix) or not re.fullmatch(rb'-?[0-9]{1,19}', word[len(prefix):]):
                    break
                nums.append(int(word[len(prefix):]))
            if len(nums) != len(words):
                continue
            meta = dict(zip(PCM100_KEYS,nums))
            post = meta['phase'] in (12,13)
            window_ok = 2000 <= meta['windowMs'] <= 3000 if post else meta['windowMs']==40000
            if not (6<=meta['phase']<=13 and 0<=meta['rows']<=450 and 0<=meta['omitted']<=450
                    and window_ok and 0<=meta['path']<=4 and -1<=meta['slot']<=1):
                continue
            cur = dict(meta, valid_rows=0, malformed_rows=0)
            expected_cols = schema.split(',')
            if include:
                cur['columns'] = expected_cols
                cur['data'] = []
            idx.append(cur)
            continue
        if cur is None:
            continue
        if line == schema.encode():
            columns = True
            continue
        if not (line.startswith(b'B,') and columns):
            cur, columns = None, False
            continue
        raw = line[2:].split(b',') if len(line)<=512 else []
        if len(raw)!=len(expected_cols) or cur['valid_rows']>=cur['rows']:
            cur['malformed_rows']+=1
            continue
        vals=[]
        for i,v in enumerate(raw):
            if v==b'?' and (9<=i<=15 or i in (23,24,25,26,27,30,31,32,33,34)):
                vals.append(None)
            elif re.fullmatch(rb'-?[0-9]{1,19}',v):
                vals.append(int(v))
            else:
                break
        ok=len(vals)==len(expected_cols)
        if ok:
            a,b=vals[:2]; numbers=vals[2:9]+[vals[16]]
            ok= (-cur['windowMs']<=a<=b<=0 and (last is None or a>=last)
                 and all(0<=n<=2**63-1 for n in numbers) and sum(vals[4:9])==vals[2]
                 and all(n is None or -120<=n<=24 for n in vals[9:11])
                 and all(n is None or 0<=n<=999999999 for n in [vals[11],vals[12],vals[14],vals[15]])
                 and (vals[13] is None or -999999999<=vals[13]<=0)
                 and -2**31<=vals[17]<2**31 and 0<=vals[18]<=255)
        if ok and len(vals)==35:
            ok = 0<=vals[19]<=255 and 0<=vals[20]<=3
            for offset in (21,28):
                count,reject,left,right,corr,hot_l,hot_r = vals[offset:offset+7]
                ok = ok and (0<=count<=2**31-1 and 0<=reject<=2**31-1 and
                    all(n is None or -120<=n<=24 for n in (left,right)) and
                    (corr is None or -1000<=corr<=1000) and
                    all(n is None or 0<=n<=1000 for n in (hot_l,hot_r)) and
                    ((count > 0) == all(n is not None for n in (left,right,hot_l,hot_r))) and
                    (count > 0 or all(n is None for n in (left,right,corr,hot_l,hot_r))))
        if not ok:
            cur['malformed_rows']+=1
            continue
        cur['valid_rows']+=1; last=a
        if include:
            cur['data'].append(vals)
    for entry in idx:
        entry['complete_encoding'] = entry['valid_rows']==entry['rows'] and entry['malformed_rows']==0
    return idx


def analyze(stream, include_pcm100=False):
    data = stream.read(LIMIT + 1)
    if len(data) > LIMIT:
        raise ValueError('input exceeds 2 MiB; provide one Sonar session export')
    counters = {k: Counter() for k in ('input', 'http_responses', 'transport_events', 'legacy_http_error_mentions',
                                       'legacy_transport_mentions', 'legacy_auth_notes')}
    transitions, ops, last_tid, active_tid, promotion = {}, {}, None, None, None
    lines = data.splitlines()
    for line in lines:
        if line == PCM100_SECTION:
            break  # independently decoded; not a legacy event or a human action
        if line.strip() == b'ACTIONS':
            break  # user interaction history is never needed or echoed
        if len(line) > 16384:
            counters['input']['oversized_rows'] += 1
            continue
        try:
            row = ROW.fullmatch(line.decode('utf-8'))
        except UnicodeDecodeError:
            row = None
        if not row or int(row[1]) >= 24:
            counters['input']['non_event_rows'] += 1
            continue
        hour, minute, sec, ms, level, msg = row.groups()
        stamp = ((int(hour) * 60 + int(minute)) * 60 + int(sec)) * 1000 + int(ms)
        if level == 'PLAY':
            play = PLAY.fullmatch(msg)
            if play:
                playback_row(ops, counters, play)
            else:
                counters['input']['malformed_play'] += 1
        elif msg.startswith('BLEND '):
            event = BLEND.fullmatch(msg)
            if not event:
                counters['input']['malformed_blend'] += 1
                promotion = None
                continue
            tid, stage = blend_row(transitions, event)
            if stage == 'TRANSITION_STARTED':
                active_tid = tid
            if tid != last_tid or stage in ('TRANSITION_STARTED', 'TRANSITION_FAILED'):
                promotion = None
            if stage == 'TRANSITION_COMPLETED' and transitions[tid]['status'] == 'interrupted_after_handoff':
                promotion = None
            if stage == 'PROMOTE_COMPLETED' and tid == active_tid:
                promotion = tid, stamp
            last_tid = tid
        elif (rates := RATE.match(msg)):
            # An old speed note has no transaction ID. Tight, single-candidate temporal hint only.
            latency = (stamp - promotion[1]) % 86400000 if promotion else None
            if latency is not None and latency <= 5000:
                transitions[promotion[0]]['speed_note_inferred'] = {
                    'from': float(rates[1]), 'goal': float(rates[2]), 'after_promote_ms': latency,
                    'poll_ms': int(rates[3]), 'poll_expired': 'не дождались' in msg}
            else:
                counters['input']['unattributed_speed_notes'] += 1
            promotion = None
        else:
            if msg.startswith(('трек:', 'Sonar ')):
                promotion = None
            legacy_notice(counters, msg)
    for op in ops.values():
        for v in op.get('flights', []):
            finish_flight(v)
        if 'control_timeline' in op:
            op['control_timeline'].sort(key=lambda row: row['atMs'])
    return {
        'measurement': 'proxy, not acoustic; absent event = no evidence, not zero',
        'pcm100': pcm100_index(lines, include_pcm100), 'counts': counters, 'transitions': list(transitions.values()), 'playback_ops': list(ops.values())
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('log', nargs='?', default='-', help='local session TXT, or - for stdin; max 2 MiB')
    parser.add_argument('--pcm100', action='store_true', help='include exact numeric 100 ms CSV rows (default: index only)')
    args = parser.parse_args()
    try:
        if args.log == '-':
            report = analyze(sys.stdin.buffer, args.pcm100)
        else:
            with open(args.log, 'rb') as stream:
                report = analyze(stream, args.pcm100)
    except OSError:
        parser.exit(2, 'Cannot read local session export.\n')  # no local path in shareable output
    except ValueError as exc:
        parser.exit(2, str(exc) + '\n')
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
