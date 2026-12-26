import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET

import studio_phone as screen


class PhoneTest(unittest.TestCase):
    def test_open_miniplayer_instead_of_album_row(self):
        root = ET.fromstring("""<hierarchy>
          <node package="com.folzy.sonar" text="Horizon" bounds="[0,44][300,88]"/>
          <node package="com.folzy.sonar" content-desc="Horizon" bounds="[20,500][320,540]"/>
          <node package="other" text="Horizon" bounds="[10,550][200,640]"/>
        </hierarchy>""")
        self.assertEqual(screen.point(root, ["Horizon"]), (150,66))
        self.assertEqual(screen.point(root, ["Horizon"], bottom=True), (170,520))
        self.assertIsNone(screen.point(root, ["Other"]))

    def test_wrong_ref_or_avd_cannot_start(self):
        with patch.dict(screen.os.environ, {"GITHUB_REF":"refs/heads/main", "RUNNER_ENVIRONMENT":"github-hosted"}), \
                patch.object(screen, "adb", return_value="Other") as api:
            with self.assertRaises(SystemExit):
                screen.record(None)
            api.assert_not_called()
            screen.os.environ["GITHUB_REF"] = "refs/heads/dev"
            with self.assertRaises(SystemExit):
                screen.record(None)
            self.assertEqual(api.call_count, 1)
