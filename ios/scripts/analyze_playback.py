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
           'поздняя_загрузка', 'ошибка_B'}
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
         'session.route', 'session.category.failed', 'session.activate.failed', 'player.control',
         'play.requested', 'play.not_requested', 'output.monitor', 'output.stale', 'output.dsp_silent', 'output.unknown',
         'output.recovered', 'output.marker', 'output.outcome', 'output.action', 'output.attached', 'output.unheld', 'output.released'}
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
    elif event == 'TRANSITION_FAILED':
        t.update(status='failed', reason=allowed(f.get('reason'), REASONS))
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
    if event.startswith('output.'):
        o = p.setdefault('observed_output', {'conditions': Counter(), 'acoustic_measurement': False})
        if 'condition' in f:
            o['conditions'][allowed(f['condition'], OUTPUT_STATES)] += 1
        age = number(f.get('sampleAgeMs'))
        if age is not None and age >= 0:
            o['max_pcm_age_ms'] = max(o.get('max_pcm_age_ms', 0), age)
        if event == 'output.outcome' and f.get('heard') in ('0', '1', '-1'):
            o['last_user_outcome'] = {'1': 'heard', '0': 'still_silent', '-1': 'unspecified'}[f['heard']]
        if event == 'output.marker':
            # Values at the human-reported incident, not an alleged root cause.
            o['last_mark_ms'] = elapsed
            o['marker_snapshot'] = {k: v for k in ('slot','sampleAgeMs','inDb','outDb','systemVolumeMilli','deltaMs')
                                    if (v := number(f.get(k))) is not None}
            if 'sampleScope' in f:
                o['marker_snapshot']['sampleScope'] = allowed(f['sampleScope'], {'current', 'preEpoch', 'invalid', 'missing', 'seekPending'})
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
        for name in ('waitedMs', 'writeMs', 'fromMilli', 'requestedMilli', 'actualMilli'):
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


def analyze(stream):
    data = stream.read(LIMIT + 1)
    if len(data) > LIMIT:
        raise ValueError('input exceeds 2 MiB; provide one Sonar session export')
    counters = {k: Counter() for k in ('input', 'http_responses', 'transport_events', 'legacy_http_error_mentions',
                                       'legacy_transport_mentions', 'legacy_auth_notes')}
    transitions, ops, last_tid, active_tid, promotion = {}, {}, None, None, None
    for line in data.splitlines():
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
    return {
        'measurement': 'proxy, not acoustic; absent event = no evidence, not zero',
        'counts': counters, 'transitions': list(transitions.values()), 'playback_ops': list(ops.values())
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('log', nargs='?', default='-', help='local session TXT, or - for stdin; max 2 MiB')
    args = parser.parse_args()
    try:
        if args.log == '-':
            report = analyze(sys.stdin.buffer)
        else:
            with open(args.log, 'rb') as stream:
                report = analyze(stream)
    except OSError:
        parser.exit(2, 'Cannot read local session export.\n')  # no local path in shareable output
    except ValueError as exc:
        parser.exit(2, str(exc) + '\n')
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
