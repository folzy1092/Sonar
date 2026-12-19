package com.folzy.sonar.core.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.app.PendingIntent
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

// Установка обновления на устройстве: APK с сервера → файл `cacheDir/updates/Sonar-<сборка>.apk` → сессия PackageInstaller →
// системное окно подтверждения. Только Android: на iPhone это `SelfUpdater` с подписью IPA и InstallServer (не переносится).
// Нужно разрешение «Установка неизвестных приложений» (`REQUEST_INSTALL_PACKAGES`): без него «Обновить» ведёт в системные
// настройки. Подпись у обновления должна совпадать с установленной — иначе установщик ответит `FAILURE_CONFLICT`.
// Чистая часть (имена файлов, сверка размера, статусы установщика, стадии) проверяется юнит-тестами на JVM.

/** Имена файлов обновления и сверка размера. */
object ApkFiles {
    const val DIRECTORY = "updates"

    fun name(build: Int): String = "Sonar-$build.apk"

    /** Недокачанное лежит рядом под этим именем и становится APK только после сверки. */
    fun partName(build: Int): String = "${name(build)}.part"

    /** Размер сошёлся с объявленным; размера нет — годится любой непустой файл. */
    fun sizeMatches(expected: Long?, actual: Long): Boolean = if (expected != null && expected > 0) actual == expected else actual > 0

    /** Чужие и недокачанные файлы каталога (кроме APK этой сборки) — на удаление. */
    fun stale(names: List<String>, keepBuild: Int): List<String> = names.filter { it != name(keepBuild) }

    private val NAME = Regex("""Sonar-(\d+)\.apk(\.part)?""")

    /** Номер сборки из имени `Sonar-<сборка>.apk[.part]`; чужое имя — `null`. */
    fun buildOf(name: String): Int? = NAME.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Что удалить на старте приложения: APK сборок не новее установленной (уже стоят, нужды в них нет) и любые `.part`
     * (скачивание при старте не идёт, значит, это огрызки прерванной загрузки). Чужие имена не трогаем.
     */
    fun obsolete(names: List<String>, installedBuild: Int): List<String> = names.filter { name ->
        val build = buildOf(name) ?: return@filter false
        name.endsWith(".part") || build <= installedBuild
    }
}

/** Что ответил системный установщик. */
sealed interface InstallOutcome {
    /** Нужно подтверждение пользователя — окно открывает приёмник. */
    data object PendingUserAction : InstallOutcome

    data object Success : InstallOutcome

    /** `reason` — русский ключ словаря. */
    data class Failure(val reason: String) : InstallOutcome

    companion object {
        /** Статус `PackageInstaller.EXTRA_STATUS` → итог. */
        fun from(status: Int): InstallOutcome = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> PendingUserAction
            PackageInstaller.STATUS_SUCCESS -> Success
            PackageInstaller.STATUS_FAILURE_ABORTED -> Failure("Установка отменена")
            PackageInstaller.STATUS_FAILURE_BLOCKED -> Failure("Установку заблокировал телефон")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                Failure("Сборка не подходит к установленному Sonar")
            PackageInstaller.STATUS_FAILURE_INVALID -> Failure("Файл обновления повреждён, скачай заново")
            PackageInstaller.STATUS_FAILURE_STORAGE -> Failure("Не хватает места на телефоне")
            else -> Failure("Установка не удалась")
        }
    }
}

/** Стадия обновления на устройстве. */
sealed interface InstallStage {
    data object Idle : InstallStage

    /** Нет разрешения «Установка неизвестных приложений»: сначала системные настройки. */
    data object NeedsPermission : InstallStage

    /** `total` — 0, если размер неизвестен. */
    data class Downloading(val received: Long, val total: Long) : InstallStage {
        val fraction: Float get() = if (total > 0) (received.toFloat() / total).coerceIn(0f, 1f) else 0f
    }

    /** APK у установщика; окно подтверждения открыто — ждём нажатия в нём. */
    data object Confirming : InstallStage

    /**
     * Установщик просит подтверждение, но окно из фона Android 10+ не показывает. Окно ждёт здесь: экран открывает его,
     * когда пользователь вернулся в приложение, или по кнопке «Открыть установщик».
     */
    data class AwaitingUser(val window: ConfirmWindow) : InstallStage

    /** `reason` — русский ключ словаря, `params` — подстановки `{name}`. */
    data class Failed(val reason: String, val params: Map<String, String> = emptyMap()) : InstallStage {
        fun text(): String = t(reason, params)
    }
}

/** Системное окно подтверждения установки (`Intent` из ответа установщика; за функцией, чтобы JVM-тесты не трогали `Intent`). */
fun interface ConfirmWindow {
    fun open(context: Context)
}

/** Что делать с окном подтверждения установщика, когда пришёл ответ. */
enum class ConfirmationPlan {
    /** Открыть окно в приёмнике сразу и считать его открытым. */
    OpenNow,

    /** Только запомнить окно: его откроет экран, когда пользователь вернётся в приложение. */
    WaitForReturn,
}

/**
 * На переднем плане окно открываем всегда. В фоне Android 10+ (Q) запуск окна глушит, поэтому ждём возвращения;
 * на Android 8–9 фон его не глушит — открываем сразу, иначе при возврате откроется второе окно той же сессии.
 */
fun confirmationPlan(appVisible: Boolean, sdk: Int): ConfirmationPlan =
    if (appVisible || sdk < Build.VERSION_CODES.Q) ConfirmationPlan.OpenNow else ConfirmationPlan.WaitForReturn

/** Ошибка скачивания с русским ключом словаря; `httpCode` — код ответа сервера, 0 — ответа не было. */
class ApkDownloadException(val reason: String, val params: Map<String, String> = emptyMap(), val httpCode: Int = 0) : IOException(reason)

interface ApkDownloading {
    /** Скачивает APK сборки `build`; готовый файл с верным размером. `onProgress(получено, всего)`, всего 0 — неизвестно. */
    suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File

    /** Старт приложения: убрать файлы уже установленных сборок и висячие `.part` ([ApkFiles.obsolete]). Блокирующий. */
    fun removeObsolete(installedBuild: Int) {}
}

/** Скачивание APK — потоком в `.part`, размер сверяется до переименования. Сеть — только через общий клиент. */
class ApkDownloader(
    private val client: OkHttpClient,
    private val directory: File,
    private val signedOnly: Boolean = false,
) : ApkDownloading {
    private val downloadClient = if (signedOnly) client.newBuilder().followRedirects(false).followSslRedirects(false).build() else client
    override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            directory.list()?.let { names -> ApkFiles.stale(names.toList(), build) }?.forEach { File(directory, it).delete() }
            val target = File(directory, ApkFiles.name(build))
            if (signedOnly && (expectedSize == null || expectedSize <= 0)) {
                throw ApkDownloadException(UpdateChecker.SIGNATURE_FAILED)
            }
            if (ApkFiles.sizeMatches(expectedSize, target.length()) && target.exists()) {
                onProgress(target.length(), target.length())
                return@withContext target
            }
            val part = File(directory, ApkFiles.partName(build))
            val call = downloadClient.newCall(Request.Builder().url(url).build())
            val cancelOnStop = coroutineContext.job.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw ApkDownloadException("Сервер обновлений ответил {code}", mapOf("code" to "${response.code}"), response.code)
                    }
                    val total = expectedSize ?: response.body.contentLength().takeIf { it > 0 } ?: 0L
                    val written = copy(response.body.byteStream(), part, total, onProgress)
                    if (!ApkFiles.sizeMatches(total.takeIf { it > 0 }, written)) {
                        part.delete()
                        throw ApkDownloadException("Файл скачался не целиком")
                    }
                }
                target.delete()
                if (!part.renameTo(target)) throw ApkDownloadException("Не удалось сохранить файл обновления")
                target
            } catch (error: Throwable) {
                part.delete()
                throw error
            } finally {
                cancelOnStop.dispose()
            }
        }

    override fun removeObsolete(installedBuild: Int) {
        directory.list()?.let { ApkFiles.obsolete(it.toList(), installedBuild) }?.forEach { File(directory, it).delete() }
    }

    private suspend fun copy(input: java.io.InputStream, out: File, total: Long, onProgress: (Long, Long) -> Unit): Long {
        var written = 0L
        var lastReport = 0L
        val buffer = ByteArray(BUFFER_BYTES)
        input.use { source ->
            out.outputStream().use { sink ->
                while (true) {
                    coroutineContext.ensureActive()
                    val read = source.read(buffer)
                    if (read < 0) break
                    if (signedOnly && OfflineFlag.isOn) throw ApkDownloadException(UpdateChecker.OFFLINE)
                    if (signedOnly && read > total - written) throw ApkDownloadException(UpdateChecker.SIGNATURE_FAILED)
                    sink.write(buffer, 0, read)
                    written += read
                    if (written - lastReport >= REPORT_STEP_BYTES) {
                        lastReport = written
                        onProgress(written, total)
                    }
                }
            }
        }
        onProgress(written, total)
        return written
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val REPORT_STEP_BYTES = 256 * 1024L
    }
}

/** Системная часть установки (у теста — подмена). */
interface SystemInstaller {
    fun canInstall(): Boolean

    /** Отдать APK установщику. Блокирующий: вызывается не с главного потока. */
    suspend fun commit(apk: File, beforeCommit: suspend () -> Unit)
}

/** `PackageInstaller`: сессия на весь APK, ответ — в [UpdateInstallReceiver]. */
class PackageSessionInstaller(private val context: Context) : SystemInstaller {
    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    override suspend fun commit(apk: File, beforeCommit: suspend () -> Unit) {
        val installer = context.packageManager.packageInstaller
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite(APK_ENTRY, 0, apk.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                // Copy and fsync can outlive a session or publication. This is the last cancellable boundary.
                beforeCommit()
                coroutineContext.ensureActive()
                session.commit(resultIntent().intentSender)
            }
        } catch (error: Exception) {
            runCatching { installer.abandonSession(id) }
            throw error
        }
    }

    /** Явный приёмник и изменяемый PendingIntent: установщик дописывает в него статус. */
    private fun resultIntent(): PendingIntent {
        val intent = Intent(context, UpdateInstallReceiver::class.java).setPackage(context.packageName)
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }

    private companion object {
        const val APK_ENTRY = "sonar.apk"
        const val REQUEST_CODE = 4117
    }
}

/** Скачать → передать установщику, со стадиями для экрана. */
class ApkInstaller(
    private val downloader: ApkDownloading,
    private val system: SystemInstaller,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Номер установленной сборки: файлы не новее неё на старте удаляются. */
    private val installedBuild: Int = 0,
    /**
     * Свежая лента: объявленная сборка `build` с новой подписанной ссылкой; `null` — в ленте её больше нет. Не получилось
     * спросить ленту — [ApkDownloadException] с причиной.
     */
    private val refreshRelease: suspend (build: Int) -> UpdateRelease? = { null },
    private val signedOnly: Boolean = false,
    private val acceptDecision: (VerifiedSignedUpdate) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val sessionToken: () -> String? = { null },
    private val currentOrigin: () -> UpdateOrigin? = { null },
    private val refreshBound: (suspend (Int, UpdateOrigin) -> UpdateRelease?)? = null,
    /** Скачивание сборок «Только мне» с GitHub ([GithubApkDownloader]); `null` — такие сборки не ставятся. */
    private val devDownloader: ApkDownloading? = null,
    /** Сертификат APK с GitHub против установленного; `null` — проверить нечем, сборка не ставится. */
    private val signerCheck: ApkSignerCheck? = null,
) {
    private val stageFlow = MutableStateFlow<InstallStage>(InstallStage.Idle)
    private var job: Job? = null

    /** Системное окно установщика открыто и ждёт ответа; второе открывать нельзя, пока не пришёл итог установки. */
    private var windowBusy = false

    val stage: StateFlow<InstallStage> = stageFlow.asStateFlow()

    val isRunning: Boolean get() = job?.isActive == true

    /** На старте приложения, на IO: убрать APK установленных сборок и огрызки `.part`. Пока что-то качается — не трогаем. */
    fun cleanUp() {
        scope.launch(io) {
            if (!isRunning) downloader.removeObsolete(installedBuild)
        }
    }

    /** Установка уже у установщика (окно открыто или ждёт пользователя): новую не начинаем, иначе откроется второе окно. */
    val isHandedOver: Boolean get() = windowBusy || stageFlow.value is InstallStage.AwaitingUser

    fun start(release: UpdateRelease) {
        if (isRunning || isHandedOver) return
        val dev = release.manifest.github
        if (release.manifest.origin?.let { it != currentOrigin() } == true) {
            stageFlow.value = InstallStage.Failed(UpdateChecker.DECISION_REPLACED)
            return
        }
        if (dev != null && (dev.build != release.build || release.build <= installedBuild)) {
            // откатов нет: с GitHub ставится только сборка новее установленной
            stageFlow.value = InstallStage.Failed(GithubDevErrors.NO_BUILDS)
            return
        }
        if (dev == null && signedOnly && release.manifest.signed == null) {
            stageFlow.value = InstallStage.Failed(UpdateChecker.SIGNATURE_FAILED)
            return
        }
        if (dev == null && signedOnly && release.build <= installedBuild) {
            // эта сборка уже стоит или старее установленной: решение устарело, подпись тут ни при чём
            stageFlow.value = InstallStage.Failed(UpdateChecker.DECISION_REPLACED)
            return
        }
        val url = release.manifest.apkUrl
        if (url == null) {
            stageFlow.value = InstallStage.Failed("Установка не удалась")
            return
        }
        if (!system.canInstall()) {
            stageFlow.value = InstallStage.NeedsPermission
            return
        }
        stageFlow.value = InstallStage.Downloading(0, release.manifest.size ?: 0)
        // «Отменить» → «Обновить»: прежняя задача ещё сворачивается и удаляет свой `.part`; новая ждёт её конца
        val expectedSession = if (release.manifest.signed != null) sessionToken() else null
        val previous = job
        val next = scope.launch(start = CoroutineStart.LAZY) {
            previous?.cancelAndJoin()
            run(url, release, coroutineContext.job, expectedSession)
        }
        job = next
        next.start()
    }

    /** Только текущая задача пишет в стадию: отменённая и вытесненная молчат. */
    private fun isCurrent(self: Job): Boolean = job === self && self.isActive

    private fun publish(self: Job, stage: InstallStage) {
        if (isCurrent(self)) stageFlow.value = stage
    }

    private suspend fun run(url: String, release: UpdateRelease, self: Job, expectedSession: String?) {
        try {
            val dev = release.manifest.github
            val signed = if (signedOnly && dev == null) freshDecision(release) else null
            val file = if (dev != null) {
                devFile(dev) { received, total -> publish(self, InstallStage.Downloading(received, total)) }
            } else if (signed != null) {
                downloader.download(signed.downloadUrl, signed.build, signed.size) { received, total ->
                    publish(self, InstallStage.Downloading(received, total))
                }
            } else {
                download(url, release) { received, total -> publish(self, InstallStage.Downloading(received, total)) }
            }
            if (signed != null) verifyDownloaded(signed, file)
            publish(self, InstallStage.Confirming)
            try {
                withContext(io) {
                    system.commit(file) {
                        self.ensureActive()
                        if (signed != null) {
                            fun stillSameSession() {
                                if (release.manifest.origin?.let { it != currentOrigin() } == true ||
                                    sessionToken() != expectedSession || (signed.channel != "release" && expectedSession == null))
                                    throw ApkDownloadException(UpdateChecker.DECISION_REPLACED)
                            }
                            stillSameSession()
                            confirmHandoff(signed, file, release.manifest.origin, ::stillSameSession)
                        }
                    }
                }
            } catch (error: ApkDownloadException) {
                throw error // authorization/expiry is not a PackageInstaller I/O failure
            } catch (error: IOException) {
                // запись сессии установщика, а не сеть: «Нет связи» тут было бы враньём
                publish(self, InstallStage.Failed(HANDOVER_FAILED))
            }
        } catch (cancel: CancellationException) {
            throw cancel // `Idle` выставил `cancel()`; новая стадия — уже не наша
        } catch (error: ApkDownloadException) {
            publish(self, InstallStage.Failed(error.reason, error.params))
        } catch (error: IOException) {
            publish(self, InstallStage.Failed("Нет связи с сервером обновлений"))
        } catch (error: SecurityException) {
            publish(self, InstallStage.Failed("Установку заблокировал телефон"))
        } catch (error: Exception) {
            // кривой URL (`IllegalArgumentException`), `createSession` / `openWrite` и всё прочее: приложение не падает
            publish(self, InstallStage.Failed("Установка не удалась"))
        }
    }

    /**
     * Файл скачан: сверяем содержимое с подписанным решением, затем само решение. Срок решения (15 минут) мог кончиться,
     * пока качался большой файл, — тогда берём свежее решение и, если оно про тот же файл, продолжаем с этим же APK.
     * «Подпись не сошлась» — только если не сошлось содержимое. Офлайн и сбой сети файл не трогают: он уже проверен
     * по хешу, повтор возьмёт его с диска. Свежего решения нет или оно про другой файл — файл удаляется.
     */
    private suspend fun verifyDownloaded(decision: VerifiedSignedUpdate, file: File) {
        try {
            withContext(io) { decision.verifyApk(file) }
        } catch (_: IllegalArgumentException) {
            withContext(io) { file.delete() }
            throw ApkDownloadException(UpdateChecker.SIGNATURE_FAILED)
        }
        if (decision.channel == "dev") {
            val same = withContext(io) { runCatching { signerCheck?.sameSignerAsInstalled(file) }.getOrNull() == true }
            if (!same) {
                withContext(io) { file.delete() }
                throw ApkDownloadException(GithubDevErrors.SIGNER_MISMATCH)
            }
        }
    }

    /** Recheck the exact selected/reviewed server publication and local session immediately before OS handoff. */
    private suspend fun confirmHandoff(decision: VerifiedSignedUpdate, file: File, origin: UpdateOrigin?, sameSession: () -> Unit) {
        var current = decision
        if (decision.channel != "release" || SignedDecisionRules.isExpired(decision, now())) {
            // `refreshRelease` сам бросит `ApkDownloadException` при сбое сети или ленты — файл остаётся
            val fresh = sameSourceRelease(decision.build, origin)?.manifest?.signed?.takeIf {
                it.build == decision.build && it.channel == decision.channel && it.audience == decision.audience
            }
            current = SignedDecisionRules.renewed(decision, fresh) ?: run {
                withContext(io) { file.delete() }
                throw ApkDownloadException(UpdateChecker.DECISION_REPLACED)
            }
        }
        if (OfflineFlag.isOn) throw ApkDownloadException(UpdateChecker.OFFLINE)
        sameSession()
        try {
            acceptDecision(current)
            sameSession()
        } catch (_: IllegalArgumentException) {
            // ревизия старее принятой или область другая: решение заменено, а не подпись подделана
            withContext(io) { file.delete() }
            throw ApkDownloadException(UpdateChecker.DECISION_REPLACED)
        }
    }

    /**
     * «Только мне»: файл с GitHub по разрешённым хостам, затем размер и SHA-256 против `digest` GitHub и сертификат APK
     * против установленного Sonar. Не сошлось — файл удаляется, установщику ничего не передаётся.
     */
    private suspend fun devFile(artifact: GithubDevArtifact, onProgress: (Long, Long) -> Unit): File {
        val downloader = devDownloader ?: throw ApkDownloadException(GithubDevErrors.VERIFY_FAILED)
        val file = downloader.download(artifact.apkUrl, artifact.build, artifact.size, onProgress)
        try {
            withContext(io) { artifact.verifyApk(file) }
        } catch (error: ApkDownloadException) {
            withContext(io) { file.delete() }
            throw error
        }
        val sameSigner = withContext(io) { runCatching { signerCheck?.sameSignerAsInstalled(file) }.getOrNull() == true }
        if (!sameSigner) {
            withContext(io) { file.delete() }
            throw ApkDownloadException(GithubDevErrors.SIGNER_MISMATCH)
        }
        return file
    }

    private suspend fun sameSourceRelease(build: Int, expected: UpdateOrigin?): UpdateRelease? {
        if (expected != null && expected != currentOrigin()) throw ApkDownloadException(UpdateChecker.DECISION_REPLACED)
        val fresh = if (expected != null && refreshBound != null) refreshBound.invoke(build, expected) else refreshRelease(build)
        return fresh?.takeIf { it.manifest.origin == expected && (expected == null || expected == currentOrigin()) }
    }

    private suspend fun freshDecision(release: UpdateRelease): VerifiedSignedUpdate {
        val original = release.manifest.signed ?: throw ApkDownloadException(UpdateChecker.SIGNATURE_FAILED)
        val current = sameSourceRelease(release.build, release.manifest.origin)?.manifest?.signed
        if (current == null || !SignedDecisionRules.sameArtifact(original, current) || current.channel != original.channel ||
            current.build != original.build || current.audience != original.audience) {
            // в ленте уже другая сборка или решение снято: файл ещё не качали, подпись тут ни при чём
            throw ApkDownloadException(UpdateChecker.DECISION_REPLACED)
        }
        return current
    }

    /** Подписанная ссылка на закрытую сборку живёт сутки: на 403 / 404 один раз берём свежую из ленты и повторяем. */
    private suspend fun download(url: String, release: UpdateRelease, onProgress: (Long, Long) -> Unit): File {
        try {
            return downloader.download(url, release.build, release.manifest.size, onProgress)
        } catch (error: ApkDownloadException) {
            if (error.httpCode != HTTP_FORBIDDEN && error.httpCode != HTTP_NOT_FOUND) throw error
        }
        val fresh = refreshRelease(release.build) ?: throw ApkDownloadException("Этой сборки в ленте больше нет, проверь обновления ещё раз")
        val freshUrl = fresh.manifest.apkUrl ?: throw ApkDownloadException("Этой сборки в ленте больше нет, проверь обновления ещё раз")
        return downloader.download(freshUrl, fresh.build, fresh.manifest.size, onProgress)
    }

    fun cancel() {
        job?.cancel()
        windowBusy = false
        stageFlow.value = InstallStage.Idle
    }

    /** Вернулись из системных настроек: разрешение выдали — «Обновить» снова доступна. */
    fun refreshPermission() {
        if (stageFlow.value == InstallStage.NeedsPermission && system.canInstall()) stageFlow.value = InstallStage.Idle
    }

    /** Ответ установщика ([UpdateInstallReceiver]). Успех стадию не трогает: приложение вот-вот закроется и обновится. */
    fun onOutcome(outcome: InstallOutcome) {
        when (outcome) {
            InstallOutcome.PendingUserAction -> stageFlow.value = InstallStage.Confirming
            InstallOutcome.Success -> windowBusy = false
            is InstallOutcome.Failure -> {
                windowBusy = false
                stageFlow.value = InstallStage.Failed(outcome.reason)
            }
        }
    }

    /**
     * Установщик просит подтверждение; [confirmationPlan] решает, открывать окно сейчас ([InstallStage.Confirming],
     * окно считается открытым) или ждать возвращения в приложение ([InstallStage.AwaitingUser]).
     * Возвращает `true`, только если приёмник должен открыть окно прямо сейчас; первое окно ещё в работе
     * (повторный ответ установщика) или окно ждёт пользователя — `false`: второе окно той же сессии не открывается.
     */
    fun onConfirmationNeeded(window: ConfirmWindow, appVisible: Boolean, sdk: Int): Boolean {
        if (isHandedOver) return false
        return when (confirmationPlan(appVisible, sdk)) {
            ConfirmationPlan.OpenNow -> {
                windowBusy = true
                stageFlow.value = InstallStage.Confirming
                true
            }
            ConfirmationPlan.WaitForReturn -> {
                stageFlow.value = InstallStage.AwaitingUser(window)
                false
            }
        }
    }

    /** Окно, которое ждёт пользователя; забрали — стадия снова `Confirming`, чтобы не открыть его второй раз. */
    fun takeConfirmation(): ConfirmWindow? {
        val waiting = stageFlow.value as? InstallStage.AwaitingUser ?: return null
        windowBusy = true
        stageFlow.value = InstallStage.Confirming
        return waiting.window
    }

    fun reset() {
        if (isRunning) return
        windowBusy = false
        stageFlow.value = InstallStage.Idle
    }

    private companion object {
        const val HANDOVER_FAILED = "Не удалось передать сборку установщику"
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
    }
}
