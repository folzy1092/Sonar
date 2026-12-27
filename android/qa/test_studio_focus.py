import unittest
from studio_focus import only_player, verify


class AudioFocusTest(unittest.TestCase):
    def test_requires_one_active_sonar_session(self):
        session = 'package=com.folzy.sonar\nactive=true\nstate=PlaybackState {state=PLAYING, position=1}\n'
        self.assertEqual('PLAYING', only_player(session)['state'])
        with self.assertRaises(ValueError):
            only_player(session * 2)
        with self.assertRaises(ValueError):
            only_player(session.replace('true', 'false'))

    def test_explicit_pause_must_survive_return(self):
        playing = {'state': 'PLAYING', 'position_ms': 100}
        paused = {'state': 'PAUSED', 'position_ms': 900}
        rows = dict(before=playing, during=paused, manual=paused, released=paused, later=paused)
        self.assertEqual(rows, verify('call', rows))
        self.assertEqual(rows, verify('permanent', rows))
        for invalid in (dict(manual=playing), dict(later=playing), dict(later=dict(paused, position_ms=1000))):
            with self.assertRaises(ValueError):
                verify('call', dict(rows, **invalid))

    def test_navigation_continues(self):
        rows = {k: {'state': 'PLAYING'} for k in ['before', 'during', 'released', 'later']}
        self.assertEqual(rows, verify('navigation', rows))
        with self.assertRaises(ValueError):
            verify('navigation', dict(rows, during={'state': 'PAUSED'}))
