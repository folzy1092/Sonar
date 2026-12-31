package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.CatalogBrand
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Read a user-selected Apple Music/iTunes playlist locally. Never resolve a path/URL from it. */
internal object ApplePlaylistFile {
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_ROWS = 2000
    const val MARKER = "local-import:apple-xml"
    fun isFileSource(source: String?) = source != null &&
        listOf("$MARKER:", "local-import:vk-json:", "local-import:deezer-json:").any { source.startsWith(it) }
    const val INVALID = "Выбери XML с плейлистом из Apple Music или iTunes."
    const val LIMIT = "Предел файла: 2 МБ и 2000 треков."
    private val id = Regex("[1-9][0-9]{0,18}")
    private val persistent = Regex("[A-Fa-f0-9]{16}")
    private val prolog = Regex("""\A\s*(?:<\?xml\s+[^?]{1,160}\?>\s*)?<!DOCTYPE plist PUBLIC "-//Apple(?: Computer)?//DTD PLIST 1.0//EN" "https?://www\.apple\.com/DTDs/PropertyList-1\.0\.dtd">""")

    fun read(input: InputStream): List<ImportSource> {
        val bytes = ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (true) {
            val n = input.read(block)
            if (n < 0) break
            if (n == 0) throw ServiceError(INVALID)
            if (n > MAX_BYTES - bytes.size()) throw ServiceError(LIMIT)
            bytes.write(block, 0, n)
        }
        try {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString().removePrefix("\uFEFF")
            if (text.trimStart().startsWith("{")) return listOf(readCatalogJson(text))
            // Typical Apple exports use a modern or legacy fixed public declaration. Neither is passed to the XML parser.
            val xml = prolog.replaceFirst(text, "").trimStart()
            if ("<!" in xml) throw ServiceError(INVALID) // no DTDs, entity definitions or internal subsets
            val h = Plist()
            val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }.newSAXParser().xmlReader
            reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("external") }
            reader.contentHandler = h
            reader.errorHandler = h
            reader.parse(InputSource(StringReader(xml)))
            return h.result()
        } catch (e: ServiceError) { throw e }
        catch (e: SAXException) { throw ServiceError(if (e.message == LIMIT) LIMIT else INVALID) }
        catch (_: Exception) { throw ServiceError(INVALID) }
    }

    @Serializable
    private data class CatalogList(val provider: String, val title: String, val tracks: List<CatalogRow>)

    @Serializable
    private data class CatalogRow(val id: String, val title: String, val artist: String, val duration_ms: Int? = null)

    private fun readCatalogJson(text: String): ImportSource {
        val invalid = ServiceError("Не удалось прочитать JSON плейлиста.")
        val list = try { Json { ignoreUnknownKeys = true }.decodeFromString<CatalogList>(text) }
            catch (_: IllegalArgumentException) { throw invalid }
        fun clean(value: String): String {
            if (value.length > 300 || value.isBlank() || value.any { it.code < 32 || it.code == 127 }) throw invalid
            return value.trim()
        }
        val (brand, idPattern) = when (list.provider) {
            "vk" -> CatalogBrand.VK to Regex("-?[1-9][0-9]{0,18}_[1-9][0-9]{0,18}")
            "deezer" -> CatalogBrand.Deezer to Regex("[1-9][0-9]{0,18}")
            else -> throw invalid
        }
        if (list.tracks.isEmpty()) throw invalid
        if (list.tracks.size > MAX_ROWS) throw ServiceError(LIMIT)
        val title = clean(list.title)
        val tracks = list.tracks.map { row ->
            val duration = row.duration_ms ?: 0
            if (!idPattern.matches(row.id) || duration !in 0..86_400_000) throw invalid
            Track(ref = "catalog:${list.provider}-file:${row.id}", title = clean(row.title), artist = clean(row.artist),
                durationMs = duration, available = false)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(value: String) { digest.update(value.toByteArray()); digest.update(0.toByte()) }
        field(title)
        for (row in tracks) {
            field(row.ref); field(row.title); field(row.artist); field(row.durationMs.toString())
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        return ImportSource(ImportHead(null, false, title, "", null, tracks.size, "local-import:${list.provider}-json:$hash", brand, true), tracks)
    }

    private enum class Role { ROOT, MAIN, TRACKS, TRACK, LISTS, LIST, ITEMS, ITEM, KEY, VALUE, SKIP }
    private data class Frame(val tag: String, val role: Role, val field: String = "",
        var key: String? = null, val fields: MutableMap<String,String> = mutableMapOf(), val text: StringBuilder = StringBuilder())

    private class Plist : DefaultHandler() {
        private val stack = ArrayDeque<Frame>()
        private val tracks = HashMap<String, Track?>()
        private val order = ArrayList<String?>()
        private val collections = mutableListOf<Pair<String,List<String?>>>()
        private var rowsSeen = 0
        private var lists = 0
        private var nodes = 0
        private var sawItems = false
        private var sawTracks = false
        private var sawLists = false
        private var root = false

        private fun invalid(): Nothing = throw ServiceError(INVALID)
        override fun startElement(uri: String?, local: String?, tag: String, attr: Attributes?) {
            if (++nodes > 150000 || stack.size >= 24) throw SAXException(LIMIT)
            val p = stack.lastOrNull()
            var field = ""
            val role = when {
                p == null -> { if (root || tag != "plist") invalid(); root = true; Role.ROOT }
                p.role == Role.SKIP -> Role.SKIP
                p.role == Role.ROOT -> { if (tag != "dict" || p.key != null) invalid(); p.key = "main"; Role.MAIN }
                p.role == Role.ITEMS -> { if (tag != "dict") invalid(); Role.ITEM }
                p.role == Role.LISTS -> {
                    if (tag != "dict") invalid()
                    if (++lists > 100) throw SAXException(LIMIT)
                    sawItems = false
                    order.clear()
                    Role.LIST
                }
                p.role == Role.KEY || p.role == Role.VALUE -> invalid()
                tag == "key" -> { if (p.key != null) invalid(); Role.KEY }
                else -> {
                    field = p.key ?: invalid(); p.key = null
                    when (p.role) {
                        Role.MAIN -> when (field) {
                            "Tracks" -> { if (sawTracks || tag != "dict") invalid(); sawTracks = true; Role.TRACKS }
                            "Playlists" -> { if (sawLists || tag != "array") invalid(); sawLists = true; Role.LISTS }
                            else -> Role.SKIP
                        }
                        Role.TRACKS -> { if (!id.matches(field) || field in tracks || tag != "dict") invalid(); Role.TRACK }
                        Role.TRACK -> when {
                            field in setOf("Name", "Artist", "Persistent ID") && tag == "string" -> Role.VALUE
                            field == "Total Time" && tag == "integer" -> Role.VALUE
                            else -> Role.SKIP // Location, filenames, account fields and artwork never captured
                        }
                        Role.LIST -> when (field) {
                            "Name" -> if (tag == "string") Role.VALUE else invalid()
                            "Master" -> if (tag == "true" || tag == "false") Role.VALUE else invalid()
                            "Playlist Items" -> { if (sawItems || tag != "array") invalid(); sawItems = true; Role.ITEMS }
                            else -> Role.SKIP
                        }
                        Role.ITEM -> if (field == "Track ID" && tag == "integer") Role.VALUE else Role.SKIP
                    }
                }
            }
            stack.addLast(Frame(tag, role, field))
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            val top = stack.lastOrNull() ?: return
            if (top.role != Role.KEY && top.role != Role.VALUE) return
            if (top.text.length + length > 1024) invalid()
            top.text.append(ch, start, length)
        }

        override fun endElement(uri: String?, local: String?, tag: String) {
            val f = stack.removeLast()
            if (tag != f.tag || (f.role != Role.ROOT && f.key != null)) invalid()
            val p = stack.lastOrNull()
            when (f.role) {
                Role.KEY -> p!!.key = f.text.toString()
                Role.VALUE -> { if (p!!.fields.put(f.field, if (f.field == "Master") f.tag else f.text.toString().trim()) != null) invalid() }
                Role.TRACK -> {
                    if (tracks.size >= MAX_ROWS) throw SAXException(LIMIT)
                    val name = f.fields["Name"].orEmpty()
                    val artist = f.fields["Artist"].orEmpty()
                    val stable = f.fields["Persistent ID"]?.takeIf { persistent.matches(it) }?.uppercase() ?: f.field
                    val duration = f.fields["Total Time"]?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
                    tracks[f.field] = if (name.isBlank() || artist.isBlank()) null else
                        Track(ref = "catalog:apple-file:$stable", title = name, artist = artist, durationMs = duration, available = false)
                }
                Role.ITEM -> {
                    if (order.size >= MAX_ROWS) throw SAXException(LIMIT)
                    order += f.fields["Track ID"]?.takeIf { id.matches(it) }
                }
                Role.LIST -> if (f.fields["Master"] != "true" && sawItems && order.isNotEmpty()) {
                    val title = f.fields["Name"].orEmpty().ifBlank { invalid() }
                    if (order.size > MAX_ROWS - rowsSeen) throw SAXException(LIMIT)
                    rowsSeen += order.size
                    collections += title to order.toList()
                }
                else -> Unit
            }
        }

        fun result(): List<ImportSource> {
            if (!root || stack.isNotEmpty() || !sawTracks || collections.isEmpty()) invalid()
            return collections.map { (title, items) -> buildSource(title, items) }
        }

        private fun buildSource(title: String, order: List<String?>): ImportSource {
            val rows = order.mapNotNull { tracks[it] }
            val digest = MessageDigest.getInstance("SHA-256")
            fun value(s: String) { digest.update(s.toByteArray()); digest.update(0.toByte()) }
            value(title)
            for (index in order) {
                val row = tracks[index]
                value(row?.ref.orEmpty()); value(row?.title.orEmpty()); value(row?.artist.orEmpty()); value(row?.durationMs.toString())
            }
            val key = digest.digest().joinToString("") { "%02x".format(it) }
            return ImportSource(ImportHead(null, false, title, "", null, order.size, "$MARKER:$key",
                CatalogBrand.Apple, rows.size == order.size), rows)
        }
    }
}
