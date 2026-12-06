"""Профиль бота для `Bot._me` в тестах: aiogram 3.34+ ждёт BotFullInfo, старые версии — User."""
try:
    from aiogram.types import BotFullInfo
except ImportError:  # aiogram < 3.34
    BotFullInfo = None
from aiogram.types import User


def bot_me():
    me = dict(id=1, username="SonarMusicApp", is_bot=True, first_name="Sonar")
    if BotFullInfo is None:
        return User(**me)
    # без проверки полей: тестам нужны только ник и active_usernames
    return BotFullInfo.model_construct(**me, active_usernames=None)
