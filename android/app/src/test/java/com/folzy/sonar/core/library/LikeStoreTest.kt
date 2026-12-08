package com.folzy.sonar.core.library

import android.content.SharedPreferences
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class LikeStoreTest {
    /** Память вместо файла: Robolectric в проекте нет, `SharedPreferences` — интерфейс. */
    private class MemoryPrefs : SharedPreferences {
        val values = HashMap<String, Any?>()
        var applies = 0

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = key in values
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = HashMap<String, Any?>()
            override fun putString(key: String, value: String?) = apply { staged[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { staged[key] = values }
            override fun putInt(key: String, value: Int) = apply { staged[key] = value }
            override fun putLong(key: String, value: Long) = apply { staged[key] = value }
            override fun putFloat(key: String, value: Float) = apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }
            override fun remove(key: String) = apply { staged[key] = null }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean {
                values.putAll(staged)
                return true
            }

            override fun apply() {
                applies += 1
                values.putAll(staged)
            }
        }
    }

    private fun track(ref: String) = Track(ref = ref, title = "Song $ref", artist = "A", durationMs = 1000)

    private fun store(prefs: MemoryPrefs = MemoryPrefs()): LikeStore {
        var tick = 0L
        return LikeStore(prefs).also { it.clock = { ++tick } }
    }

    @Test
    fun toggleAddsThenRemoves() {
        val store = store()
        assertFalse(store.isLiked("sc:1"))
        assertTrue(store.toggle(track("sc:1")), "первый раз — в Любимых")
        assertTrue(store.isLiked("sc:1"))
        assertEquals(setOf("sc:1"), store.liked.value)
        assertFalse(store.toggle(track("sc:1")), "второй раз — убрали")
        assertFalse(store.isLiked("sc:1"))
        assertEquals(emptySet(), store.liked.value)
        assertEquals(emptyList(), store.tracks())
    }

    @Test
    fun newestLikeComesFirst() {
        val store = store()
        store.toggle(track("sc:1"))
        store.toggle(track("sc:2"))
        store.toggle(track("sc:3"))
        assertEquals(listOf("sc:3", "sc:2", "sc:1"), store.tracks().map { it.ref })
        store.toggle(track("sc:2"))
        assertEquals(listOf("sc:3", "sc:1"), store.tracks().map { it.ref })
        store.toggle(track("sc:2"))
        assertEquals(listOf("sc:2", "sc:3", "sc:1"), store.tracks().map { it.ref }, "вернули — снова первым")
    }

    @Test
    fun likesSurviveRestart() {
        val prefs = MemoryPrefs()
        store(prefs).apply {
            toggle(track("sc:1"))
            toggle(track("ym:2"))
        }
        val reopened = store(prefs)
        assertEquals(listOf("ym:2", "sc:1"), reopened.tracks().map { it.ref })
        assertEquals(setOf("ym:2", "sc:1"), reopened.liked.value)
        assertEquals("Song ym:2", reopened.tracks().first().title, "карточка трека хранится целиком")
        assertEquals(2, prefs.applies, "запись — apply на каждое переключение")
    }

    @Test
    fun brokenStorageStartsEmptyAndIsOverwritten() {
        val prefs = MemoryPrefs().apply { values["tracks"] = "{не json" }
        val store = store(prefs)
        assertEquals(emptyList(), store.tracks())
        assertTrue(store.toggle(track("sc:1")))
        assertEquals(listOf("sc:1"), store(prefs).tracks().map { it.ref })
    }

    @Test
    fun concurrentTogglesDoNotLoseLikes() {
        val store = store()
        val threads = (0 until 8).map { n ->
            Thread { repeat(25) { store.toggle(track("sc:${n * 100 + it}")) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(200, store.tracks().size)
        assertEquals(200, store.liked.value.size)
    }
}
