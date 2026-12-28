package com.folzy.sonar.core.flags

import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.update.SignedUpdateVerifier
import com.folzy.sonar.playback.blend.BlendSetPlayer
import com.folzy.sonar.playback.blend.BlendSetStore
import com.folzy.sonar.playback.blend.FakeAccess
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Дистанционное отключение функций (RELIABILITY_7 п. 6): общие векторы с сервером, Windows и iPhone, строгий формат, правило
// ревизий, порча файла, нет ключей, сроки, расписание запросов и офлайн.

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteFlagsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val hour = 3_600_000L
    private val t0 = 1_800_000_000_000L
    private val server = Ed25519PrivateKeyParameters(SecureRandom())
    private val ci = Ed25519PrivateKeyParameters(SecureRandom())
    private val verifier = SignedUpdateVerifier(listOf(publicKey(ci)), listOf(publicKey(server)))

    // region подпись и документы

    private fun publicKey(key: Ed25519PrivateKeyParameters) = encode(key.generatePublicKey().encoded)

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun sign(payload: String, type: String = FeatureFlags.TYPE, key: Ed25519PrivateKeyParameters = server): String {
        val kid = encode(MessageDigest.getInstance("SHA-256").digest(key.generatePublicKey().encoded))
        val header = """{"alg":"EdDSA","kid":"$kid","typ":"$type"}"""
        val input = "${encode(header.encodeToByteArray())}.${encode(payload.encodeToByteArray())}"
        val signer = Ed25519Signer()
        signer.init(true, key)
        val bytes = input.encodeToByteArray()
        signer.update(bytes, 0, bytes.size)
        return "$input.${encode(signer.generateSignature())}"
    }

    private fun blend(until: Long, platforms: String = """"android"""") = """{"blend":{"platforms":[$platforms],"until":$until}}"""

    private fun payload(revision: Long, issuedAt: Long = t0, flags: String = blend(t0 + 24 * hour), expiresAt: Long = issuedAt + 72 * hour) =
        """{"revision":$revision,"issued_at":$issuedAt,"expires_at":$expiresAt,"flags":$flags}"""

    private fun token(revision: Long, issuedAt: Long = t0, flags: String = blend(t0 + 24 * hour), expiresAt: Long = issuedAt + 72 * hour) =
        sign(payload(revision, issuedAt, flags, expiresAt))

    // endregion

    // region стенд

    private val file get() = File(folder.root, "flags/remote-flags.jws")

    private inner class Rig(
        var verify: (() -> ((String, String) -> String)?) = { { token, type -> verifier.verifiedDecisionBody(token, type) } },
        val storage: FlagsStorage = FileFlagsStorage(file),
    ) {
        var now = t0
        var offline = false
        var answer: String? = null
        var failure: Exception? = null
        var calls = 0
        val logs = mutableListOf<String>()

        fun make(): RemoteFlags = RemoteFlags(
            storage = storage,
            verify = { verify() },
            fetch = { calls += 1; failure?.let { throw it }; answer },
            offline = { offline },
            now = { now },
            log = { logs += it },
        )

        /** Ответ сервера и запрос через 30 минут после прошлого, чтобы расписание не мешало. */
        suspend fun give(flags: RemoteFlags, token: String?) {
            answer = token
            now += RemoteFlags.REFRESH_EVERY_MS
            flags.refresh()
        }
    }

    // endregion

    // region общие векторы (updates/flags-vectors.json)

    private val vectors = Json.parseToJsonElement(File(System.getProperty("sonar.flagsVectors")!!).readText()).jsonObject
    private val vectorVerifier = SignedUpdateVerifier(
        listOf(publicKey(ci)),
        vectors.getValue("keys").jsonObject.values.map { it.jsonPrimitive.content },
    )

    private fun vectorBody(token: String) = vectorVerifier.verifiedDecisionBody(token, FeatureFlags.TYPE)

    @Test
    fun `shared vectors match validity revision and disabled state on every platform`() {
        val nowMs = vectors.getValue("now_ms").jsonPrimitive.long
        assertEquals(vectors.getValue("known_flags").jsonArray.map { it.jsonPrimitive.content }.toSet(), FeatureFlags.KNOWN)
        for (entry in vectors.getValue("cases").jsonArray) {
            val case = entry.jsonObject
            val name = case.getValue("name").jsonPrimitive.content
            val token = case.getValue("token").jsonPrimitive.content
            if (!case.getValue("valid").jsonPrimitive.boolean) {
                assertFailsWith<IllegalArgumentException>(name) { FeatureFlags.parse(vectorBody(token)) }
                continue
            }
            val document = FeatureFlags.parse(vectorBody(token))
            assertEquals(case.getValue("revision").jsonPrimitive.long, document.revision, name)
            for ((platform, expected) in case.getValue("disabled_at_now").jsonObject) {
                val off = FeatureFlags.KNOWN.filter { document.isOff(it, nowMs, platform) }
                assertEquals(expected.jsonArray.map { it.jsonPrimitive.content }, off, "$name / $platform")
            }
        }
    }

    @Test
    fun `shared sequences end with the expected accepted revision`() = runTest {
        for (entry in vectors.getValue("sequences").jsonArray) {
            val sequence = entry.jsonObject
            val name = sequence.getValue("name").jsonPrimitive.content
            val rig = Rig(verify = { { token, type -> vectorVerifier.verifiedDecisionBody(token, type) } }, storage = MemoryStorage())
            val flags = rig.make()
            for (token in sequence.getValue("tokens").jsonArray) rig.give(flags, token.jsonPrimitive.content)
            assertEquals(sequence.getValue("accepted_revision_after").jsonPrimitive.long, flags.revision, name)
        }
    }

    // endregion

    // region формат

    @Test
    fun `payload format violations are rejected even when signed`() {
        val ok = """{"platforms":["android"],"until":$t0}"""
        val many = (0 until 33).joinToString(",") { "\"f$it\":$ok" }
        val max = (0 until 32).joinToString(",") { "\"f$it\":$ok" }
        FeatureFlags.parse(payload(1, flags = "{$max}"))
        val cases = mapOf(
            "лишнее поле верхнего уровня" to """{"revision":1,"issued_at":$t0,"expires_at":${t0 + 1},"flags":{},"x":1}""",
            "нет flags" to """{"revision":1,"issued_at":$t0,"expires_at":${t0 + 1}}""",
            "expires_at = issued_at" to payload(1, expiresAt = t0),
            "expires_at < issued_at" to payload(1, expiresAt = t0 - 1),
            "revision 0" to payload(0),
            "revision > 2^53-1" to payload(1L shl 53),
            "revision дробное" to """{"revision":1.5,"issued_at":$t0,"expires_at":${t0 + 1},"flags":{}}""",
            "revision строкой" to """{"revision":"1","issued_at":$t0,"expires_at":${t0 + 1},"flags":{}}""",
            "revision с ведущим нулём" to """{"revision":01,"issued_at":$t0,"expires_at":${t0 + 1},"flags":{}}""",
            "revision отрицательное" to """{"revision":-1,"issued_at":$t0,"expires_at":${t0 + 1},"flags":{}}""",
            "33 флага" to payload(1, flags = "{$many}"),
            "имя с заглавной" to payload(1, flags = """{"Blend":$ok}"""),
            "имя с цифры" to payload(1, flags = """{"1blend":$ok}"""),
            "имя с дефисом" to payload(1, flags = """{"blend-x":$ok}"""),
            "пустое имя" to payload(1, flags = """{"":$ok}"""),
            "имя 33 символа" to payload(1, flags = """{"${"a".repeat(33)}":$ok}"""),
            "повтор имени флага" to payload(1, flags = """{"blend":$ok,"blend":$ok}"""),
            "повтор поля верхнего уровня" to """{"revision":1,"revision":2,"issued_at":$t0,"expires_at":${t0 + 1},"flags":{}}""",
            "platforms пустой" to payload(1, flags = """{"blend":{"platforms":[],"until":$t0}}"""),
            "platforms не по порядку" to payload(1, flags = blend(t0, """"windows","ios"""")),
            "platforms с повтором" to payload(1, flags = blend(t0, """"ios","ios"""")),
            "неизвестная платформа" to payload(1, flags = blend(t0, """"linux"""")),
            "platforms не строки" to payload(1, flags = blend(t0, "1")),
            "лишнее поле значения" to payload(1, flags = """{"blend":{"platforms":["ios"],"until":$t0,"x":1}}"""),
            "until 0" to payload(1, flags = blend(0)),
            "until дробное" to payload(1, flags = """{"blend":{"platforms":["ios"],"until":1.5}}"""),
            "flags списком" to payload(1, flags = "[]"),
            "после документа мусор" to payload(1) + "x",
            "не объект" to "[]",
            "глубокая вложенность" to "[".repeat(500),
        )
        for ((name, body) in cases) assertFailsWith<FeatureFlagsException>(name) { FeatureFlags.parse(body) }
    }

    @Test
    fun `signed document with a duplicate flag name is rejected end to end`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        val dup = """{"blend":{"platforms":["ios"],"until":${t0 + hour}},"blend":{"platforms":["android"],"until":${t0 + hour}}}"""
        rig.give(flags, sign(payload(1, flags = dup)))
        assertNull(flags.revision)
        assertFalse(flags.isOff(FeatureFlags.BLEND, t0))
    }

    @Test
    fun `wrong type foreign key and artifact key are rejected`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        val foreign = Ed25519PrivateKeyParameters(SecureRandom())
        for (bad in listOf(
            sign(payload(1), type = "sonar-decision+jws"),
            sign(payload(1), key = foreign),
            sign(payload(1), key = ci),
            token(1).dropLast(4) + "AAAA",
            "",
        )) {
            rig.give(flags, bad)
            assertNull(flags.revision)
        }
        rig.give(flags, token(1))
        assertEquals(1L, flags.revision)
    }

    // endregion

    // region правило

    @Test
    fun `flag disables only listed platform inside both deadlines and unknown names are skipped`() {
        val flagsJson = """{"blend":{"platforms":["android","ios"],"until":${t0 + hour}},"future_feature":{"platforms":["android"],"until":${t0 + hour}}}"""
        val document = FeatureFlags.parse(payload(5, flags = flagsJson))
        assertTrue(document.isOff("blend", t0))
        assertTrue(document.isOff("blend", t0 + hour - 1))
        assertFalse(document.isOff("blend", t0 + hour), "until наступил — функция работает")
        assertFalse(document.isOff("blend", t0, "windows"))
        assertFalse(document.isOff("future_feature", t0), "неизвестное клиенту имя пропускается")
        assertFalse(document.isOff("missing", t0))
        assertEquals(t0 + hour, document.nextChange(t0))
        assertNull(document.nextChange(t0 + 72 * hour))
    }

    @Test
    fun `expired document returns the feature but keeps its revision`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.give(flags, token(9, issuedAt = t0 + hour, flags = blend(t0 + 100 * hour), expiresAt = t0 + 2 * hour + RemoteFlags.REFRESH_EVERY_MS))
        val expires = t0 + 2 * hour + RemoteFlags.REFRESH_EVERY_MS
        assertTrue(flags.isOff(FeatureFlags.BLEND, expires - 1))
        assertFalse(flags.isOff(FeatureFlags.BLEND, expires))
        assertEquals(9L, flags.revision)
    }

    @Test
    fun `newer revision without the flag brings the feature back`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.give(flags, token(1, flags = blend(t0 + 24 * hour)))
        assertTrue(flags.isOff(FeatureFlags.BLEND, rig.now))
        rig.give(flags, token(2, flags = "{}"))
        assertFalse(flags.isOff(FeatureFlags.BLEND, rig.now))
        assertEquals(2L, flags.revision)
    }

    @Test
    fun `until passing returns the feature without any request`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.give(flags, token(1, flags = blend(rig.now + hour)))
        val calls = rig.calls
        assertTrue(flags.isOff(FeatureFlags.BLEND, rig.now))
        assertFalse(flags.isOff(FeatureFlags.BLEND, rig.now + hour))
        assertEquals(calls, rig.calls)
    }

    @Test
    fun `revision rule accepts newer and equal and never older`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.give(flags, token(10, issuedAt = t0))
        rig.give(flags, token(9, issuedAt = t0 + hour))
        assertEquals(10L, flags.revision, "младшая ревизия — никогда, даже с поздним issued_at")
        rig.give(flags, token(10, issuedAt = t0 - 1, flags = "{}"))
        assertTrue(flags.isOff(FeatureFlags.BLEND, t0), "та же ревизия, но выпущена раньше — отвергнута")
        rig.give(flags, token(10, issuedAt = t0 + 1, flags = "{}"))
        assertFalse(flags.isOff(FeatureFlags.BLEND, t0), "та же ревизия, выпущена позже — принята")
        rig.give(flags, token(11, issuedAt = t0 - hour))
        assertEquals(11L, flags.revision, "ревизия выше — issued_at не важен")
        rig.give(flags, token(10, issuedAt = t0 + 10 * hour))
        assertEquals(11L, flags.revision)
    }

    // endregion

    // region хранилище

    @Test
    fun `accepted document survives restart and is rechecked on read`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(3))
        assertTrue(file.isFile)
        assertFalse(File(file.parentFile, "remote-flags.jws.tmp").exists())

        val reborn = rig.make().also { it.load() }
        assertEquals(3L, reborn.revision)
        assertTrue(reborn.isOff(FeatureFlags.BLEND, t0))

        val foreign = SignedUpdateVerifier(listOf(publicKey(ci)), listOf(publicKey(Ed25519PrivateKeyParameters(SecureRandom()))))
        rig.verify = { { token, type -> foreign.verifiedDecisionBody(token, type) } }
        val other = rig.make().also { it.load() }
        assertNull(other.revision, "ключ сменился — файл не годится")
        assertFalse(other.isOff(FeatureFlags.BLEND, t0))
    }

    private val markFile get() = File(folder.root, "flags/remote-flags.mark")

    @Test
    fun `corrupt token means no flags but the mark still blocks older after restart`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(5, issuedAt = t0))
        assertEquals("5 $t0", markFile.readText())
        assertFalse(File(markFile.parentFile, "remote-flags.mark.tmp").exists())
        file.writeBytes(byteArrayOf(0, 110, 111, 116, -1))

        // перезапуск: те же файлы, процесс ничего не видел
        val reborn = rig.make().also { it.load() }
        assertNull(reborn.revision, "порча токена — флагов нет")
        assertFalse(reborn.isOff(FeatureFlags.BLEND, t0))
        rig.give(reborn, token(4, issuedAt = t0 + hour, flags = "{}"))
        assertNull(reborn.revision, "rev 4 после принятого rev 5 отвергнута")
        assertTrue(file.readBytes().contentEquals(byteArrayOf(0, 110, 111, 116, -1)), "испорченный файл не переписан старой ревизией")

        val sameIssued = rig.make()
        rig.give(sameIssued, token(5, issuedAt = t0))
        assertEquals(5L, sameIssued.revision, "rev 5 с тем же issued_at принята")

        file.writeText("garbage")
        val older = rig.make()
        rig.give(older, token(5, issuedAt = t0 - 1))
        assertNull(older.revision, "rev 5, но выпущена раньше")
        val newer = rig.make()
        rig.give(newer, token(5, issuedAt = t0 + 1))
        assertEquals(5L, newer.revision, "rev 5 с более поздним issued_at принята")
        assertEquals("5 ${t0 + 1}", markFile.readText())
    }

    @Test
    fun `corrupt or missing mark is restored from the valid token`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(6, issuedAt = t0))
        for (damage in listOf<String?>(null, "junk", "6", "0 0", "6 $t0 extra", "-6 $t0")) {
            if (damage == null) markFile.delete() else markFile.writeText(damage)
            val flags = rig.make()
            rig.give(flags, token(5))
            assertEquals(6L, flags.revision, "младшая отвергнута, токен действует: $damage")
            assertEquals("6 $t0", markFile.readText(), "отметка восстановлена из токена: $damage")
        }
    }

    @Test
    fun `mark alone blocks older documents when the token file is gone`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(7))
        file.delete()
        val flags = rig.make().also { it.load() }
        assertNull(flags.revision)
        rig.give(flags, token(6))
        assertNull(flags.revision)
        rig.give(flags, token(7))
        assertEquals(7L, flags.revision)
    }

    @Test
    fun `process floor still blocks older documents while the token is corrupt`() = runTest {
        val rig = Rig()
        val flags = rig.make()
        rig.give(flags, token(8))
        file.writeBytes(byteArrayOf(0, 110, 111, 116, -1))
        markFile.delete()
        rig.give(flags, token(7))
        assertNull(flags.revision, "в этом процессе 8 уже видели: 7 не принимаем, испорченное считается отсутствующим")
        assertEquals("8 $t0", markFile.readText(), "отметка поднята из процесса")
    }

    @Test
    fun `floor rises from a valid saved file read in this process`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(8))
        val flags = rig.make()
        flags.load()
        file.writeText("garbage")
        rig.give(flags, token(7))
        assertNull(flags.revision)
    }

    @Test
    fun `unwritable file still applies the document and still blocks older ones`() = runTest {
        val storage = object : FlagsStorage {
            override fun read(): String? = null
            override fun write(token: String) = throw IOException("диск полон")
            override fun readMark(): String? = null
            override fun writeMark(text: String) = throw IOException("диск полон")
        }
        val rig = Rig(storage = storage)
        val flags = rig.make()
        rig.give(flags, token(5))
        assertTrue(flags.isOff(FeatureFlags.BLEND, t0), "действует и без файла")
        rig.give(flags, token(4, flags = "{}"))
        // как на Windows: после отказа состояние снова читается из файла, которого нет; главное — 4 не принята
        assertNull(flags.revision)
        rig.give(flags, token(5))
        assertEquals(5L, flags.revision, "та же ревизия принимается")
    }

    @Test
    fun `rejected documents leave the saved file untouched`() = runTest {
        val rig = Rig()
        val flags = rig.make()
        rig.give(flags, token(5))
        val before = file.readText()
        rig.give(flags, token(4))
        rig.give(flags, sign(payload(6, flags = """{"BAD":{"platforms":["ios"],"until":$t0}}""")))
        assertEquals(before, file.readText())
        assertEquals(5L, flags.revision)
    }

    // endregion

    // region нет ключей

    @Test
    fun `without keys flags never apply and nothing is stored`() = runTest {
        for (verify in listOf<() -> ((String, String) -> String)?>({ null }, { error("ключи не разобраны") })) {
            val rig = Rig(verify = verify, storage = MemoryStorage())
            val flags = rig.make()
            flags.load()
            rig.give(flags, token(1))
            assertNull(flags.revision)
            assertFalse(flags.isOff(FeatureFlags.BLEND, t0))
            assertNull(rig.storage.read())
            assertNull(rig.storage.readMark())
            assertEquals(0, rig.calls, "нет ключей — ни одного запроса config")
        }
    }

    @Test
    fun `start without keys makes no requests even when online`() = runTest {
        val rig = Rig(verify = { null }, storage = MemoryStorage())
        val flags = rig.make()
        val online = MutableStateFlow(true)
        flags.start(backgroundScope, online)
        runCurrent()
        advanceTimeBy(2 * RemoteFlags.REFRESH_EVERY_MS)
        runCurrent()
        assertEquals(0, rig.calls)
    }

    // endregion

    // region расписание и офлайн

    @Test
    fun `offline never reaches the network and online resumes`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.offline = true
        rig.answer = token(1)
        assertFalse(flags.refresh())
        rig.now += 10 * hour
        assertFalse(flags.refresh())
        assertEquals(0, rig.calls)
        assertNull(flags.revision)

        rig.offline = false
        assertTrue(flags.refresh())
        assertEquals(1, rig.calls)
        assertEquals(1L, flags.revision)
    }

    @Test
    fun `offline switched on during a request drops its answer`() = runTest {
        val storage = MemoryStorage()
        val rig = Rig(storage = storage)
        val flags = RemoteFlags(storage, { { t, p -> verifier.verifiedDecisionBody(t, p) } }, { rig.offline = true; token(1) }, { rig.offline }, { t0 })
        assertTrue(flags.refresh())
        assertNull(flags.revision)
        assertNull(storage.read())
    }

    @Test
    fun `requests go at launch and then at most once per 30 minutes`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.answer = token(1)
        assertTrue(flags.refresh(), "первый после запуска — сразу")
        rig.now += RemoteFlags.REFRESH_EVERY_MS - 1
        assertFalse(flags.refresh())
        rig.now += 1
        assertTrue(flags.refresh())
        assertEquals(2, rig.calls)
        rig.now -= hour
        assertTrue(flags.refresh(), "часы ушли назад — не залипаем")
    }

    @Test
    fun `wait for the next request counts from the last attempt`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        assertEquals(RemoteFlags.MIN_WAIT_MS, flags.untilNextRefreshMs(), "попыток ещё не было")
        flags.refresh()
        assertEquals(RemoteFlags.REFRESH_EVERY_MS, flags.untilNextRefreshMs())
        rig.now += 10 * 60_000L
        assertEquals(20 * 60_000L, flags.untilNextRefreshMs())
        rig.now += 19 * 60_000L + 30_000L
        assertEquals(RemoteFlags.MIN_WAIT_MS, flags.untilNextRefreshMs(), "остаток меньше минимума — минимум")
        rig.now += hour
        assertEquals(RemoteFlags.MIN_WAIT_MS, flags.untilNextRefreshMs())
    }

    @Test
    fun `loop asks again 30 minutes after the last attempt not 60`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val clock = { t0 + testScheduler.currentTime }
        val online = MutableStateFlow(true)
        val flags = RemoteFlags(rig.storage, { { t, p -> verifier.verifiedDecisionBody(t, p) } }, { rig.calls += 1; null }, { !online.value }, clock)
        flags.start(backgroundScope, online)
        runCurrent()
        assertEquals(1, rig.calls)
        advanceTimeBy(RemoteFlags.REFRESH_EVERY_MS - 1)
        runCurrent()
        assertEquals(1, rig.calls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, rig.calls, "ровно через 30 минут после попытки")
        advanceTimeBy(RemoteFlags.REFRESH_EVERY_MS)
        runCurrent()
        assertEquals(3, rig.calls)
    }

    @Test
    fun `network failure keeps the state and counts as an attempt`() = runTest {
        val rig = Rig(storage = MemoryStorage())
        val flags = rig.make()
        rig.give(flags, token(1))
        rig.failure = IOException("нет сети")
        rig.give(flags, token(2))
        assertEquals(1L, flags.revision)
        assertTrue(flags.isOff(FeatureFlags.BLEND, t0))
        assertFalse(flags.refresh(), "после сбоя тоже не чаще раза в 30 минут")
        assertEquals(2, rig.calls)
    }

    @Test
    fun `server without the field keeps the saved document`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(4))
        val reborn = rig.make()
        reborn.load()
        rig.give(reborn, null)
        assertEquals(4L, reborn.revision)
    }

    @Test
    fun `start loads the saved document asks when online and ticks at the deadline`() = runTest {
        val rig = Rig()
        rig.give(rig.make(), token(1, flags = blend(t0 + 2 * RemoteFlags.REFRESH_EVERY_MS + 5)))
        rig.calls = 0
        val clock = { t0 + testScheduler.currentTime }
        val online = MutableStateFlow(false)
        val flags = RemoteFlags(rig.storage, { { t, p -> verifier.verifiedDecisionBody(t, p) } }, { rig.calls += 1; null }, { !online.value }, clock)
        flags.start(backgroundScope, online)
        runCurrent()
        assertEquals(1L, flags.revision, "сохранённое читается сразу")
        assertTrue(flags.isOff(FeatureFlags.BLEND))
        assertEquals(0, rig.calls, "офлайн: запросов нет")

        online.value = true
        runCurrent()
        assertEquals(1, rig.calls, "вышли из офлайна — запрос")

        val tick = flags.tick.value
        advanceTimeBy(2 * RemoteFlags.REFRESH_EVERY_MS + 6)
        runCurrent()
        assertTrue(flags.tick.value > tick, "срок наступил — экран перечитывает")
        assertFalse(flags.isOff(FeatureFlags.BLEND))
        assertTrue(rig.calls >= 2, "раз в 30 минут")
    }

    // endregion

    // region точка выполнения: сет

    @Test
    fun `set play does nothing while blend is off remotely and keeps the setting`() = runTest {
        val access = FakeAccess()
        var enabled = 0
        var off = true
        val store = BlendSetStore(access, blendOff = { off }) { enabled += 1 }
        val played = mutableListOf<List<Track>>()
        val player = object : BlendSetPlayer {
            override fun play(list: List<Track>, at: Int, context: String) {
                played += list
            }
        }
        store.start((0 until 3).map { Track(ref = "sc:$it", title = "t$it", artist = "a", durationMs = 180_000) }, "Лето")
        for (ref in access.answers.keys.toList()) access.answer(ref)
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        val result = assertNotNull(store.result())

        store.play(player)
        assertEquals(0, enabled, "настройка не пишется")
        assertTrue(played.isEmpty())
        assertSame(result, store.result(), "сет не потерян")

        off = false
        store.play(player)
        assertEquals(1, enabled)
        assertEquals(3, played.single().size)
    }

    // endregion

    private class MemoryStorage : FlagsStorage {
        private var text: String? = null
        private var mark: String? = null
        override fun read() = text
        override fun write(token: String) {
            text = token
        }

        override fun readMark() = mark
        override fun writeMark(text: String) {
            mark = text
        }
    }
}
