"""Source integration checks; Swift policy harness is executed separately."""
from pathlib import Path
import unittest
P = Path(__file__).resolve().parents[1] / 'Sonar/Playback/PlaybackEngine.swift'
s = P.read_text()
def part(a,b): return s.split(a,1)[1].split(b,1)[0]
class LegacyContract(unittest.TestCase):
    def test_seek_targets_item_not_player_and_fences_completion(self):
        seek = part('private func seekWatchingOutput(', 'private func noteOutput(')
        self.assertIn('loadToken == generation, active == slot, currentItem === item',seek)
        self.assertIn('decks[slot].currentItem === item',seek)
        self.assertIn('item.seek(to: time',seek)
        self.assertNotIn('player.seek(',seek)
        self.assertIn('self.active == slot',seek)
        self.assertIn('ObjectIdentifier(current) == owner',seek)
    def test_pending_explicit_seek_is_bound_and_consumed_at_attach(self):
        seek = part('func seek(to seconds:', 'func toggleShuffle(')
        # The widget has its own early return. Check both ownership gates independently.
        if 'if let widget = soundCloudWidget {' in seek:
            widget, seek = seek.split('let intended = legacySelection', 1)
            self.assertLess(widget.index('guard widget.state != .failed'), widget.index('logMarkedAction("seek")'))
            self.assertLess(widget.index('widget.seek(position)'), widget.rindex('return'))
        self.assertLess(seek.index('destination == .discard'),seek.index('logMarkedAction("seek")'))
        self.assertIn('pendingLegacySeek = .init(selection: intended, seconds: target)',seek)
        self.assertIn('pendingStart = nil',seek)
        load = part('private func load(autoplay:', 'private func attach(')
        self.assertLess(load.index('pendingLegacySeek?.target(for: legacySelection)'),load.index('loadToken += 1'))
        self.assertLess(load.index('pendingStart?.target(for: legacySelection)'),load.index('loadToken += 1'))
        self.assertIn('let start = deferredBeforeLoad ?? (fresh ? position : (restoredBeforeLoad ?? 0))',load)
        self.assertNotIn('pendingStart?.ref',load)
        self.assertIn('pendingLegacySeek?.target(for: latestSelection)',load)
        self.assertLess(load.index('self.player.insert(item'),load.index('self.seekWatchingOutput('))
        self.assertIn('deferred != nil || deferredBeforeLoad != nil || attachedStart > 1',load)
        render = part('func openRender(', 'func pollRender(')
        self.assertIn('pendingLegacySeek == pendingSeek',render)
        self.assertLess(render.index('pendingLegacySeek == pendingSeek'),render.index('graph.start()'))
    def test_parked_position_cannot_leak_to_duplicate_or_shuffle(self):
        selection = part('private var legacySelection:', '@ObservationIgnored private let snapshotStore')
        self.assertIn('trackIndex: order[pos]', selection)
        park = part('func parkRenderAdmission(', 'func revokeRenderAccess(')
        self.assertIn('PlaybackLegacyOwnership.parkedSeek', park)
        self.assertIn('pendingStart = nil', park)
        self.assertNotIn('pendingStart = (track.ref', park)
        self.assertIn('loadIntent = .paused', park)
    def test_tick_reads_current_item_and_ignores_callback_time(self):
        cb = part('deck.addPeriodicTimeObserver(', '// состояние')
        self.assertIn('[weak self, weak deck] _ in',cb)
        self.assertLess(cb.index('self.decks[index] === deck'), cb.index('tick(deck: index)'))
        self.assertNotIn('traceProgress(',cb)
        tick = part('private func tick(deck: Int)', 'private func preloadNext(')
        self.assertIn('time = item.currentTime()',tick)
        self.assertLess(tick.index('PlaybackLegacyOwnership.tick('),tick.index('traceProgress(time'))
        self.assertLess(tick.index('PlaybackLegacyOwnership.tick('),tick.index('listened(at: seconds)'))
        self.assertLess(tick.index('PlaybackLegacyOwnership.tick('),tick.index('if let cap = endCap'))
        self.assertLess(tick.index('PlaybackLegacyOwnership.tick('),tick.index('considerBlend(seconds: seconds)'))
        self.assertIn('active == deck, loadToken == generation, player.currentItem === item',tick)
if __name__ == '__main__': unittest.main()
