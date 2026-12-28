import unittest
from unittest.mock import Mock

from studio_memory import AVD, check_guest, verify


class StudioMemoryTest(unittest.TestCase):
    def test_only_offline_low_memory_guest(self):
        shell = Mock()
        with self.assertRaises(ValueError):
            check_guest('physical', shell)
        shell.assert_not_called()
        for replies in (['other'], ['SonarStudio', 'SonarStudio'], [AVD, AVD, '0'], [AVD, AVD, '1', '1']):
            with self.assertRaises(ValueError):
                check_guest('emulator-5592', Mock(side_effect=replies))
        check_guest('emulator-5592', Mock(side_effect=[AVD, AVD, '1', '0', '']))

    def test_process_exit_alone_is_not_proof_of_low_memory(self):
        paused = dict(pid='23', session=dict(state='PAUSED', position_ms=7060))
        self.assertEqual('same_process', verify(paused, paused, 256))
        self.assertEqual('check_exit_and_restore', verify(paused, dict(pid='', session=None), 64))
        for invalid in (0, 257):
            with self.assertRaises(ValueError):
                verify(paused, paused, invalid)
        for invalid in (dict(paused, pid='42'), dict(paused, session=dict(state='PAUSED', position_ms=7061)),
                        dict(paused, session=dict(state='PLAYING', position_ms=7060))):
            with self.assertRaises(ValueError):
                verify(paused, invalid, 256)

    def test_active_background_clock(self):
        playing = dict(pid='23', session=dict(state='PLAYING', position_ms=1000))
        with self.assertRaises(ValueError):
            verify(playing, playing, 256)
        after = dict(playing, session=dict(state='PLAYING', position_ms=21000))
        self.assertEqual('same_process', verify(playing, after, 256))
