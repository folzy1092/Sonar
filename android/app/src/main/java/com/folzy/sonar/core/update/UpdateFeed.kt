package com.folzy.sonar.core.update

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.array
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.core.i18n.t
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Лента обновлений Android — разбор ответов сервера и правила «новее / обязательное / разделы».
// Зеркало: ios/Sonar/Update/UpdateManifest.swift, UpdateChecker.swift — менять в обоих местах (на ПК — `update-core.ts`,
// `windows/src/lib/beta.ts`). Подпись IPA, сертификаты и InstallServer — только iPhone; здесь APK и системный установщик.
//
// `GET <сервер>/api/updates/android/<канал>.json` (docs/API.md §8):
// {"enabled": true, "build": 1234, "version": "0.1.0", "minimum_build": 0, "title": "…", "notes": "…",
//  "apk_url": "https://…/Sonar.apk?…", "size": 12345678 (может не быть), "url": "https://try-sonar.ru/#download",
//  "sections": {"added": […], "changed": […], "fixed": […]} (может не быть)}
// `GET …/api/updates/android/history?since=<build>&channel=<канал>` → {"items": [{"version", "build", "published_at",
//  "notes", "sections"?}]}.
// Только Kotlin / kotlinx без Android — проверяется юнит-тестами на JVM.

/** Каналы: правило как у iPhone (`UpdateFeed` в UpdateManifest.swift) и ПК (`beta.ts`) — менять во всех местах. */
object UpdateChannels {
    /** От старшего к младшему. */
    val order = listOf("dev", "beta", "release")

    const val RELEASE = "release"

    /** Каналы аккаунта (`build_channels`), без повторов и мусора; нет поля, пусто — только релиз. */
    fun allowed(raw: List<String>?): List<String> {
        val known = order.filter { raw?.contains(it) ?: false }
        return known.ifEmpty { listOf(RELEASE) }
    }

    /**
     * Канал запроса: выбранный в настройках (`stable` → release, `beta`, `dev`, другое → release), но не выше доступного —
     * как делает сервер: dev без права становится beta, beta без права — release.
     */
    fun channel(setting: String, allowed: List<String>?): String {
        val wanted = when (setting) {
            "dev" -> "dev"
            "beta" -> "beta"
            else -> RELEASE
        }
        val wantedRank = order.indexOf(wanted)
        return allowed(allowed).firstOrNull { order.indexOf(it) >= wantedRank } ?: RELEASE
    }

    /** Переключатель канала — только тем, у кого есть из чего выбирать. */
    fun showsPicker(allowed: List<String>?): Boolean = allowed(allowed).size > 1

    /** Значение настройки `update.channel` для канала. */
    fun setting(forChannel: String): String = if (forChannel == RELEASE) "stable" else forChannel
}

/** Разделы заметок: сервер присылает их, только если в тексте были заголовки «Добавлено / Изменено / Исправлено». */
data class UpdateSections(val added: List<String>, val changed: List<String>, val fixed: List<String>) {
    val isEmpty: Boolean get() = added.isEmpty() && changed.isEmpty() && fixed.isEmpty()
}

/** Объявленная сборка канала. Выключенная (`enabled = false`) разбирается тоже: «ничего не объявлено». */
data class UpdateManifest(
    val enabled: Boolean,
    val build: Int,
    val version: String?,
    val title: String?,
    val notes: String,
    val pageUrl: String,
    /** https-адрес APK; у выключенной ленты — `null`. */
    val apkUrl: String?,
    val minimumBuild: Int,
    /** Размер APK в байтах, если сервер его знает — по нему сверяется загрузка. */
    val size: Long?,
    val sections: UpdateSections?,
) {
    companion object {
        const val DEFAULT_PAGE_URL = "https://try-sonar.ru/#download"

        /**
         * Включённая лента без `build` или без https-`apk_url` — не лента (`null`: «ответил непонятно»); выключенная без
         * сборки — `enabled = false`. Битый JSON и не объект — `null`.
         */
        fun parse(text: String): UpdateManifest? {
            val root = parseObject(text) ?: return null
            val enabled = root["enabled"].bool ?: true
            val minimum = maxOf(0, root["minimum_build"].int ?: 0)
            val build = root["build"].int ?: 0
            val apk = httpsUrl(root["apk_url"].string)
            if (build <= 0 || apk == null) {
                return if (enabled) null else UpdateManifest(
                    enabled = false, build = 0, version = null, title = null, notes = "", pageUrl = DEFAULT_PAGE_URL,
                    apkUrl = null, minimumBuild = minimum, size = null, sections = null,
                )
            }
            return UpdateManifest(
                enabled = enabled,
                build = build,
                version = nonEmpty(root["version"].string),
                title = nonEmpty(root["title"].string),
                notes = nonEmpty(root["notes"].string).orEmpty(),
                pageUrl = httpsUrl(root["url"].string) ?: DEFAULT_PAGE_URL,
                apkUrl = apk,
                minimumBuild = minimum,
                size = root["size"].long?.takeIf { it > 0 },
                sections = parseSections(root["sections"]),
            )
        }
    }
}

/** Выпуск из истории: пункты по разделам. */
data class UpdateHistoryEntry(
    val build: Int,
    val version: String?,
    /** Когда опубликована, мс Unix. */
    val publishedAt: Long?,
    val added: List<String>,
    val changed: List<String>,
    val fixed: List<String>,
) {
    /** Строки карточки выпуска: «НОВОЕ» и «ИСПРАВЛЕНО» с метками, остальное — просто пункты. */
    val lines: List<UpdateLine>
        get() = added.map { UpdateLine(LineKind.New, it) } + fixed.map { UpdateLine(LineKind.Fixed, it) } +
            changed.map { UpdateLine(LineKind.Plain, it) }

    companion object {
        /** Предел выпусков в «Что нового». */
        const val LIMIT = 20

        /**
         * Ответ истории → выпуски, новые сверху. Нет `sections` — заметки `notes` построчно в «Изменено». Пустые выпуски и
         * записи без `build` пропускаются. Ответ не тот — `null`.
         */
        fun parseHistory(text: String): List<UpdateHistoryEntry>? {
            val root = parseObject(text) ?: return null
            val list = root["items"].array ?: return null
            val entries = list.mapNotNull { entry ->
                if (!entry.isObject) return@mapNotNull null
                val build = entry["build"].int?.takeIf { it > 0 } ?: return@mapNotNull null
                val given = parseSections(entry["sections"])
                val sections = if (given != null && !given.isEmpty) {
                    given
                } else {
                    UpdateSections(emptyList(), noteLines(entry["notes"].string.orEmpty()), emptyList())
                }
                if (sections.isEmpty) return@mapNotNull null
                UpdateHistoryEntry(
                    build = build,
                    version = nonEmpty(entry["version"].string),
                    publishedAt = entry["published_at"].long,
                    added = sections.added,
                    changed = sections.changed,
                    fixed = sections.fixed,
                )
            }
            return entries.sortedByDescending { it.build }
        }

        /** Новее установленной и не новее объявленной, новые сверху, не больше [LIMIT]. */
        fun between(installedBuild: Int, announcedBuild: Int, entries: List<UpdateHistoryEntry>): List<UpdateHistoryEntry> =
            entries.filter { it.build in (installedBuild + 1)..announcedBuild }.sortedByDescending { it.build }.take(LIMIT)
    }
}

/** Объявленная сборка, которую можно поставить. */
data class UpdateRelease(
    val manifest: UpdateManifest,
    /** Установленная сборка ниже `minimum_build`. */
    val isRequired: Boolean,
    /** Выпуски новее установленной и не новее этой, новые сверху. */
    val changes: List<UpdateHistoryEntry> = emptyList(),
) {
    val build: Int get() = manifest.build

    /** «0.1.1 (15)» или «сборка 15». */
    val label: String
        get() = manifest.version?.let { "$it ($build)" } ?: t("сборка {build}", mapOf("build" to "$build"))

    /**
     * «Что нового» с установленной сборки до этой: пункты пропущенных выпусков слиты в Добавлено / Изменено / Исправлено,
     * новые выше, повторы (без учёта регистра и пробелов) — один раз. Записи объявленной сборки в истории ещё нет —
     * вместо неё её `sections` или `notes` из ленты. Ничего нет — пусто, блока на экране нет.
     */
    val whatsNew: List<MergedChanges>
        get() {
            val own = if (changes.any { it.build == build }) null else ownEntry()
            return UpdateWhatsNew.merge(listOfNotNull(own) + changes)
        }

    private fun ownEntry(): UpdateHistoryEntry? {
        val sections = manifest.sections?.takeIf { !it.isEmpty }
            ?: UpdateSections(emptyList(), noteLines(manifest.notes), emptyList())
        if (sections.isEmpty) return null
        return UpdateHistoryEntry(build, manifest.version, null, sections.added, sections.changed, sections.fixed)
    }

    fun withChanges(entries: List<UpdateHistoryEntry>): UpdateRelease = copy(changes = entries)
}

/** Решение «есть ли обновление» — чистые функции. */
object UpdateRules {
    /** Лента включена и её сборка новее установленной. */
    fun isNewer(manifest: UpdateManifest, installedBuild: Int): Boolean = manifest.enabled && manifest.build > installedBuild

    /** Установленная сборка ниже `minimum_build`: обновление обязательное. */
    fun isRequired(manifest: UpdateManifest, installedBuild: Int): Boolean = installedBuild < manifest.minimumBuild

    /** Сборка для установки или `null` — новее нет (или лента выключена). */
    fun release(manifest: UpdateManifest, installedBuild: Int): UpdateRelease? =
        if (isNewer(manifest, installedBuild)) UpdateRelease(manifest, isRequired(manifest, installedBuild)) else null

}

enum class LineKind { New, Fixed, Plain }

data class UpdateLine(val kind: LineKind, val text: String)

/** Раздел «Что нового». */
enum class ChangeKind { Added, Changed, Fixed }

data class MergedChanges(val kind: ChangeKind, val items: List<String>)

object UpdateWhatsNew {
    /** Выпуски от новых к старым → три раздела; пустые не возвращаются. */
    fun merge(entries: List<UpdateHistoryEntry>): List<MergedChanges> {
        fun bucket(pick: (UpdateHistoryEntry) -> List<String>): List<String> {
            val seen = mutableSetOf<String>()
            return entries.flatMap(pick).map { it.trim() }.filter { item ->
                item.isNotEmpty() && seen.add(item.split(Regex("""\s+""")).joinToString(" ").lowercase())
            }
        }
        return listOf(
            MergedChanges(ChangeKind.Added, bucket { it.added }),
            MergedChanges(ChangeKind.Changed, bucket { it.changed }),
            MergedChanges(ChangeKind.Fixed, bucket { it.fixed }),
        ).filter { it.items.isNotEmpty() }
    }
}

/** «4 новые функции · 4 исправления · 3 выпуска» — шапка экрана «Обновление». */
data class UpdateCounts(val added: Int, val fixed: Int, val other: Int, val releases: Int) {
    fun text(): String {
        val parts = buildList {
            if (added > 0) add("$added " + tn(added, "новая функция", "новые функции", "новых функций"))
            if (fixed > 0) add("$fixed " + tn(fixed, "исправление", "исправления", "исправлений"))
            if (other > 0) add("$other " + tn(other, "изменение", "изменения", "изменений"))
            add("$releases " + tn(releases, "выпуск", "выпуска", "выпусков"))
        }
        return parts.joinToString(" · ")
    }

    companion object {
        /** Выпуск с «новым» или «исправлениями» считает их, остальные — «изменения» (как `UpdateCounts` на iPhone). */
        fun of(release: UpdateRelease): UpdateCounts {
            var added = 0
            var fixed = 0
            var other = 0
            for (entry in release.changes) {
                if (entry.added.isEmpty() && entry.fixed.isEmpty()) {
                    other += entry.changed.size
                } else {
                    added += entry.added.size
                    fixed += entry.fixed.size
                }
            }
            return UpdateCounts(added, fixed, other, maxOf(1, release.changes.size))
        }
    }
}

private val BULLET = Regex("""^\s*(?:[-*•]|\d+[.)])\s*""")

/** Заметки сборки (`notes` ответа сервера) → пункты: строки «- …», «• …» или просто строки. */
internal fun noteLines(notes: String): List<String> =
    notes.lines().map { BULLET.replaceFirst(it, "").trim() }.filter { it.isNotEmpty() }

/** Объект как `JsonElement`: ключи читаются расширением `get` (нет ключа — `JsonNull`), а не `Map.get`. */
private fun parseObject(text: String): JsonElement? =
    runCatching { SonarJson.parseToJsonElement(text) }.getOrNull()?.takeIf { it is JsonObject }

private fun parseSections(element: JsonElement): UpdateSections? {
    if (!element.isObject) return null
    return UpdateSections(
        added = strings(element["added"]),
        changed = strings(element["changed"]),
        fixed = strings(element["fixed"]),
    )
}

/** `["…"]` или `[{"text": "…"}]`; пустые и не строки пропускаются. */
private fun strings(element: JsonElement): List<String> = element.array.orEmpty().mapNotNull { item ->
    val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: item["text"].string
    text?.trim()?.takeIf { it.isNotEmpty() }
}

private fun nonEmpty(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

private fun httpsUrl(value: String?): String? =
    value?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) && it.length > "https://".length }
