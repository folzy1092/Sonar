package com.folzy.sonar.core.share

import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** UI and account events can run on different threads. Never revive a pre-restart chooser ticket. */
internal object SettingsProfileInbox {
    class Preview(val values: Map<String, String>, val portable: PortableProfile? = null)
    private var ticket: String? = null
    private val flow = MutableStateFlow<Preview?>(null)
    val preview = flow.asStateFlow()

    @Synchronized fun begin(): String {
        flow.value = null
        return UUID.randomUUID().toString().also { ticket = it }
    }

    /** Called synchronously before AccountStore exposes the new session (including same-id relogin). */
    @Synchronized fun invalidate() { ticket = null; flow.value = null }

    @Synchronized fun current(t: String?) = t != null && t == ticket

    fun export(t: String?, raw: String, open: () -> OutputStream?): Boolean =
        current(t) && open()?.use {
            // Выбор документа может завершиться уже после смены аккаунта.
            val bytes = SettingsFileV2.fileBytes(raw)
            if (!current(t)) return false
            it.write(bytes)
            true
        } == true

    fun offer(t: String?, values: Map<String, String>?): Boolean = offerPreview(t, values?.let { Preview(it) })

    @Synchronized fun offerPreview(t: String?, next: Preview?): Boolean {
        if (!current(t)) return false
        flow.value = next
        return true
    }

    /** Setting writes are synchronous: consume and write as one operation relative to an account switch. */
    @Synchronized fun take(p: Preview, apply: (() -> Unit)? = null): Boolean {
        if (!flow.compareAndSet(p, null)) return false
        ticket = null
        apply?.invoke()
        return true
    }
}
