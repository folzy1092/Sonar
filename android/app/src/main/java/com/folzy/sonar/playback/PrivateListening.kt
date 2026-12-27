package com.folzy.sonar.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Только память процесса. Метка меняется при обеих границах режима, даже если экран пропустил переключение. */
internal class PrivateListening {
    data class State(val active: Boolean = false, val generation: Long = 0) {
        val mark: Long? get() = generation.takeUnless { active }
    }
    private val changes = MutableStateFlow(State())
    val state = changes.asStateFlow()
    val active get() = state.value.active
    fun mark() = state.value.mark
    fun publicSince(mark: Long?) = mark != null && mark == state.value.mark

    @Synchronized
    fun set(active: Boolean) {
        val before = state.value
        if (before.active != active) changes.value = State(active, before.generation + 1)
    }

    @Synchronized
    fun changeOwner() {
        changes.value = State(false, state.value.generation + 1)
    }
}

internal val privateListening = PrivateListening()
