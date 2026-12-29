package com.folzy.sonar.core.account

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.SonarJson
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/** Модели аккаунта — образцы из `docs/API.md` §1, те же случаи, что у `AccountModels.swift`. */
class AccountModelsTest {
    // User из API.md §1 (поле `services` клиент не читает — ignoreUnknownKeys)
    private val userJson = """
        {"id": "u_01J...", "login": "folzy", "username": "folzy", "display_name": "Folzy",
         "number": 104633, "avatar_url": null, "created_at": 1791590400000,
         "telegram": {"id": 123, "username": "cocainemodel"}, "has_password": true,
         "services": {"soundcloud": {"connected": true, "name": "Folzy", "premium": null},
                      "yandex": {"connected": false}},
         "subscription": {"deep": true, "plan": "echo", "until": 1796000000000, "via": "own", "limits": false},
         "build_channels": ["dev", "beta", "release"]}
    """.trimIndent()

    // Device из API.md §1
    private val deviceJson = """
        {"id": "6f1c…", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "0.1.0",
         "build": 239, "created_at": 1794340534779, "last_seen_at": 1794340600000, "current": true}
    """.trimIndent()

    private fun user(json: String) = SonarJson.decodeFromString(AccountUser.serializer(), json)

    @Test
    fun decodesFullUserFromApiDoc() {
        val u = user(userJson)

        assertEquals("u_01J...", u.id)
        assertEquals("folzy", u.login)
        assertEquals("Folzy", u.displayName)
        assertEquals(104633, u.number)
        assertNull(u.avatarUrl)
        assertEquals(1791590400000L, u.createdAt)
        assertEquals(AccountUser.Telegram(123, "cocainemodel"), u.telegram)
        assertTrue(u.hasPassword)
        assertEquals(ServerSubscription(deep = true, plan = "echo", until = 1796000000000L, via = "own", limits = false), u.subscription)
        assertEquals(listOf("dev", "beta", "release"), u.buildChannels)
    }

    @Test
    fun userWithoutOptionalFieldsFallsBackToLogin() {
        val u = user("""{"id": "u1", "login": "vasya"}""")

        assertEquals("vasya", u.username)
        assertEquals("vasya", u.displayName)
        assertTrue(u.hasPassword)
        assertNull(u.number)
        assertNull(u.telegram)
        assertNull(u.subscription)
        assertNull(u.buildChannels)
    }

    @Test
    fun garbageSubscriptionAndChannelsDoNotBreakUser() {
        val u = user("""{"id": "u1", "login": "vasya", "subscription": "oops", "build_channels": {"a": 1}}""")

        assertEquals("vasya", u.login)
        assertNull(u.subscription)
        assertNull(u.buildChannels)
    }

    @Test
    fun telegramNullsAndNullSubscriptionAreFine() {
        val u = user("""{"id": "u1", "login": "a", "telegram": null, "subscription": null, "build_channels": null, "has_password": false}""")

        assertNull(u.telegram)
        assertNull(u.subscription)
        assertFalse(u.hasPassword)
    }

    @Test
    fun userRoundTripKeepsEverything() {
        val original = user(userJson)

        val text = SonarJson.encodeToString(AccountUser.serializer(), original)
        val obj = SonarJson.parseToJsonElement(text).jsonObject

        assertEquals("Folzy", obj.getValue("display_name").jsonPrimitive.content)
        assertEquals("true", obj.getValue("has_password").jsonPrimitive.content)
        assertFalse("avatar_url" in obj) // null не пишется, как у синтезированного Codable
        assertEquals(original, SonarJson.decodeFromString(AccountUser.serializer(), text))
    }

    @Test
    fun decodesDeviceFromApiDoc() {
        val d = SonarJson.decodeFromString(AccountDevice.serializer(), deviceJson)

        assertEquals(AccountDevice("6f1c…", "iPhone 15 Pro", DevicePlatform.Ios, "iOS 18.1", "0.1.0", 239, 1794340534779L, 1794340600000L, true), d)
    }

    @Test
    fun deviceDefaultsWhenFieldsMissing() {
        val d = SonarJson.decodeFromString(AccountDevice.serializer(), """{"id": "d", "name": "Сайт", "created_at": 500}""")

        assertEquals(DevicePlatform.Other, d.platform)
        assertEquals(500L, d.lastSeenAt) // нет last_seen_at — начало сессии
        assertFalse(d.current)
        assertNull(d.os)

        val bare = SonarJson.decodeFromString(AccountDevice.serializer(), """{"id": "d", "name": "x", "platform": null}""")
        assertEquals(0L, bare.createdAt)
        assertEquals(DevicePlatform.Other, bare.platform)
    }

    @Test
    fun unknownPlatformDoesNotBreakDecoding() {
        val d = SonarJson.decodeFromString(AccountDevice.serializer(), """{"id": "d", "name": "Tizen TV", "platform": "tizen"}""")

        assertEquals(DevicePlatform.Other, d.platform)
        val list = SonarJson.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(AccountDevice.serializer()),
            """[$deviceJson, {"id":"m1","name":"Mac mini","platform":"macos"}, {"id": "w", "name": "Safari · iPhone", "platform": "browser"}, {"id": "x", "name": "?", "platform": "vr"}]""",
        )
        assertEquals(listOf(DevicePlatform.Ios, DevicePlatform.MacOS, DevicePlatform.Browser, DevicePlatform.Other), list.map { it.platform })
    }

    @Test
    fun devicePlatformsUseApiNames() {
        for (platform in DevicePlatform.entries) {
            val text = SonarJson.encodeToString(DevicePlatform.serializer(), platform)
            assertEquals("\"${platform.raw}\"", text)
            assertEquals(platform, SonarJson.decodeFromString(DevicePlatform.serializer(), text))
        }
        assertEquals(setOf("ios", "windows", "macos", "android", "browser", "other"), DevicePlatform.entries.map { it.raw }.toSet())
    }

    @Test
    fun deviceDescriptorEncodesSnakeCase() {
        val descriptor = DeviceDescriptor("6f1c-uuid", "Pixel 8", DevicePlatform.Android, "Android 15", "0.1.0", 12)

        val obj = SonarJson.parseToJsonElement(SonarJson.encodeToString(DeviceDescriptor.serializer(), descriptor)).jsonObject

        assertEquals(
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive("6f1c-uuid"),
                    "name" to JsonPrimitive("Pixel 8"),
                    "platform" to JsonPrimitive("android"),
                    "os" to JsonPrimitive("Android 15"),
                    "app_version" to JsonPrimitive("0.1.0"),
                    "build" to JsonPrimitive(12),
                ),
            ),
            obj,
        )
        val noBuild = SonarJson.encodeToString(DeviceDescriptor.serializer(), descriptor.copy(build = null))
        assertFalse("build" in noBuild)
    }

    @Test
    fun revokeOthersOnlyAfterTwentyFourHours() {
        val created = 1_000_000L
        val day = 24L * 3600 * 1000

        assertEquals(created + day, DeviceRules.revokeAvailableAt(created))
        assertFalse(DeviceRules.canRevokeOthers(created, created + day - 1))
        assertTrue(DeviceRules.canRevokeOthers(created, created + day))
    }

    @Test
    fun devicesSortCurrentFirstThenByLastSeen() {
        fun device(id: String, seen: Long, current: Boolean = false) =
            AccountDevice(id, id, DevicePlatform.Ios, createdAt = 0, lastSeenAt = seen, current = current)

        val sorted = DeviceRules.sorted(listOf(device("old", 1), device("new", 9), device("me", 5, current = true)))

        assertEquals(listOf("me", "new", "old"), sorted.map { it.id })
    }

    @Test
    fun decodesAuthResult() {
        val r = SonarJson.decodeFromString(
            AuthResult.serializer(),
            """{"session": "tok123", "user": {"id": "u1", "login": "folzy", "display_name": "Folzy"}}""",
        )

        assertEquals("tok123", r.session)
        assertEquals("Folzy", r.user.displayName)
    }

    @Test
    fun authLinkBuildsUrlsAndFallsBackToOwnBotUrl() {
        // ответ `POST /auth/link` из API.md §1: {code, url, bot_url, expires_at}
        val full = SonarJson.decodeFromString(
            AuthLink.serializer(),
            """{"code": "abc123", "url": "https://try-sonar.ru/auth/abc123", "bot_url": "https://t.me/SonarMusicApp?start=link_abc123", "expires_at": 1794340834779}""",
        )
        assertEquals("https://t.me/SonarMusicApp?start=link_abc123", full.telegramUrl)
        assertEquals("sonar://auth/abc123", full.appUrl)
        assertEquals(1794340834779L, full.expiresAt)

        val old = SonarJson.decodeFromString(
            AuthLink.serializer(),
            """{"code": "zzz", "url": "https://try-sonar.ru/auth/zzz", "expires_at": 1}""",
        )
        assertNull(old.botUrl)
        assertEquals("https://t.me/SonarMusicApp?start=link_zzz", old.telegramUrl)
    }

    @Test
    fun pollDecodesEveryStatusAndSurvivesUnknown() {
        fun poll(status: String) = SonarJson.decodeFromString(AuthLinkPoll.serializer(), """{"status": "$status"}""").status

        assertEquals(AuthLinkPoll.Status.Pending, poll("pending"))
        assertEquals(AuthLinkPoll.Status.Approved, poll("approved"))
        assertEquals(AuthLinkPoll.Status.Rejected, poll("rejected"))
        assertEquals(AuthLinkPoll.Status.Expired, poll("expired"))
        assertEquals(AuthLinkPoll.Status.Unknown, poll("cooldown"))
    }

    @Test
    fun approvedPollCarriesSessionAndUser() {
        val p = SonarJson.decodeFromString(
            AuthLinkPoll.serializer(),
            """{"status": "approved", "session": "tok", "user": {"id": "u1", "login": "a"}}""",
        )

        assertEquals("tok", p.session)
        assertEquals("a", p.user?.login)
        assertNull(SonarJson.decodeFromString(AuthLinkPoll.serializer(), """{"status": "pending"}""").session)
    }

    @Test
    fun linkInfoReadsFieldNamedFor() {
        val info = SonarJson.decodeFromString(
            AuthLinkInfo.serializer(),
            """{"for": {"kind": "device", "name": "iPhone 15 Pro · Sonar 1.0", "platform": "ios"}, "created_at": 10, "expires_at": 310}""",
        )

        assertEquals(AuthLinkInfo.Requester.Kind.Device, info.requester.kind)
        assertEquals("iPhone 15 Pro · Sonar 1.0", info.requester.name)
        assertEquals(DevicePlatform.Ios, info.requester.platform)
        assertEquals(310L, info.expiresAt)

        val tg = SonarJson.decodeFromString(
            AuthLinkInfo.serializer(),
            """{"for": {"kind": "telegram", "name": "Telegram @cocainemodel"}, "created_at": 1, "expires_at": 2}""",
        )
        assertEquals(AuthLinkInfo.Requester.Kind.Telegram, tg.requester.kind)
        assertNull(tg.requester.platform)
    }

    @Test
    fun unknownRequesterKindAndPlatformDoNotBreakLinkInfo() {
        val info = SonarJson.decodeFromString(
            AuthLinkInfo.serializer(),
            """{"for": {"kind": "qr", "name": "?", "platform": "tizen"}, "created_at": 1, "expires_at": 2}""",
        )

        assertEquals(AuthLinkInfo.Requester.Kind.Unknown, info.requester.kind)
        assertEquals(DevicePlatform.Other, info.requester.platform)
    }

    @Test
    fun decodesTelegramStart() {
        val s = SonarJson.decodeFromString(
            TelegramStart.serializer(),
            """{"request_id": "r1", "link": "https://t.me/SonarMusicApp?start=tg_r1", "expires_at": 99}""",
        )

        assertEquals(TelegramStart("r1", "https://t.me/SonarMusicApp?start=tg_r1", 99), s)
    }

    @Test
    fun decodesApiKeyInfo() {
        assertEquals(ApiKeyInfo("k", 5), SonarJson.decodeFromString(ApiKeyInfo.serializer(), """{"key": "k", "created_at": 5}"""))
        assertEquals(ApiKeyInfo(), SonarJson.decodeFromString(ApiKeyInfo.serializer(), """{"key": null}"""))
    }

    @Test
    fun loginValidationFollowsBotRules() {
        assertNull(AccountValidation.loginProblem("  Folzy_1.0  "))
        assertNull(AccountValidation.loginProblem("abc"))
        assertNull(AccountValidation.loginProblem("a".repeat(24)))
        assertEquals(AccountValidation.LOGIN_LENGTH_PROBLEM, AccountValidation.loginProblem("ab"))
        assertEquals(AccountValidation.LOGIN_LENGTH_PROBLEM, AccountValidation.loginProblem("a".repeat(25)))
        assertEquals(AccountValidation.LOGIN_CHARS_PROBLEM, AccountValidation.loginProblem("вася123"))
        assertEquals(AccountValidation.LOGIN_CHARS_PROBLEM, AccountValidation.loginProblem("a b c"))
        assertEquals("folzy", AccountValidation.normalizedLogin("  FoLzY\n"))
    }

    @Test
    fun passwordNeedsEightCharacters() {
        assertEquals(AccountValidation.PASSWORD_LENGTH_PROBLEM, AccountValidation.passwordProblem("1234567"))
        assertNull(AccountValidation.passwordProblem("12345678"))
    }

    @Test
    fun validationProblemsAreTranslatedToAllLanguages() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        val problems = listOf(
            AccountValidation.LOGIN_LENGTH_PROBLEM,
            AccountValidation.LOGIN_CHARS_PROBLEM,
            AccountValidation.PASSWORD_LENGTH_PROBLEM,
        )

        for (lang in Lang.translated) {
            val dictionary = I18n.parseDictionary(File(dir, "${lang.code}.json").inputStream())
            for (problem in problems) {
                assertTrue(!dictionary[problem].isNullOrBlank(), "нет перевода на ${lang.code}: $problem")
            }
        }
    }
}
