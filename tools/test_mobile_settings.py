"""Негативные проверки реестра. Исходники на диске не меняются."""
from pathlib import Path
import unittest
from unittest.mock import patch

from tools import mobile_settings as settings


class MobileSettingsTest(unittest.TestCase):
    def detect(self, name, original, replacement, expected):
        read = Path.read_text
        def modified(path, *args, **kwargs):
            text = read(path, *args, **kwargs)
            return text.replace(original, replacement) if path.name == name else text
        with patch.object(Path, 'read_text', modified):
            _, errors, _ = settings.check()
        self.assertTrue(any(expected in row for row in errors), errors)

    def test_new_key(self):
        self.detect('SettingsDefaults+System.swift', '"general.platform":', '"general.future_2":', 'Новая настройка')

    def test_screen_order(self):
        self.detect('ProfileView.swift', 'link(.tabs)', 'link(.look)', 'порядок разделов')

    def test_service_order(self):
        self.detect('ProfileView.swift', 'link(.spotify)', '', 'порядок разделов')

    def test_screen_title(self):
        self.detect('SettingsDirectory.kt', 'Audio("Плеер", "Аудио"', 'Audio("Плеер", "Звук"', 'Разное название раздела Audio')

    def test_default(self):
        self.detect('MobileLook.kt', 'ADAPT to false', 'ADAPT to true', 'умолчания tabs.adapt')

    def test_range(self):
        self.detect('MobileLook.kt', 'BLUR to 0..40', 'BLUR to 0..50', 'Диапазон')

    def test_missing_translation(self):
        self.detect('de.json', '"Тройной тап":', '"removed":', 'de Тройной тап')

    def test_missing_search(self):
        self.detect('SettingsDirectory.kt', '"Тройной тап"', '"gone"', 'Нет в поиске')

    def test_missing_application(self):
        self.detect('PlaybackService.kt', 'interruption.suppressed', 'unused', 'Нет применения audio.on_interruption')

    def test_unreachable_setting(self):
        self.detect('SettingsScreen.kt', 'InterruptionRows()', '', 'Нет перехода')

    def test_missing_write(self):
        self.detect('SettingsScreen.kt', 'change(PrivacyKey.NOTIFY_MESSAGES', 'ignore(', 'Нет записи')

    def test_owner_guard(self):
        self.detect('SettingsScreen.kt', 'account.withCurrentOwner(owner)', 'run', 'Уведомления вне аккаунта')

    def test_mini_preset(self):
        self.detect('MiniStyle.swift', '.deck: MiniStyle(background: .cover,', '.deck: MiniStyle(background: .theme,', 'Заготовка мини-плеера deck')
