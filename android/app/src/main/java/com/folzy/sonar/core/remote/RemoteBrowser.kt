package com.folzy.sonar.core.remote

// Поиск ПК в локальной сети: ПК объявляет себя службой `_sonar._tcp` (когда включён «Система → Пульт»). Порт
// `ios/Sonar/Core/Remote/RemoteBrowser.swift`; настоящий поиск на телефоне — `NsdRemoteBrowser` (NsdManager), в тестах — подделка.
// Колбэки приходят с любого потока: экран перекладывает результат в свой `StateFlow`.

interface RemoteBrowser {
    val isRunning: Boolean

    /** Начать искать; список целиком (без повторов по id, по имени) — в [onChange] при каждом изменении. Повторный вызов ничего не делает. */
    fun start(onChange: (List<RemotePC>) -> Unit, onFail: (String) -> Unit)

    fun stop()
}

/** Делает поиск; каждому обмену / экрану — свой (поиск запускает `start`). */
fun interface RemoteBrowserFactory {
    fun create(): RemoteBrowser
}
