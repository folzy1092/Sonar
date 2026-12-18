package com.folzy.sonar.features.player.blend

import android.content.SharedPreferences
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.blend.BlendKeyNames
import com.folzy.sonar.core.blend.TransitionMode
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

// Замок Sonar Deep на сведении: тумблер, выбор режима и «Играть со сведением» из сета. Без подписки при включённых
// пределах (аккаунт без подписи сервера = Free с пределами) включить сведение нельзя и настройка не пишется, причина —
// тостом (`FreeTestMode.notice`); выключить можно всегда. Как iOS `BlendSheet.swift` и ПК `BlendButton.svelte`.
class BlendPrefsEditorTest {
    private val contents = mutableMapOf<String, Any?>()
    private val toasts = mutableListOf<String>()

    private fun memoryPreferences(): SharedPreferences {
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putBoolean", "putInt", "putString" -> proxy.also { contents[args[0] as String] = args[1] }
                "apply", "commit" -> true
                else -> error("Unexpected editor method ${method.name}")
            }
        }
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getAll" -> contents.toMap()
                "edit" -> editor
                else -> error("Unexpected preferences method ${method.name}")
            }
        } as SharedPreferences
    }

    /** Без подписи сервера: Free, пределы включены — замок закрыт. */
    private val free = AccountUser(id = "u1", login = "a", username = "a", displayName = "A")

    @Before
    fun setUp() {
        FreeTestMode.disable()
        FreeTestMode.notice = { toasts += it }
    }

    @After
    fun tearDown() {
        FreeTestMode.disable()
        FreeTestMode.notice = {}
    }

    @Test
    fun lockedAccountCannotEnableBlendAndGetsAReason() {
        val editor = BlendPrefsEditor(memoryPreferences()) { free }
        editor.setEnabled(true)
        assertFalse(editor.snapshot().enabled)
        assertFalse(BlendKeyNames.ENABLED in contents, "настройку не пишем")
        assertEquals(listOf("Только с Sonar Deep"), toasts)
    }

    @Test
    fun lockedAccountCannotPickBlendMode() {
        val editor = BlendPrefsEditor(memoryPreferences()) { free }
        editor.setMode(TransitionMode.BLEND)
        assertTrue(contents.isEmpty(), "ни audio.blend, ни audio.crossfade не тронуты")
        assertEquals(1, toasts.size)
        // остальные режимы — можно
        editor.setMode(TransitionMode.CROSSFADE)
        assertEquals(TransitionMode.CROSSFADE, editor.snapshot().mode)
        assertEquals(1, toasts.size)
    }

    @Test
    fun savedSettingStaysAndCanStillBeSwitchedOffWhileLocked() {
        contents[BlendKeyNames.ENABLED] = true
        val editor = BlendPrefsEditor(memoryPreferences()) { free }
        // настройка цела (например, подписка кончилась), замок её не стирает
        assertTrue(editor.snapshot().enabled)
        editor.setEnabled(false)
        assertFalse(editor.snapshot().enabled)
        assertTrue(toasts.isEmpty())
    }

    @Test
    fun signedOutUserIsNotLocked() {
        // без аккаунта пределов нет (оплата ещё не включена) — как раньше
        val editor = BlendPrefsEditor(memoryPreferences()) { null }
        editor.setEnabled(true)
        assertTrue(editor.snapshot().enabled)
        assertTrue(toasts.isEmpty())
    }

    @Test
    fun reasonAndHintDependOnTestFreeMode() {
        assertTrue(BlendDeepLock.refused(free))
        assertEquals("Только с Sonar Deep", toasts.last())
        assertEquals("Сведение — только с Sonar Deep. Настройка сохранится", BlendDeepLock.hint(free))
        assertFalse(BlendDeepLock.refused(null))
    }
}
