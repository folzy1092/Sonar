package com.folzy.sonar.core.update

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Канал «Только мне» (docs/UPDATE_CHANNELS.md): без сети — GitHub подменён, ответы собраны здесь.
class GithubDevUpdateTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class FakeResponse(
        override val code: Int,
        private val bytes: ByteArray = ByteArray(0),
        private val headers: Map<String, String> = emptyMap(),
    ) : GithubResponse {
        constructor(code: Int, text: String, headers: Map<String, String> = emptyMap()) : this(code, text.encodeToByteArray(), headers)

        override fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override val body: InputStream get() = ByteArrayInputStream(bytes)

        override fun close() {}
    }

    private class FakeGithub(val route: suspend (String) -> GithubResponse) : GithubHttp {
        val calls = mutableListOf<String>()

        override suspend fun get(url: String, accept: String, download: Boolean): GithubResponse {
            calls += url
            return route(url)
        }
    }

    private val apk = ByteArray(4096) { (it * 31).toByte() }
    private val apkSha = sha256(apk)

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun commit(n: Int) = "%040x".format(n)

    private fun release(
        n: Int,
        tag: String = "android-build-$n",
        draft: Boolean = false,
        state: String = "uploaded",
        digest: String? = "sha256:$apkSha",
        apkName: String = "Sonar.apk",
        jws: Boolean = false,
        body: String = "- feat: сборка $n",
    ): String {
        val digestField = digest?.let { ""","digest":"$it"""" }.orEmpty()
        val jwsAsset = if (jws) """,{"name":"sonar-artifact.jws","state":"uploaded","size":300}""" else ""
        return """{"tag_name":"$tag","name":"Sonar 1.2.0 ($n) для Android","draft":$draft,"prerelease":false,
            |"target_commitish":"${commit(n)}","published_at":"2026-12-18T05:23:35Z","body":"$body",
            |"assets":[{"name":"$apkName","state":"$state","size":${apk.size}$digestField}$jwsAsset]}""".trimMargin()
    }

    private fun list(vararg releases: String) = "[" + releases.joinToString(",") + "]"

    private fun compare(status: String) = FakeResponse(200, """{"status":"$status","ahead_by":0}""")

    private fun github(
        releases: String,
        onMain: (String) -> String = { "behind" },
        extra: (String) -> GithubResponse? = { null },
    ) = FakeGithub { url ->
        extra(url) ?: when {
            url == GithubDev.RELEASES_URL -> FakeResponse(200, releases)
            url.startsWith("${GithubDev.API}/compare/main...") -> compare(onMain(url.substringAfter("main...").substringBefore('?')))
            else -> FakeResponse(404)
        }
    }

    // чтение тел — на планировщике теста: иначе виртуальное время предела проверки убежит вперёд настоящего IO
    private fun TestScope.source(http: GithubHttp, verifier: CiArtifactVerifier? = null, hasNetwork: Boolean = true, now: Long = 1_000_000L) =
        GithubDevSource(http, { verifier }, { hasNetwork }, { now }, io = StandardTestDispatcher(testScheduler))

    // --- выбор сборки

    @Test
    fun `parse keeps only uploaded android apks with a digest, newest first`() {
        val parsed = GithubReleases.parse(
            list(
                release(30, tag = "windows-v1.2.0+30"),
                release(29, tag = "ios-build-29"),
                release(28, tag = "android-build-latest"),
                release(27, draft = true),
                release(26, state = "new"),
                release(25, digest = null),
                release(24, apkName = "Other.apk"),
                release(21),
                release(23),
            ),
        )

        assertEquals(listOf(23, 21), parsed?.map { it.build })
        assertEquals("1.2.0", parsed?.first()?.version)
        assertEquals(apkSha, parsed?.first()?.apkSha256)
        assertNull(GithubReleases.parse("""{"message":"x"}"""))
    }

    @Test
    fun `newest build above installed that is on main is found`() = runTest {
        val http = github(list(release(12), release(15), release(14), release(9)))

        val result = assertIs<DevCheck.Found>(source(http).check(installedBuild = 10))

        assertEquals(15, result.manifest.build)
        assertEquals("https://github.com/folzy1092/Sonar/releases/download/android-build-15/Sonar.apk", result.manifest.apkUrl)
        assertEquals(GithubDevArtifact("android-build-15", 15, apk.size.toLong(), apkSha), result.manifest.github)
        assertEquals(listOf(15, 14, 12), result.changes.map { it.build })
        assertTrue(http.calls.none { "try-sonar" in it })
    }

    @Test
    fun `nothing newer is up to date and no branch check is made`() = runTest {
        val http = github(list(release(10), release(9)))

        assertIs<DevCheck.UpToDate>(source(http).check(installedBuild = 10))
        assertEquals(listOf(GithubDev.RELEASES_URL), http.calls)
    }

    @Test
    fun `no android builds at all is a typed failure`() = runTest {
        val result = source(github(list(release(30, tag = "ios-build-30")))).check(10)

        assertEquals(DevCheck.Failed(GithubDevErrors.NO_BUILDS), result)
    }

    @Test
    fun `builds off main are skipped and at most three are checked`() = runTest {
        val skip = github(list(release(15), release(14), release(13)), onMain = { if (it == commit(15)) "diverged" else "identical" })
        assertEquals(14, assertIs<DevCheck.Found>(source(skip).check(10)).manifest.build)

        val none = github(list(release(15), release(14), release(13), release(12)), onMain = { "ahead" })
        assertEquals(DevCheck.Failed(GithubDevErrors.NO_BUILDS), source(none).check(10))
        assertEquals(3, none.calls.count { "/compare/" in it })
    }

    @Test
    fun `branch status - only identical and behind count`() {
        assertTrue(GithubReleases.isOnMain("""{"status":"identical"}"""))
        assertTrue(GithubReleases.isOnMain("""{"status":"behind"}"""))
        assertFalse(GithubReleases.isOnMain("""{"status":"ahead"}"""))
        assertFalse(GithubReleases.isOnMain("""{"status":"diverged"}"""))
        assertFalse(GithubReleases.isOnMain("not json"))
    }

    @Test
    fun `missing commit in the repository skips the candidate`() = runTest {
        val http = github(list(release(15), release(14))) { url ->
            if (url.contains(commit(15))) FakeResponse(404) else null
        }

        assertEquals(14, assertIs<DevCheck.Found>(source(http).check(10)).manifest.build)
    }

    // --- ошибки

    @Test
    fun `rate limit says in how many minutes to retry`() = runTest {
        val now = 1_000_000L
        val reset = (now + 90_000) / 1000
        val http = FakeGithub { FakeResponse(403, "{}", mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "$reset")) }

        val result = source(http, now = now).check(10)

        assertEquals(DevCheck.Failed(GithubDevErrors.RATE_LIMITED, mapOf("minutes" to "2")), result)
        assertEquals(1L, GithubDevErrors.rateLimitMinutes(null, null, now))
        assertEquals(GithubDevErrors.RATE_LIMITED, GithubDevErrors.status(429, { null }, now).reason)
        assertEquals(GithubDevErrors.ANSWERED, GithubDevErrors.status(403, { null }, now).reason)
    }

    @Test
    fun `server errors, no network, unreachable and timeouts are told apart`() = runTest {
        assertEquals(DevCheck.Failed(GithubDevErrors.UNAVAILABLE), source(FakeGithub { FakeResponse(502) }).check(10))
        val down = FakeGithub { throw IOException("down") }
        assertEquals(DevCheck.Failed(GithubDevErrors.NO_NETWORK), source(down, hasNetwork = false).check(10))
        assertEquals(DevCheck.Failed(GithubDevErrors.UNAVAILABLE), source(down, hasNetwork = true).check(10))
        assertEquals(DevCheck.Failed(GithubDevErrors.TIMEOUT), source(FakeGithub { throw SocketTimeoutException() }).check(10))
        assertEquals(DevCheck.Failed(GithubDevErrors.UNAVAILABLE), source(FakeGithub { FakeResponse(200, "<html>") }).check(10))
    }

    @Test
    fun `whole check is limited to 45 seconds`() = runTest {
        val slow = FakeGithub { url ->
            delay(20_000)
            if (url == GithubDev.RELEASES_URL) FakeResponse(200, list(release(15), release(14), release(13))) else compare("ahead")
        }

        assertEquals(DevCheck.Failed(GithubDevErrors.TIMEOUT), source(slow).check(10))
        assertEquals(3, slow.calls.size)
    }

    // --- подпись CI

    private val ciKey = Ed25519PrivateKeyParameters(SecureRandom())
    private val ciPublic = ciKey.generatePublicKey().encoded

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun jws(id: String, size: Long = apk.size.toLong(), sha: String = apkSha, platform: String = "android"): String {
        val kid = b64(MessageDigest.getInstance("SHA-256").digest(ciPublic))
        val header = b64("""{"alg":"EdDSA","kid":"$kid","typ":"sonar-artifact+jws"}""".encodeToByteArray())
        val payload = b64("""{"platform":"$platform","id":"$id","published_at":1,"size":$size,"sha256":"$sha"}""".encodeToByteArray())
        val signer = Ed25519Signer()
        signer.init(true, ciKey)
        val input = "$header.$payload".encodeToByteArray()
        signer.update(input, 0, input.size)
        return "$header.$payload.${b64(signer.generateSignature())}"
    }

    private fun verifier() = CiArtifactVerifier(listOf(b64(ciPublic)))

    private fun jwsUrl(n: Int) = "https://github.com/folzy1092/Sonar/releases/download/android-build-$n/sonar-artifact.jws"

    @Test
    fun `with ci keys a release without sonar-artifact jws is refused`() = runTest {
        val result = source(github(list(release(15))), verifier()).check(10)

        assertEquals(DevCheck.Failed(GithubDevErrors.VERIFY_FAILED), result)
    }

    @Test
    fun `with ci keys a valid signature is accepted and a wrong one is refused`() = runTest {
        val good = github(list(release(15, jws = true))) { if (it == jwsUrl(15)) FakeResponse(200, jws("android-build-15") + "\n") else null }
        assertEquals(15, assertIs<DevCheck.Found>(source(good, verifier()).check(10)).manifest.build)

        val wrongHash = github(list(release(15, jws = true))) { if (it == jwsUrl(15)) FakeResponse(200, jws("android-build-15", sha = "0".repeat(64))) else null }
        assertEquals(DevCheck.Failed(GithubDevErrors.VERIFY_FAILED), source(wrongHash, verifier()).check(10))

        val otherTag = github(list(release(15, jws = true))) { if (it == jwsUrl(15)) FakeResponse(200, jws("android-build-14")) else null }
        assertEquals(DevCheck.Failed(GithubDevErrors.VERIFY_FAILED), source(otherTag, verifier()).check(10))

        val badKeys = GithubDevSource(good, { throw SignedUpdateException("bad keys") }, io = StandardTestDispatcher(testScheduler))
        assertEquals(DevCheck.Failed(GithubDevErrors.VERIFY_FAILED), badKeys.check(10))
    }

    @Test
    fun `without ci keys no signature file is asked`() = runTest {
        val http = github(list(release(15, jws = true)))

        assertIs<DevCheck.Found>(source(http).check(10))
        assertTrue(http.calls.none { it.endsWith(".jws") })
    }

    // --- скачивание

    @Test
    fun `download hosts are https github only`() {
        assertTrue(GithubDev.isAllowedDownload("https://github.com/folzy1092/Sonar/releases/download/android-build-1/Sonar.apk"))
        assertTrue(GithubDev.isAllowedDownload("https://objects.githubusercontent.com/x?sig=1"))
        assertTrue(GithubDev.isAllowedDownload("https://release-assets.githubusercontent.com/x"))
        assertFalse(GithubDev.isAllowedDownload("http://github.com/x"))
        assertFalse(GithubDev.isAllowedDownload("https://github.com.evil.example/x"))
        assertFalse(GithubDev.isAllowedDownload("https://user@github.com/x"))
        assertFalse(GithubDev.isAllowedDownload("https://github.com:8443/x"))
        assertFalse(GithubDev.isAllowedDownload("https://try-sonar.ru/downloads/dev/x/Sonar.apk"))
    }

    private val apkUrl = GithubDev.downloadUrl("android-build-15", GithubDev.APK)

    private fun redirect(to: String) = FakeResponse(302, ByteArray(0), mapOf("Location" to to))

    @Test
    fun `download follows redirects to allowed hosts and verifies the digest`() = runTest {
        val cdn = "https://objects.githubusercontent.com/github-production-release-asset/1?sig=a"
        val http = FakeGithub { url -> if (url == apkUrl) redirect(cdn) else FakeResponse(200, apk) }
        val dir = folder.newFolder("updates")

        val file = GithubApkDownloader(http, dir).download(apkUrl, 15, apk.size.toLong()) { _, _ -> }

        assertEquals(listOf(apkUrl, cdn), http.calls)
        GithubDevArtifact("android-build-15", 15, apk.size.toLong(), apkSha).verifyApk(file)
        assertEquals(listOf("Sonar-15.apk"), dir.list()?.toList())
    }

    @Test
    fun `redirect to a foreign host is refused before any request to it`() = runTest {
        val http = FakeGithub { url -> if (url == apkUrl) redirect("https://evil.example/Sonar.apk") else FakeResponse(200, apk) }
        val dir = folder.newFolder("updates")

        val error = assertFailsWith<ApkDownloadException> { GithubApkDownloader(http, dir).download(apkUrl, 15, apk.size.toLong()) { _, _ -> } }

        assertEquals(GithubDevErrors.VERIFY_FAILED, error.reason)
        assertEquals(listOf(apkUrl), http.calls)
        assertEquals(emptyList(), dir.list()?.toList())
    }

    @Test
    fun `endless redirects are refused`() = runTest {
        val http = FakeGithub { url -> redirect(url) }

        assertFailsWith<ApkDownloadException> { GithubDev.openDownload(http, apkUrl) { 0L } }
        assertEquals(GithubDev.MAX_REDIRECTS + 1, http.calls.size)
    }

    @Test
    fun `body larger than the announced size is refused`() = runTest {
        val http = FakeGithub { FakeResponse(200, apk + byteArrayOf(1, 2, 3)) }
        val dir = folder.newFolder("updates")

        val error = assertFailsWith<ApkDownloadException> { GithubApkDownloader(http, dir).download(apkUrl, 15, apk.size.toLong()) { _, _ -> } }

        assertEquals(GithubDevErrors.VERIFY_FAILED, error.reason)
        assertEquals(emptyList(), dir.list()?.toList())
    }

    @Test
    fun `network failure during download is a github error, not the sonar server`() = runTest {
        val dir = folder.newFolder("updates")
        val error = assertFailsWith<ApkDownloadException> {
            GithubApkDownloader(FakeGithub { throw IOException("reset") }, dir, hasNetwork = { false }).download(apkUrl, 15, 10) { _, _ -> }
        }

        assertEquals(GithubDevErrors.NO_NETWORK, error.reason)
    }

    @Test
    fun `digest mismatch is refused`() {
        val file = File(folder.root, "Sonar-15.apk").apply { writeBytes(apk) }

        GithubDevArtifact("android-build-15", 15, apk.size.toLong(), apkSha).verifyApk(file)
        val wrongHash = assertFailsWith<ApkDownloadException> {
            GithubDevArtifact("android-build-15", 15, apk.size.toLong(), "0".repeat(64)).verifyApk(file)
        }
        assertEquals(GithubDevErrors.VERIFY_FAILED, wrongHash.reason)
        assertFailsWith<ApkDownloadException> { GithubDevArtifact("android-build-15", 15, apk.size - 1L, apkSha).verifyApk(file) }
    }

    // --- сертификат

    @Test
    fun `signer must be the same certificate set`() {
        val ours = byteArrayOf(1, 2, 3)
        val theirs = byteArrayOf(9, 9, 9)

        assertTrue(ApkSigners.same(listOf(ours), listOf(ours.copyOf())))
        assertFalse(ApkSigners.same(listOf(ours), listOf(theirs)))
        assertFalse(ApkSigners.same(listOf(ours), listOf(ours, theirs)))
        assertFalse(ApkSigners.same(emptyList(), emptyList()))
        assertFalse(ApkSigners.same(listOf(ours), emptyList()))
    }

    // --- правила

    @Test
    fun `github build is newer only by build number`() {
        val manifest = GithubReleases.manifest(GithubReleases.parse(list(release(15)))!!.single())

        assertTrue(UpdateRules.isNewer(manifest, 14))
        assertFalse(UpdateRules.isNewer(manifest, 15))
        assertFalse(UpdateRules.isNewer(manifest, 16))
        assertFalse(UpdateRules.isRequired(manifest, 14))
    }
}
