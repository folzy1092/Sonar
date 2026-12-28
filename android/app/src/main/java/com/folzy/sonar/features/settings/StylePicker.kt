package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.*
import kotlinx.serialization.json.*
import kotlin.random.Random

// Как на iPhone, на телефоне применяется поверхность. Библиотека именованных стилей
// остаётся на устройстве, без передачи пользовательских названий в .sonarsettings.
internal object SavedStyles {
    const val KEY = "appearance.custom_styles"
    const val STYLE = "appearance.style"
    val presets = linkedMapOf("classic" to "Классика", "sonar" to "Sonar", "echo" to "Эхо", "signal" to "Сигнал",
        "edge" to "Грань", "tactile" to "Тактиль", "monolith" to "Монолит")
    data class Entry(val id: String, val name: String, val axes: JsonObject) {
        val key get() = "custom:$id"
        val surface get() = MobileLook.allowed(MobileLook.STYLE, (axes["surface"] as? JsonPrimitive)?.content)
    }
    fun surface(id: String) = if (id == "sonar") "monolith" else id
    fun clean(raw: String): String {
        val text = raw.trim()
        return text.take(text.offsetByCodePoints(0, minOf(40, text.codePointCount(0, text.length))))
    }
    fun make(raw: String, fallback: String, axes: JsonObject, list: List<Entry>): Entry {
        val id = generateSequence { Random.nextLong(2176782336L).toString(36).padStart(6, '0') }
            .first { candidate -> list.none { it.id == candidate } }
        return Entry(id, clean(raw).ifBlank { clean(fallback) }, axes)
    }
    fun decode(raw: String): List<Entry> {
        val array = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            val id = text("id") ?: return@mapNotNull null
            val name = text("name") ?: return@mapNotNull null
            Entry(id, clean(name), obj["axes"] as? JsonObject ?: return@mapNotNull null)
        }.distinctBy { it.id }
    }
    fun encode(list: List<Entry>) = buildJsonArray {
        for (entry in list) addJsonObject {
            put("id", entry.id)
            put("name", entry.name)
            put("axes", entry.axes)
        }
    }.toString()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StylePicker(initiallyOpen: Boolean = false) {
    val look = LocalMobileLook.current
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initiallyOpen) }
    var naming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<SavedStyles.Entry?>(null) }
    var own by remember(prefs) { mutableStateOf(SavedStyles.decode(prefs.getString(SavedStyles.KEY, "[]").orEmpty())) }
    var selected by remember(prefs) { mutableStateOf(prefs.getString(SavedStyles.STYLE, null)) }
    val surface = look.text(MobileLook.STYLE)
    val current = own.firstOrNull { it.key == selected && it.surface == surface }
    val preset = selected?.takeIf { it in SavedStyles.presets && SavedStyles.surface(it) == surface } ?: surface
    val active = current?.key ?: if (selected == "custom") "custom" else preset
    val label = current?.name ?: t(SavedStyles.presets[active] ?: "Свой, не сохранён")
    fun choose(key: String, applied: String, list: List<SavedStyles.Entry> = own) {
        val editor = prefs.edit().putString(SavedStyles.STYLE, key)
        if (list != own) editor.putString(SavedStyles.KEY, SavedStyles.encode(list))
        editor.apply()
        own = list
        selected = key
        look.set(MobileLook.STYLE, applied)
    }
    LinkRow(R.drawable.ic_paint_brush, t("Стиль"), label, { open = true })
    if (!open) return
    ModalBottomSheet(onDismissRequest = { open = false }, containerColor = Theme.background) {
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter)) {
            items(SavedStyles.presets.keys.toList(), key = { it }) { id ->
                StyleOption(t(SavedStyles.presets.getValue(id)), active == id,
                    pick = { choose(id, SavedStyles.surface(id)) })
            }
            items(own, key = { it.key }) { item ->
                StyleOption(item.name, active == item.key,
                    pick = { choose(item.key, item.surface) }, remove = { deleting = item })
            }
            item { ActionRow(t("Сохранить как свой стиль"), { name = ""; naming = true }) }
        }
    }
    if (naming) AlertDialog(onDismissRequest = { naming = false }, containerColor = Theme.raised,
        title = { Text(t("Сохранить как свой стиль")) },
        text = { OutlinedTextField(name, { name = it }, label = { Text(t("Название стиля")) }, singleLine = true) },
        confirmButton = { TextButton(onClick = {
            val fallback = t("Мой стиль {n}", mapOf("n" to (own.size + 1).toString()))
            val axes = current?.axes ?: buildJsonObject { put("surface", surface) }
            val entry = SavedStyles.make(name, fallback, axes, own)
            choose(entry.key, surface, own + entry)
            naming = false
        }) { Text(t("Сохранить")) } },
        dismissButton = { TextButton(onClick = { naming = false }) { Text(t("Отмена")) } })
    deleting?.let { entry ->
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = Theme.raised,
            title = { Text(entry.name) },
            confirmButton = { TextButton(onClick = {
                val rest = own - entry
                val editor = prefs.edit().putString(SavedStyles.KEY, SavedStyles.encode(rest))
                if (selected == entry.key) {
                    selected = "custom"
                    editor.putString(SavedStyles.STYLE, "custom")
                }
                editor.apply()
                own = rest
                deleting = null
            }) { Text(t("Удалить"), color = Theme.danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(t("Отмена")) } })
    }
}

@Composable
private fun StyleOption(label: String, active: Boolean, pick: () -> Unit, remove: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).selectable(active, role = Role.RadioButton, onClick = pick)
            .heightIn(min = 64.dp).padding(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = TypeScale.body.style(), color = Theme.text, modifier = Modifier.weight(1f))
            if (active) Icon(painterResource(R.drawable.ic_check), null, tint = Theme.accent)
        }
        if (remove != null) IconButton(onClick = remove) {
            Icon(painterResource(R.drawable.ic_trash), t("Удалить") + " " + label, tint = Theme.textSecondary)
        }
    }
}
