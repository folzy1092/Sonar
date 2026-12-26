"""Проверка двух состояний вкладок на сокращённом дереве UIAutomator API 37."""
from pathlib import Path
import re
import unittest
from xml.etree import ElementTree as ET


# У обеих вкладок есть дочерние TextView. Ещё один заголовок ниже вкладок
# совпадает с первой подписью. Проверка только по названию дала бы ложный успех.
PANEL = """<hierarchy>
    <node class="android.view.View" selected="{eq}">
        <node class="android.widget.TextView" text="{equalizer}" selected="false"/>
    </node>
    <node class="android.view.View" selected="{blend}">
        <node class="android.widget.TextView" text="{title}" selected="false"/>
    </node>
    <node class="android.widget.TextView" text="{equalizer}" selected="false"/>
</hierarchy>"""


class SoundPanelTest(unittest.TestCase):
    def test_selected_tab_and_child_title(self):
        # Берём из сценария только подписи трёх выбранных вкладок.
        flow = Path(__file__).with_name("player-quick-sound.yaml").read_text(encoding="utf-8")
        titles = re.findall(
            r'^- assertVisible:\n    selected: true\n    containsChild:\n      text: "([^"]+)"$',
            flow, re.MULTILINE,
        )
        self.assertEqual(len(titles), 3)
        for eq, blend in [("Equalizer", "Blend"), ("Эквалайзер", "Сведение")]:
            for chosen, expected in [(0, [True, False, True]), (1, [False, True, False]), (None, [False]*3)]:
                with self.subTest(language=eq, chosen=chosen):
                    nodes = ET.fromstring(PANEL.format(equalizer=eq, title=blend,
                                                       eq=str(chosen == 0).lower(), blend=str(chosen == 1).lower()))
                    labels = [child.get("text") for parent in nodes.findall(".//node[@selected='true']")
                              for child in parent if child.get("text")]
                    self.assertEqual([any(re.fullmatch(title, label) for label in labels) for title in titles],
                                     expected)
