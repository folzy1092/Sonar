package com.folzy.sonar

import android.app.Application

// Словари и язык ставит MainActivity при создании (`I18n.install`): язык системы мог смениться с прошлого запуска.
class SonarApp : Application()
