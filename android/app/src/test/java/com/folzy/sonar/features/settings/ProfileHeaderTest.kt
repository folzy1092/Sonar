package com.folzy.sonar.features.settings

import com.folzy.sonar.core.account.*
import com.folzy.sonar.core.sync.*
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class ProfileHeaderTest {
    @Test fun shareUsesCanonicalPublicUsername() {
        assertEquals("https://try-sonar.ru/@user_1", publicLink(" @User_1  "))
        for (raw in listOf("@", "aa", "usr?abc", "usr/123", "user name", "юзер", "a".repeat(25))) {
            assertNull(publicLink(raw))
        }
    }

    @Test fun planAndDevAreIndependent() {
        val plan = ServerSubscription(deep = true, plan = "echo", until = 50, via = "own", dev = true)
        assertEquals("Echo", paidBadge(plan, 49))
        assertEquals("Deep", paidBadge(plan.copy(via = "seat"), 49))
        assertNull(paidBadge(plan, 50))
        assertNull(paidBadge(plan.copy(deep = false), 49))
        assertNull(paidBadge(null, 49))
    }

    @Test fun partialEditCanCoexistWithPrivacyWithoutPhantomDeletes() = runBlocking {
        val dir = Files.createTempDirectory("profile").toFile()
        try {
            val file = File(dir, "look.json")
            fun load() = ProfileLookStore(file) { it.run() }
            val look = load()
            var calls = 0
            look.onChange = { calls++ }
            val privacy = PrivacyStore(object : PrivacyPersistence {
                override fun load(): String? = null
                override fun save(json: String) = Unit
            })
            val engine = SyncEngine("android", listOf(ProfileLookSyncAdapter(look, PrivacySyncAdapter(privacy))), blobDir = dir)
            assertEquals(2, engine.apply(listOf(
                SyncChange("setting", "profile.color", JsonPrimitive("blue"), rev = 1),
                SyncChange("setting", "privacy.messages", JsonPrimitive("nobody"), rev = 2),
            )))
            assertEquals(0, engine.scan())
            assertEquals(0, calls)
            assertEquals(0, engine.pendingCount)
            assertFailsWith<IllegalArgumentException> { look.update(mapOf("privacy.messages" to "everyone")) }
            repeat(2) { look.update(mapOf("profile.avatar" to "image", "profile.name" to "User")) }
            assertEquals(1, calls)
            assertEquals(2, engine.scan())
            assertEquals(setOf("profile.name", "profile.avatar"), engine.pendingOps().ops.map { it.key }.toSet())
            assertEquals(0, engine.scan())
            assertEquals(look.values.value, load().values.value)
            assertEquals("blue", look.values.value["profile.color"])
            assertEquals(JsonPrimitive("nobody"), privacy.value("privacy.messages"))
            engine.reset()
            look.clear()
            assertEquals(emptyMap(), load().values.value)
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }
}
