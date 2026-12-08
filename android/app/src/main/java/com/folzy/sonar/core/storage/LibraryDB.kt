package com.folzy.sonar.core.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.model.get
import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

// Зеркало iOS `LibraryDB.swift` / `LibraryStore.swift`; схема — `docs/DB.md` («Медиатека iPhone»). **Менять во всех местах:
// iOS, Android, `docs/DB.md`.** Медиатека на телефоне в SQLite без `user_id` и `rev` (на телефоне один пользователь, ревизии
// ведёт журнал синка). Таблицы — те же имена и столбцы, что у клиента ПК: `likes` (+ `pos` — свой порядок Любимых), `tracks`
// (+ `json` — трек целиком), `track_prefs`, `dislikes`. Пишется снимком в одной транзакции: строк — единицы тысяч.
// Без Room: ему нужен KSP, а схема из четырёх таблиц столько не стоит.

/** Всё, что держит `LibraryStore`, в виде строк базы. Неизменяемый снимок. */
data class Rows(
    /** Любимые в своём порядке: новые сверху. */
    val liked: List<Track> = emptyList(),
    /** ref → когда лайкнут (мс Unix). */
    val likedAt: Map<String, Long> = emptyMap(),
    /** ref → звук трека («Для этого трека») сырой JSON-строкой: модели `TrackSound` на Android пока нет. */
    val sounds: Map<String, String> = emptyMap(),
    /** ref → ключ сервиса «Играть из». */
    val sources: Map<String, String> = emptyMap(),
    /** ref → свои теги настроения (ключи `TrackMoods`). */
    val moods: Map<String, List<String>> = emptyMap(),
    val disliked: List<String> = emptyList(),
)

/** Итог чтения: строки и сколько треков пришлось собрать из столбцов (в `tracks.json` не разобралось). */
data class Loaded(val rows: Rows, val rebuilt: Int = 0)

/** Где лежит медиатека. Реализует `LibraryDB`; тесты подставляют память. */
interface LibraryPersistence {
    /** null — прочитать не вышло: `rows` неполные, принимать их за «библиотека такая» нельзя. */
    fun load(): Loaded?

    /** Заменить всё содержимое снимком. false — транзакция откатилась, на диске прежний снимок. */
    fun save(rows: Rows): Boolean
}

/**
 * Запасной путь, когда базу нельзя писать (`LibraryStore.degraded`): снимок целиком в JSON-файл. Зеркало iOS `library.json` с
 * `degraded: true`: при следующем запуске с живой базой снимок только дописывает новое (`mergeRows`), после чего удаляется.
 */
interface LibraryBackup {
    /** null — файла нет или он не разобрался. */
    fun read(): Rows?

    /** Заменить снимок. false — не записался (файл прежний). */
    fun write(rows: Rows): Boolean

    fun delete()
}

/** Снимок в `filesDir/library.json`. Пишется через временный файл и переименование: оборванная запись прежний не портит. */
class FileLibraryBackup(private val file: File) : LibraryBackup {
    @Serializable
    private data class Snapshot(
        val liked: List<Track> = emptyList(),
        val likedAt: Map<String, Long> = emptyMap(),
        val sounds: Map<String, String> = emptyMap(),
        val sources: Map<String, String> = emptyMap(),
        val moods: Map<String, List<String>> = emptyMap(),
        val disliked: List<String> = emptyList(),
        /** Как на iPhone: снимок написан без базы и может быть неполным — он только дописывает. */
        val degraded: Boolean = true,
    )

    override fun read(): Rows? = try {
        if (!file.isFile) {
            null
        } else {
            val s = SonarJson.decodeFromString(Snapshot.serializer(), file.readText())
            Rows(s.liked, s.likedAt, s.sounds, s.sources, s.moods, s.disliked)
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    override fun write(rows: Rows): Boolean = try {
        val snapshot = Snapshot(rows.liked, rows.likedAt, rows.sounds, rows.sources, rows.moods, rows.disliked)
        val temp = File(file.path + ".tmp")
        temp.writeText(SonarJson.encodeToString(Snapshot.serializer(), snapshot))
        temp.renameTo(file)
    } catch (_: IOException) {
        false
    }

    override fun delete() {
        file.delete()
    }
}

/** Куда писать предупреждения: `Log.w` на устройстве, список в тестах. */
typealias LibraryLog = (String) -> Unit

class LibraryDB private constructor(context: Context, path: String) : SQLiteOpenHelper(context, path, null, SCHEMA_VERSION),
    LibraryPersistence {

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (sql in SCHEMA) db.execSQL(sql)
    }

    // версия 1 получает столбец `moods` (2026-12-03, как на iPhone); на Android версия 1 не выпускалась, но схема одна на всех
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE track_prefs ADD COLUMN moods TEXT")
    }

    // MARK: - Чтение

    override fun load(): Loaded? = try {
        readAll(readableDatabase)
    } catch (_: SQLException) {
        null
    }

    private fun readAll(db: SQLiteDatabase): Loaded {
        val liked = ArrayList<Track>()
        val likedAt = HashMap<String, Long>()
        var rebuilt = 0
        db.rawQuery(
            "SELECT l.ref, l.added_at, t.json, t.title, t.artist, t.duration_ms, t.cover_url " +
                "FROM likes l JOIN tracks t ON t.ref = l.ref ORDER BY l.pos",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val ref = c.getString(0)
                val track = c.text(2)?.let(::decodeTrack)
                if (track != null) {
                    liked += track
                } else {
                    liked += trackFromColumns(c, ref)
                    rebuilt++
                }
                if (!c.isNull(1)) likedAt[ref] = c.getLong(1)
            }
        }
        val sounds = HashMap<String, String>()
        val sources = HashMap<String, String>()
        val moods = HashMap<String, List<String>>()
        db.rawQuery("SELECT ref, sound_json, source, moods FROM track_prefs", null).use { c ->
            while (c.moveToNext()) {
                val ref = c.getString(0)
                c.text(1)?.let { sounds[ref] = it }
                c.text(2)?.let { sources[ref] = it }
                val keys = c.text(3)?.let(::decodeMoods).orEmpty()
                if (keys.isNotEmpty()) moods[ref] = keys
            }
        }
        val disliked = ArrayList<String>()
        db.rawQuery("SELECT ref FROM dislikes ORDER BY ref", null).use { c ->
            while (c.moveToNext()) disliked += c.getString(0)
        }
        return Loaded(Rows(liked, likedAt, sounds, sources, moods, disliked), rebuilt)
    }

    private fun Cursor.text(column: Int): String? = if (isNull(column)) null else getString(column)

    /** Минимальный трек из столбцов `tracks` — когда `json` не разобрать. Остальное — как у трека без подробностей. */
    private fun trackFromColumns(c: Cursor, ref: String): Track =
        Track(ref = ref, title = c.text(3).orEmpty(), artist = c.text(4).orEmpty(), durationMs = c.getInt(5), coverUrl = c.text(6))

    // MARK: - Запись

    override fun save(rows: Rows): Boolean {
        val db = try {
            writableDatabase
        } catch (_: SQLException) {
            return false
        }
        db.beginTransaction()
        return try {
            db.execSQL("DELETE FROM likes")
            db.execSQL("DELETE FROM tracks")
            db.execSQL("DELETE FROM track_prefs")
            db.execSQL("DELETE FROM dislikes")
            writeLiked(db, rows)
            writePrefs(db, rows)
            writeDislikes(db, rows)
            db.setTransactionSuccessful()
            true
        } catch (_: SQLException) {
            false
        } finally {
            db.endTransaction()
        }
    }

    private fun writeLiked(db: SQLiteDatabase, rows: Rows) {
        val seen = HashSet<String>()
        rows.liked.forEachIndexed { pos, track ->
            if (!seen.add(track.ref)) return@forEachIndexed
            val likes = ContentValues().apply {
                put("ref", track.ref)
                rows.likedAt[track.ref]?.let { put("added_at", it) }
                put("pos", pos)
            }
            val tracks = ContentValues().apply {
                put("ref", track.ref)
                put("title", track.title)
                put("artist", track.artist)
                put("duration_ms", track.durationMs)
                track.coverUrl?.let { put("cover_url", it) }
                put("json", SonarJson.encodeToString(Track.serializer(), track))
            }
            db.insertOrThrow("likes", null, likes)
            db.insertOrThrow("tracks", null, tracks)
        }
    }

    private fun writePrefs(db: SQLiteDatabase, rows: Rows) {
        for (ref in (rows.sounds.keys + rows.sources.keys + rows.moods.keys).toSortedSet()) {
            val values = ContentValues().apply {
                put("ref", ref)
                rows.sounds[ref]?.let { json ->
                    soundRate(json)?.let { put("speed", it) }
                    put("sound_json", json)
                }
                rows.sources[ref]?.let { put("source", it) }
                rows.moods[ref]?.takeIf { it.isNotEmpty() }?.let { put("moods", SonarJson.encodeToString(MOODS_SERIALIZER, it)) }
            }
            db.insertOrThrow("track_prefs", null, values)
        }
    }

    private fun writeDislikes(db: SQLiteDatabase, rows: Rows) {
        for (ref in rows.disliked.toSortedSet()) {
            db.insertWithOnConflict("dislikes", null, ContentValues().apply { put("ref", ref) }, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    companion object {
        /** 2 — `track_prefs.moods` (свои теги настроения, 2026-12-03). */
        const val SCHEMA_VERSION = 2
        const val FILE_NAME = "library.sqlite"

        /** Запасной снимок без базы (`FileLibraryBackup`) — то же имя, что у iPhone. */
        const val BACKUP_FILE_NAME = "library.json"

        private val MOODS_SERIALIZER = ListSerializer(String.serializer())

        private val SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS likes (ref TEXT PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'track', added_at INTEGER, " +
                "pos INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS tracks (ref TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, " +
                "duration_ms INTEGER NOT NULL, cover_url TEXT, json TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS track_prefs (ref TEXT PRIMARY KEY, speed REAL, sound_json TEXT, source TEXT, moods TEXT)",
            "CREATE TABLE IF NOT EXISTS dislikes (ref TEXT PRIMARY KEY, added_at INTEGER)",
        )

        /**
         * Открыть `library.sqlite` в `filesDir`. null — базу не открыть (нет места, битый файл): `LibraryStore` тогда пишет запасной
         * снимок (`LibraryBackup`, как iPhone — JSON) и пишет об этом в [log].
         */
        fun open(context: Context, log: LibraryLog = {}): LibraryDB? = try {
            LibraryDB(context, File(context.filesDir, FILE_NAME).path).also { it.writableDatabase }
        } catch (e: SQLException) {
            log("Медиатека: база не открылась (${e.message}) — живём в памяти")
            null
        }

        /** Трек из `tracks.json`; не разобрался — null (трек соберут из столбцов). */
        internal fun decodeTrack(json: String): Track? = try {
            SonarJson.decodeFromString(Track.serializer(), json)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun decodeMoods(json: String): List<String> = try {
            SonarJson.decodeFromString(MOODS_SERIALIZER, json)
        } catch (_: IllegalArgumentException) {
            emptyList()
        }

        /** `track_prefs.speed` для старых клиентов — `rate` из JSON звука; нет поля — null. */
        internal fun soundRate(json: String): Double? = try {
            SonarJson.parseToJsonElement(json)["rate"].number
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
