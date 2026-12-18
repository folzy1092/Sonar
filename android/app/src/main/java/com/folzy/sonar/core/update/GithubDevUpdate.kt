package com.folzy.sonar.core.update

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.array
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// Канал «Только мне» (`dev`) — напрямую с GitHub Releases открытого репозитория, сервер Sonar не участвует
// (docs/UPDATE_CHANNELS.md, «Только мне — напрямую с GitHub»; менять во всех местах сразу: Windows, iPhone, Android).
// Поиск: список релизов → самый большой `android-build-<N>` новее установленной с загруженным `Sonar.apk` и `digest` →
// коммит сборки уже в `main` (compare, не больше трёх кандидатов) → при вшитых ключах CI — `sonar-artifact.jws`.
// Скачивание — только HTTPS и редиректы на хосты GitHub из списка, без токенов и cookies; размер и SHA-256 сверяются
// с ответом GitHub, сертификат APK — с установленным приложением ([ApkSigners]).
// Транспорт — интерфейсом [GithubHttp]: логика проверяется юнит-тестами на JVM без сети.

/** Ответ GitHub: тело читается потоком и обязательно закрывается. */
interface GithubResponse : Closeable {
    val code: Int

    fun header(name: String): String?

    val body: InputStream
}

/** Один GET к GitHub: без токенов, cookies и автоматических редиректов (их разбирает [GithubDev.openDownload]). Нет связи — [IOException]. */
interface GithubHttp {
    /** `download` — скачивание файла: без общего предела на запрос (только таймауты соединения и чтения). */
    suspend fun get(url: String, accept: String, download: Boolean = false): GithubResponse
}

/** Постоянные GitHub и общие правила канала. */
object GithubDev {
    const val API = "https://api.github.com/repos/folzy1092/Sonar"
    const val RELEASES_URL = "$API/releases?per_page=30"
    private const val DOWNLOAD_BASE = "https://github.com/folzy1092/Sonar/releases/download/"
    private const val PAGE_BASE = "https://github.com/folzy1092/Sonar/releases/tag/"
    const val USER_AGENT = "Sonar-Updater"
    const val API_ACCEPT = "application/vnd.github+json"
    const val FILE_ACCEPT = "application/octet-stream"
    const val APK = "Sonar.apk"
    const val JWS = "sonar-artifact.jws"
    const val REQUEST_TIMEOUT_MS = 15_000L
    const val CHECK_TIMEOUT_MS = 45_000L
    const val MAX_BRANCH_CHECKS = 3
    const val MAX_REDIRECTS = 5
    const val JWS_MAX_BYTES = 8_192
    const val LIST_MAX_BYTES = 4 * 1024 * 1024
    const val APK_MAX_BYTES = 200L * 1024 * 1024

    /** Хосты, на которые можно идти за файлом (и по редиректам). */
    val DOWNLOAD_HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")

    private val TAG = Regex("""android-build-([1-9][0-9]{0,8})""")
    private val REDIRECTS = setOf(301, 302, 303, 307, 308)

    fun buildOf(tag: String): Int? = TAG.matchEntire(tag)?.groupValues?.get(1)?.toIntOrNull()

    /** Тег проверен [buildOf]: подставляется в путь как есть. */
    fun downloadUrl(tag: String, file: String): String = "$DOWNLOAD_BASE$tag/$file"

    fun pageUrl(tag: String): String = "$PAGE_BASE$tag"

    /** Только `https://` на хост из [DOWNLOAD_HOSTS], без логина в адресе и чужого порта. */
    fun isAllowedDownload(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && host in DOWNLOAD_HOSTS && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port == HTTPS_PORT)
    }

    /**
     * GET файла с ручным разбором редиректов: каждый адрес цепочки обязан пройти [isAllowedDownload], иначе отказ
     * «сборка не прошла проверку». Ответ не 2xx — типовая ошибка GitHub ([GithubDevErrors.status]).
     */
    suspend fun openDownload(http: GithubHttp, url: String, now: () -> Long): GithubResponse {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            if (!isAllowedDownload(current)) throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
            val response = http.get(current, FILE_ACCEPT, download = true)
            if (response.code in REDIRECTS) {
                val location = response.header("Location")
                response.close()
                current = location?.let { target -> runCatching { URI(current).resolve(target.trim()).toString() }.getOrNull() }
                    ?: throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
                return@repeat
            }
            if (response.code !in OK_RANGE) {
                val error = GithubDevErrors.status(response.code, response::header, now())
                response.close()
                throw error
            }
            return response
        }
        throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
    }

    /** Тело не длиннее `limit` байт; длиннее — `null`. */
    fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    internal const val BUFFER_BYTES = 64 * 1024
    private const val HTTPS_PORT = 443
    internal val OK_RANGE = 200..299
}

/** Причины отказа канала «Только мне» — русские ключи словаря (см. UpdateTextsTranslatedTest). */
object GithubDevErrors {
    const val NO_NETWORK = "Нет сети"
    const val UNAVAILABLE = "GitHub недоступен"
    const val ANSWERED = "GitHub ответил {code}"
    const val RATE_LIMITED = "Лимит запросов GitHub: повтори через {minutes} мин"
    const val NO_BUILDS = "На GitHub нет подходящих сборок"
    const val VERIFY_FAILED = "Сборка с GitHub не прошла проверку — файл не установлен"
    const val SIGNER_MISMATCH = "Сборка подписана другим ключом — файл не установлен"
    const val TIMEOUT = "GitHub не ответил вовремя"

    private const val TOO_MANY = 429
    private const val FORBIDDEN = 403
    private const val MINUTE_MS = 60_000L

    /** Минут до сброса лимита (`X-RateLimit-Reset`, Unix-секунды, или `Retry-After`, секунды); не меньше одной. */
    fun rateLimitMinutes(reset: String?, retryAfter: String?, nowMs: Long): Long {
        val waitMs = reset?.trim()?.toLongOrNull()?.let { it * 1000 - nowMs }
            ?: retryAfter?.trim()?.toLongOrNull()?.let { it * 1000 }
            ?: MINUTE_MS
        return maxOf(1L, (waitMs + MINUTE_MS - 1) / MINUTE_MS)
    }

    /** Ответ не 2xx → ошибка: лимит (403/429 с `X-RateLimit-Remaining: 0`, любой 429), 5xx — «недоступен», прочее — код. */
    fun status(code: Int, header: (String) -> String?, nowMs: Long): ApkDownloadException {
        val exhausted = header("X-RateLimit-Remaining")?.trim() == "0"
        if (code == TOO_MANY || (code == FORBIDDEN && exhausted)) {
            val minutes = rateLimitMinutes(header("X-RateLimit-Reset"), header("Retry-After"), nowMs)
            return ApkDownloadException(RATE_LIMITED, mapOf("minutes" to "$minutes"), code)
        }
        if (code >= 500) return ApkDownloadException(UNAVAILABLE, httpCode = code)
        return ApkDownloadException(ANSWERED, mapOf("code" to "$code"), code)
    }

    /** Сбой связи: таймаут, нет сети на телефоне или GitHub не достучаться. */
    fun network(error: IOException, hasNetwork: Boolean): ApkDownloadException = when {
        error is ApkDownloadException -> error
        error is InterruptedIOException -> ApkDownloadException(TIMEOUT)
        !hasNetwork -> ApkDownloadException(NO_NETWORK)
        else -> ApkDownloadException(UNAVAILABLE)
    }
}

/** Годная сборка Android из списка релизов GitHub. */
data class GithubRelease(
    val tag: String,
    val build: Int,
    /** SHA коммита сборки (`target_commitish`). */
    val commit: String,
    val version: String?,
    val notes: String,
    val publishedAt: Long?,
    val apkSize: Long,
    /** Строчные hex из `digest` ассета. */
    val apkSha256: String,
    val hasJws: Boolean,
)

/** Разбор ответа `GET /releases` — чистые функции. */
object GithubReleases {
    private val DIGEST = Regex("""sha256:([0-9a-fA-F]{64})""")
    private val COMMIT = Regex("""[0-9a-fA-F]{40}""")
    private val VERSION = Regex("""Sonar ([0-9]+\.[0-9]+\.[0-9]+)""")

    /**
     * Сборки Android, новые сверху. Пропускаются черновики, чужие теги (`*-latest`, другие платформы), релизы без
     * `Sonar.apk` в состоянии `uploaded`, без размера или без `digest`, без SHA коммита. Не JSON-массив — `null`.
     */
    fun parse(text: String): List<GithubRelease>? {
        val root = runCatching { SonarJson.parseToJsonElement(text) }.getOrNull()
        val list = root.takeIf { it is kotlinx.serialization.json.JsonArray }?.array ?: return null
        return list.mapNotNull(::release).distinctBy { it.build }.sortedByDescending { it.build }
    }

    private fun release(item: JsonElement): GithubRelease? {
        if (!item.isObject || item["draft"].bool != false) return null
        val tag = item["tag_name"].string ?: return null
        val build = GithubDev.buildOf(tag) ?: return null
        val commit = item["target_commitish"].string?.takeIf { COMMIT.matches(it) }?.lowercase() ?: return null
        val assets = item["assets"].array.orEmpty()
        val apk = assets.firstOrNull { uploaded(it, GithubDev.APK) } ?: return null
        val size = apk["size"].long?.takeIf { it in 1..GithubDev.APK_MAX_BYTES } ?: return null
        val sha = apk["digest"].string?.let { DIGEST.matchEntire(it.trim()) }?.groupValues?.get(1)?.lowercase() ?: return null
        val jws = assets.firstOrNull { uploaded(it, GithubDev.JWS) }
        return GithubRelease(
            tag = tag,
            build = build,
            commit = commit,
            version = item["name"].string?.let { VERSION.find(it) }?.groupValues?.get(1),
            notes = item["body"].string.orEmpty(),
            publishedAt = item["published_at"].string?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() },
            apkSize = size,
            apkSha256 = sha,
            hasJws = jws != null && (jws["size"].long ?: 0L) in 1..GithubDev.JWS_MAX_BYTES.toLong(),
        )
    }

    private fun uploaded(asset: JsonElement, name: String): Boolean =
        asset["name"].string == name && asset["state"].string == "uploaded"

    /** Сборки новее установленной, новые сверху. */
    fun newer(releases: List<GithubRelease>, installedBuild: Int): List<GithubRelease> =
        releases.filter { it.build > installedBuild }.sortedByDescending { it.build }

    /** Выпуски для «Что нового» из заметок релизов (пустые пропускаются), новые сверху. */
    fun history(releases: List<GithubRelease>): List<UpdateHistoryEntry> = releases.mapNotNull { release ->
        val sections = noteLines(release.notes)
        if (sections.isEmpty) return@mapNotNull null
        UpdateHistoryEntry(
            release.build, release.version, release.publishedAt, sections.added, sections.changed, sections.fixed, sections.removed,
        )
    }.sortedByDescending { it.build }

    /** Сравнение `main...<sha>`: подходит, только если коммит сборки уже в `main`. */
    fun isOnMain(compareBody: String): Boolean {
        val status = runCatching { SonarJson.parseToJsonElement(compareBody) }.getOrNull()?.get("status")?.string
        return status == "identical" || status == "behind"
    }

    fun manifest(release: GithubRelease): UpdateManifest = UpdateManifest(
        enabled = true,
        build = release.build,
        version = release.version,
        title = null,
        notes = release.notes,
        pageUrl = GithubDev.pageUrl(release.tag),
        apkUrl = GithubDev.downloadUrl(release.tag, GithubDev.APK),
        minimumBuild = 0,
        size = release.apkSize,
        sections = null,
        publishedAt = release.publishedAt,
        github = GithubDevArtifact(release.tag, release.build, release.apkSize, release.apkSha256),
    )
}

/** Файл сборки с GitHub: что должно скачаться. */
data class GithubDevArtifact(val tag: String, val build: Int, val size: Long, val sha256: String) {
    val apkUrl: String get() = GithubDev.downloadUrl(tag, GithubDev.APK)

    /** Размер и SHA-256 совпали с `size` и `digest` из ответа GitHub; иначе [ApkDownloadException]. На IO. */
    fun verifyApk(file: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            file.inputStream().use { stream ->
                val chunk = ByteArray(GithubDev.BUFFER_BYTES)
                while (true) {
                    val count = stream.read(chunk)
                    if (count < 0) break
                    total += count
                    if (total > size) throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
                    digest.update(chunk, 0, count)
                }
            }
        } catch (error: ApkDownloadException) {
            throw error
        } catch (_: IOException) {
            throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (total != size || hex != sha256) throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
    }
}

/** Итог проверки канала «Только мне». */
sealed interface DevCheck {
    /** `changes` — выпуски новее установленной и не новее найденной; `archive` — «Что нового» канала. */
    data class Found(val manifest: UpdateManifest, val changes: List<UpdateHistoryEntry>, val archive: List<UpdateHistoryEntry>) : DevCheck

    data class UpToDate(val archive: List<UpdateHistoryEntry>) : DevCheck

    /** `reason` — русский ключ словаря. */
    data class Failed(val reason: String, val params: Map<String, String> = emptyMap()) : DevCheck
}

/** Источник канала «Только мне». */
interface DevUpdateSource {
    suspend fun check(installedBuild: Int): DevCheck

    /** «Что нового» канала; не получилось — `null`. */
    suspend fun archive(): List<UpdateHistoryEntry>?
}

/** GitHub Releases: сервер Sonar не спрашивается ни разу. */
class GithubDevSource(
    private val http: GithubHttp,
    /** Ключи CI вшиты — проверка `sonar-artifact.jws` обязательна; неверные ключи — [IllegalArgumentException]. */
    private val artifactVerifier: () -> CiArtifactVerifier?,
    private val hasNetwork: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private val checkTimeoutMs: Long = GithubDev.CHECK_TIMEOUT_MS,
    /** Где читать тела ответов (блокирующее чтение потока). */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : DevUpdateSource {
    override suspend fun check(installedBuild: Int): DevCheck = guarded {
        val releases = releases()
        if (releases.isEmpty()) return@guarded DevCheck.Failed(GithubDevErrors.NO_BUILDS)
        val archive = GithubReleases.history(releases).take(UpdateHistoryEntry.LIMIT)
        val newer = GithubReleases.newer(releases, installedBuild)
        if (newer.isEmpty()) return@guarded DevCheck.UpToDate(archive)
        val chosen = newer.take(GithubDev.MAX_BRANCH_CHECKS).firstOrNull { onMain(it.commit) }
            ?: return@guarded DevCheck.Failed(GithubDevErrors.NO_BUILDS)
        val verifier = try {
            artifactVerifier()
        } catch (_: IllegalArgumentException) {
            return@guarded DevCheck.Failed(GithubDevErrors.VERIFY_FAILED)
        }
        if (verifier != null) verifySignature(chosen, verifier)
        val changes = GithubReleases.history(releases.filter { it.build in (installedBuild + 1)..chosen.build })
            .take(UpdateHistoryEntry.LIMIT)
        DevCheck.Found(GithubReleases.manifest(chosen), changes, archive)
    }

    override suspend fun archive(): List<UpdateHistoryEntry>? {
        val result = guarded { DevCheck.UpToDate(GithubReleases.history(releases()).take(UpdateHistoryEntry.LIMIT)) }
        return (result as? DevCheck.UpToDate)?.archive
    }

    private suspend fun releases(): List<GithubRelease> {
        val body = api(GithubDev.RELEASES_URL) ?: throw ApkDownloadException(GithubDevErrors.UNAVAILABLE)
        return GithubReleases.parse(body) ?: throw ApkDownloadException(GithubDevErrors.UNAVAILABLE)
    }

    /** `compare/main...<sha>`: 404 / 422 (коммита нет в репозитории) — не в `main`. */
    private suspend fun onMain(commit: String): Boolean {
        val body = api("${GithubDev.API}/compare/main...$commit?per_page=1", missingIsNull = true) ?: return false
        return GithubReleases.isOnMain(body)
    }

    private suspend fun verifySignature(release: GithubRelease, verifier: CiArtifactVerifier) {
        if (!release.hasJws) throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
        val token = GithubDev.openDownload(http, GithubDev.downloadUrl(release.tag, GithubDev.JWS), now).use { response ->
            withContext(io) { GithubDev.readLimited(response.body, GithubDev.JWS_MAX_BYTES) }
        } ?: throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
        try {
            verifier.verify(token.decodeToString(), "android", release.tag, release.apkSize, release.apkSha256)
        } catch (_: IllegalArgumentException) {
            throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
        }
    }

    /** JSON API GitHub; `missingIsNull` — 404 и 422 дают `null`, а не ошибку. Тело больше предела — `null`. */
    private suspend fun api(url: String, missingIsNull: Boolean = false): String? =
        http.get(url, GithubDev.API_ACCEPT).use { response ->
            if (missingIsNull && (response.code == NOT_FOUND || response.code == UNPROCESSABLE)) return@use null
            if (response.code !in GithubDev.OK_RANGE) throw GithubDevErrors.status(response.code, response::header, now())
            withContext(io) { GithubDev.readLimited(response.body, GithubDev.LIST_MAX_BYTES) }?.decodeToString()
        }

    /** Вся проверка не дольше [checkTimeoutMs]; сбои — типовые причины. */
    private suspend fun guarded(work: suspend () -> DevCheck): DevCheck = try {
        withTimeout(checkTimeoutMs) { work() }
    } catch (_: TimeoutCancellationException) {
        DevCheck.Failed(GithubDevErrors.TIMEOUT)
    } catch (error: IOException) {
        val typed = GithubDevErrors.network(error, hasNetwork())
        DevCheck.Failed(typed.reason, typed.params)
    }

    private companion object {
        const val NOT_FOUND = 404
        const val UNPROCESSABLE = 422
    }
}

/** Скачивание APK с GitHub в `cacheDir/updates` — потоком в `.part`, не больше объявленного размера. */
class GithubApkDownloader(
    private val http: GithubHttp,
    private val directory: File,
    private val hasNetwork: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
) : ApkDownloading {
    override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            val size = expectedSize?.takeIf { it > 0 } ?: throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
            directory.mkdirs()
            directory.list()?.let { names -> ApkFiles.stale(names.toList(), build) }?.forEach { File(directory, it).delete() }
            val target = File(directory, ApkFiles.name(build))
            // готовый файл того же размера берём с диска: SHA-256 всё равно сверяется до установки
            if (target.exists() && target.length() == size) {
                onProgress(size, size)
                return@withContext target
            }
            val part = File(directory, ApkFiles.partName(build))
            try {
                val written = GithubDev.openDownload(http, url, now).use { response -> copy(response.body, part, size, onProgress) }
                if (written != size) throw ApkDownloadException("Файл скачался не целиком")
                target.delete()
                if (!part.renameTo(target)) throw ApkDownloadException("Не удалось сохранить файл обновления")
                target
            } catch (error: CancellationException) {
                part.delete()
                throw error
            } catch (error: IOException) {
                part.delete()
                throw GithubDevErrors.network(error, hasNetwork())
            } catch (error: Throwable) {
                part.delete()
                throw error
            }
        }

    override fun removeObsolete(installedBuild: Int) {
        directory.list()?.let { ApkFiles.obsolete(it.toList(), installedBuild) }?.forEach { File(directory, it).delete() }
    }

    private suspend fun copy(input: InputStream, out: File, total: Long, onProgress: (Long, Long) -> Unit): Long {
        var written = 0L
        var lastReport = 0L
        val buffer = ByteArray(GithubDev.BUFFER_BYTES)
        out.outputStream().use { sink ->
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (read > total - written) throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
                sink.write(buffer, 0, read)
                written += read
                if (written - lastReport >= REPORT_STEP_BYTES) {
                    lastReport = written
                    onProgress(written, total)
                }
            }
        }
        onProgress(written, total)
        return written
    }

    private companion object {
        const val REPORT_STEP_BYTES = 256 * 1024L
    }
}

/** GitHub через общий клиент приложения (сторож офлайна внутри): свои таймауты 15 с, без редиректов и cookies. */
class OkHttpGithub(base: OkHttpClient) : GithubHttp {
    private val client = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(GithubDev.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(GithubDev.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(GithubDev.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun get(url: String, accept: String, download: Boolean): GithubResponse {
        // задача вызывающего, а не `withContext`: та кончается сразу, а тело читают уже после возврата
        val owner = coroutineContext.job
        return withContext(Dispatchers.IO) { open(url, accept, download, owner) }
    }

    private fun open(url: String, accept: String, download: Boolean, owner: kotlinx.coroutines.Job): GithubResponse {
        val request = Request.Builder().url(url).header("Accept", accept).header("User-Agent", GithubDev.USER_AGENT).get().build()
        val call = client.newCall(request)
        if (!download) call.timeout().timeout(GithubDev.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        // отмена корутины (и общий предел проверки) режет сам вызов, в том числе чтение тела
        val cancel = owner.invokeOnCompletion { call.cancel() }
        try {
            return OkGithubResponse(call.execute(), cancel)
        } catch (error: Throwable) {
            cancel.dispose()
            throw error
        }
    }

    private class OkGithubResponse(private val response: Response, private val cancel: DisposableHandle) : GithubResponse {
        override val code: Int get() = response.code

        override fun header(name: String): String? = response.header(name)

        override val body: InputStream get() = response.body.byteStream()

        override fun close() {
            response.close()
            cancel.dispose()
        }
    }
}
