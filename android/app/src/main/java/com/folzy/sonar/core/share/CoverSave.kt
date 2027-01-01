package com.folzy.sonar.core.share

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.folzy.sonar.core.net.Http
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

// Скачать обложку трека, плейлиста, альбома (`docs/COVER_SAVE.md`) — порт `ios/Sonar/Core/Share/CoverSave.swift`: сначала
// крупная копия, не ответила картинкой — исходная ссылка; сохраняем в галерею, папка «Pictures/Sonar».
// Правила крупной копии ([candidates], [biggest]) — **те же, что на iPhone (`CoverSave.swift`) и на ПК
// (`windows/src/lib/cover-save.ts` `coverCandidates`), менять в обоих местах.**
// Отличия от iPhone: «Фото» с правом «только добавление» на Android нет — картинку кладёт `MediaStore.Images`, на API 29+
// разрешение не нужно, на API 26–28 нужно `WRITE_EXTERNAL_STORAGE` (его спрашивает меню трека); аватары исполнителей —
// позже, вместе со страницей исполнителя.

object CoverSave {
    private const val TAG = "SonarCoverSave"
    private const val HTTPS = "https://"
    private const val MAX_LINKS = 4
    private const val ALBUM_DIR = "Sonar"
    private const val MIN_HEADER = 12

    /** Больше — не обложка. */
    const val MAX_BYTES = 25 * 1024 * 1024

    /** Ссылки по порядку: крупная копия (если сервис её даёт) → исходная. Пусто — картинки нет. */
    fun candidates(url: String?): List<String> {
        val src = url?.trim()?.takeIf { it.startsWith(HTTPS) } ?: return emptyList()
        val big = biggest(src)
        return if (big == null || big == src) listOf(src) else listOf(big, src)
    }

    /** Замена первого совпадения — как `replace` без `/g` на ПК. */
    private fun String.replacingFirst(pattern: String, template: String): String = Regex(pattern).replaceFirst(this, template)

    private fun biggest(url: String): String? = when {
        // SoundCloud: …-t500x500.jpg / -large / -crop → -original (может оказаться png)
        ".sndcdn.com/" in url ->
            url.replacingFirst("""-(?:t\d+x\d+|large|crop|small|badge|tiny|mini|original)(\.\w+)(\?.*)?$""", "-original\$1")
        "avatars.yandex.net/" in url -> url.replacingFirst("""/(?:%%|\d+x\d+)$""", "/1000x1000")
        "googleusercontent.com/" in url || "ggpht.com/" in url ->
            url.replacingFirst("""=w\d+-h\d+""", "=w1200-h1200").replacingFirst("""=s\d+(-|$)""", "=s1200\$1")
        "i.ytimg.com/vi/" in url -> url.replacingFirst("""/(?:default|mqdefault|hqdefault|sddefault)\.jpg""", "/maxresdefault.jpg")
        "i.scdn.co/image/" in url ->
            url.replacingFirst("ab67616d0000(?:4851|1e02)", "ab67616d0000b273")
                .replacingFirst("ab676161(?:0000f178|00005174)", "ab6761610000e5eb")
        else -> null
    }

    /** Вид картинки по первым байтам: JPEG, PNG, WebP, HEIC / AVIF. HTML с ошибкой — null, его не сохраняем. */
    enum class Kind(val mime: String, val extension: String) {
        Jpeg("image/jpeg", "jpg"),
        Png("image/png", "png"),
        Webp("image/webp", "webp"),
        Heif("image/heif", "heic"),
        ;

        companion object {
            private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
            private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            private val RIFF = "RIFF".toByteArray()
            private val WEBP = "WEBP".toByteArray()
            private val FTYP = "ftyp".toByteArray()

            fun of(data: ByteArray): Kind? {
                val head = data.copyOf(minOf(data.size, MIN_HEADER))
                return when {
                    head.startsWith(JPEG, 0) -> Jpeg
                    head.startsWith(PNG, 0) -> Png
                    head.size >= MIN_HEADER && head.startsWith(RIFF, 0) && head.startsWith(WEBP, 8) -> Webp
                    head.size >= MIN_HEADER && head.startsWith(FTYP, 4) -> Heif
                    else -> null
                }
            }

            private fun ByteArray.startsWith(prefix: ByteArray, offset: Int): Boolean =
                size >= offset + prefix.size && prefix.indices.all { this[offset + it] == prefix[it] }
        }
    }

    /** Картинка ли это. */
    fun isImage(data: ByteArray): Boolean = Kind.of(data) != null

    enum class Outcome { Saved, NoPicture, Failed, Denied }

    /** Первая из ссылок, что ответила картинкой. Сеть — через `Http.client` (сторож офлайна). Нет — null. */
    suspend fun download(urls: List<String>): Pair<ByteArray, Kind>? {
        for (link in urls.take(MAX_LINKS)) {
            val data = try {
                Http.data(Http.get(link))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
            val kind = Kind.of(data)
            if (data.size <= MAX_BYTES && kind != null) return data to kind
        }
        return null
    }

    /** Нужно ли спрашивать право на запись: только API 26–28 (с 29-го `MediaStore` пускает без него). */
    fun needsWritePermission(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    /** Скачать и положить в «Pictures/Sonar». Ссылки в журнал не пишем — в них бывают подписи доступа. */
    suspend fun saveToGallery(context: Context, url: String?): Outcome {
        val urls = candidates(url)
        if (urls.isEmpty()) return Outcome.NoPicture
        if (needsWritePermission(context)) return Outcome.Denied
        val (data, kind) = download(urls) ?: run {
            Log.w(TAG, "обложка: ни одна из ${urls.size} ссылок не ответила картинкой")
            return Outcome.Failed
        }
        return withContext(Dispatchers.IO) { if (store(context, data, kind)) Outcome.Saved else Outcome.Failed }
    }

    /** Already-rendered PNG from the lyric card, no HTTP request. Reuse scoped gallery write. */
    internal suspend fun saveGeneratedPng(context: Context, data: ByteArray, valid: () -> Boolean): Outcome {
        if (data.size > MAX_BYTES || Kind.of(data) != Kind.Png) return Outcome.Failed
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || needsWritePermission(context)) return Outcome.Denied
        return withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()[Job]
            val current = { job?.isActive != false && valid() }
            if (store(context, data, Kind.Png, current)) Outcome.Saved else Outcome.Failed
        }
    }

    private fun store(context: Context, data: ByteArray, kind: Kind, current: () -> Boolean = { true }): Boolean {
        val name = "Sonar-${System.currentTimeMillis()}.${kind.extension}"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) storeInMediaStore(context, data, kind, name, current) else storeInFile(context, data, name)
            true
        } catch (e: Exception) {
            Log.w(TAG, "картинку не приняла галерея: ${e.javaClass.simpleName}")
            false
        }
    }

    // API 29+: запись в общую «Pictures/Sonar» через MediaStore без разрешений; пока пишем — IS_PENDING, чтобы галерея не видела огрызок
    private fun storeInMediaStore(context: Context, data: ByteArray, kind: Kind, name: String, current: () -> Boolean) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, kind.mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM_DIR")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        LyricCardWrite.pending(
            current = current,
            create = { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("MediaStore не дал адрес") },
            write = { uri ->
                LyricCardWrite.checkCurrent(current)
                (resolver.openOutputStream(uri) ?: error("нет потока записи")).use {
                    LyricCardWrite.checkCurrent(current)
                    it.write(data)
                }
            },
            publish = { uri ->
                val published = resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                check(published > 0) { "MediaStore не опубликовал картинку" }
            },
            // Only the newly allocated pending URI; never delete existing user documents.
            discard = { uri -> resolver.delete(uri, null, null) },
        )
    }

    // API 26–28: файл в общей папке (нужно WRITE_EXTERNAL_STORAGE) и сообщить галерее
    private fun storeInFile(context: Context, data: ByteArray, name: String) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), ALBUM_DIR)
        check(dir.isDirectory || dir.mkdirs()) { "нет папки ${ALBUM_DIR}" }
        val file = File(dir, name)
        try {
            file.writeBytes(data)
        } catch (e: Exception) {
            // огрызок в галерее не нужен
            file.delete()
            throw e
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
    }
}
