package com.folzy.sonar.core.lyrics

import android.content.SharedPreferences
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.providers.Journal
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Сборка `LyricsStore` для приложения: сеть — общие `Http.client` и `ApiClient`, кэш — `cacheDir/lyrics`, сдвиги — `SharedPreferences`;
 * `pinnedDir` — тексты скачанных треков (`filesDir/Downloads/lyrics`). */
object LyricsStoreFactory {
    fun create(
        cacheDir: File,
        prefs: SharedPreferences,
        api: ApiClient,
        signedIn: () -> Boolean,
        isLiked: (String) -> Boolean,
        journal: Journal = Journal.None,
        pinnedDir: File? = null,
        accountID: () -> String? = { null },
        editionsDir: File = File(cacheDir, "lyric-editions"),
    ): LyricsStore {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = HttpLyricsTransport()
        val rules = LyricsRules(journal = journal)
        val link = ApiLyricsServerLink(api, signedIn) { OfflineFlag.isOn }
        val provider = ServerFirstLyrics(LyricsFinder(transport, rules, journal), link, rules, scope)
        val offsets = LyricsOffsets(LyricsOffsets.load(prefs.getString(LyricsOffsets.PREFS_KEY, null))) { saved ->
            prefs.edit().putString(LyricsOffsets.PREFS_KEY, LyricsOffsets.save(saved)).apply()
        }
        return LyricsStore(provider, LyricsCache(cacheDir), offsets, scope, isLiked, journal = journal,
            editions = LyricEditions(editionsDir, api::currentBase, Lrclib(transport)),
            pinned = pinnedDir?.let(::LyricsCache), accountID = accountID,
            displayRules = {
                if (!OfflineFlag.isOn) rules.refreshIfDue(transport)
                rules.current
            },
            readDrift = { key ->
                prefs.getString(key, null)?.let {
                    runCatching { SonarJson.decodeFromString(LyricsDrift.serializer(), it) }.getOrNull()
                }
            },
            writeDrift = { key, drift ->
                prefs.edit().putString(key, drift?.let { SonarJson.encodeToString(LyricsDrift.serializer(), it) }).apply()
            })
    }
}
