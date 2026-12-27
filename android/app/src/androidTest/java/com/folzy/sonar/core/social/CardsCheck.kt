package com.folzy.sonar.core.social

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.share.PlaylistLinks
import com.folzy.sonar.core.share.PublicPlaylist
import com.folzy.sonar.core.share.ShareOwner
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.features.friends.eventSection
import com.folzy.sonar.features.friends.SuggestionOverlay
import com.folzy.sonar.features.library.PublicPlaylistSheet
import com.folzy.sonar.features.library.SharedListScreen
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Theme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Входящие и публичный плейлист. Рабочие компоненты, вместо внешнего API и отправки — локальные перехватчики. */
class CardsCheck : Instrumentation() {
    private var mode = ""
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode").orEmpty()
        start()
    }

    override fun onStart() {
        val dir = File(targetContext.cacheDir, "card-check-${System.nanoTime()}").apply { mkdirs() }
        val result = runCatching {
            val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
            runBlocking {
                withTimeout(220_000) {
                    when (mode) {
                        "inbox" -> inbox(activity)
                        "playlist" -> playlist(activity, dir)
                        else -> error("mode")
                    }
                }
            }
        }
        dir.deleteRecursively()
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", result.fold({ "PASS $it" }, { "FAIL ${it.javaClass.simpleName} ${it.stackTrace.firstOrNull()}" }))
        })
    }

    private suspend fun inbox(activity: SonarActivity): String {
        val now = System.currentTimeMillis()
        val question = InboxItem("q", "suggestion", InboxItem.From("tester", "Alex"),
            InboxCard("sc:22", "Gone", "Studio"), createdAt = now, updatedAt = now)
        val reaction = question.copy(id = "r", kind = "reaction", from = InboxItem.From("artist", "Kim"),
            track = InboxCard("sc:44", "Other", "Studio"))
        val read = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val api = object : InboxApi {
            override suspend fun list(since: Long, sinceId: String?) = listOf(question, reaction)
            override suspend fun react(to: String, track: Track, emoji: String) = error("react")
            override suspend fun suggest(to: String, track: Track) = error("suggest")
            override suspend fun answer(id: String, action: InboxAnswer) = error("answer")
            override suspend fun markRead(id: String): InboxItem {
                check(id == question.id && attempts.get() >= 1)
                read.complete(Unit)
                return question.copy(readAt = now + 1, updatedAt = now + 1)
            }
        }
        val inbox = InboxStore(api, { false }, { true }, { "fixture" }, { attempts.incrementAndGet(); null })
        inbox.load()
        runOnMainSync {
            activity.setContent {
                SonarTheme {
                    val scope = rememberCoroutineScope()
                    val events by inbox.items.collectAsState()
                    val busy by inbox.answering.collectAsState()
                    val groups = remember(events) { listOf("reaction", "suggestion").associateWith(inbox::events) }
                    Box(Modifier.fillMaxSize()) {
                        LazyColumn(
                            Modifier.fillMaxSize().background(Theme.background).padding(horizontal = 16.dp, vertical = 56.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            for ((kind, rows) in groups) {
                                eventSection(kind, rows, busy, inbox, { _, action -> scope.launch { action() } }) { item, action ->
                                    inbox.answer(item, action) { _, _ -> error("enqueue") }
                                }
                            }
                        }
                        SuggestionOverlay(true, inbox, Modifier.align(Alignment.BottomCenter).padding(24.dp)) { item, action ->
                            inbox.answer(item, action) { _, _ -> error("enqueue") }
                        }
                    }
                }
            }
        }
        read.await()
        delay(2000)
        check(inbox.missing.value == setOf(question.target))
        check(inbox.events("reaction") == listOf(reaction))
        check(inbox.waiting().single().let { it.readAt != null && it.answer == null })
        return "inbox reads=1 attempts=${attempts.get()} queue=0"
    }

    private suspend fun playlist(activity: SonarActivity, dir: File): String {
        val owner = ShareOwner("https://fixture.invalid", "a", 1L)
        val code = "Aa12345"
        val source = Track("sc:1", "Visible", "Studio", url = "file:///path")
        var list = SonarPlaylist("test", "First title", listOf(source, source.copy(ref = "local:1", title = "Hidden")))
        var state: Map<String, String> = emptyMap()
        val published = CompletableDeferred<Unit>()
        val opened = CompletableDeferred<Unit>()
        val removed = CompletableDeferred<Unit>()
        val hidden = CompletableDeferred<Unit>()
        var snapshot: JsonObject? = null
        val links = PlaylistLinks({ owner }, { list }, { false }, { state }, { _, data -> state = data }) { _, method, path, body ->
            when (path) {
                "share/p/lookup" -> {
                    check(method == "POST" && body?.keys == setOf("source"))
                    buildJsonObject { put("code", code.takeIf { snapshot != null }) }
                }
                "share" -> {
                    val first = snapshot == null
                    check(method == "POST" && body == PublicPlaylist.preview(list, false)?.body(first))
                    check("file:" !in body.toString() && "Hidden" !in body.toString())
                    snapshot = body
                    buildJsonObject { put("code", code) }
                }
                "share/p/$code" -> {
                    check(method == "DELETE" && body == null && opened.isCompleted)
                    removed.complete(Unit)
                    buildJsonObject { put("ok", true) }
                }
                else -> error("request")
            }
        }
        val store = PlaylistStore(File(dir, "lists.json"))
        val generation = SonarApp.account.ownerGeneration.value
        fun show(view: Boolean) {
            runOnMainSync {
                activity.setContent {
                    SonarTheme {
                        var sheet by remember(view) { mutableStateOf(!view) }
                        Box(Modifier.fillMaxSize().background(Theme.background)) {
                            if (view) {
                                val env = PageEnv(PaddingValues(top = 94.dp, bottom = 40.dp), Modifier.fillMaxSize(), true, 0) {}
                                SharedListScreen(code, generation, store, false, remember { flowOf(null) }, env,
                                    onPlay = { _, _, _ -> error("play") }, onOpenPlaylist = { _, _ -> error("open") },
                                    fetch = {
                                        check(it == code && !removed.isCompleted)
                                        opened.complete(Unit)
                                        requireNotNull(snapshot)
                                    },
                                    head = {
                                        check(it == code)
                                        if (removed.isCompleted) {
                                            hidden.complete(Unit)
                                            throw ApiError(410, "revoked", "revoked")
                                        }
                                    },
                                    savedLink = { error("save") },
                                )
                                Text("Owner", Modifier.align(Alignment.TopEnd).padding(top = 36.dp)
                                    .pressable { sheet = true }.padding(16.dp), color = Theme.text)
                            }
                            if (sheet) PublicPlaylistSheet(list, false, { true }, links, "tester", {
                                check(it.action == Intent.ACTION_CHOOSER && snapshot != null)
                                published.complete(Unit)
                            }) { sheet = false }
                        }
                    }
                }
            }
        }
        show(false)
        published.await()
        check(state[list.id] == code)
        list = list.copy(name = "Updated title", tracks = listOf(source.copy(title = "Updated song")))
        links.refresh()
        check(snapshot == PublicPlaylist.preview(list, false)?.body(false))
        show(true)
        removed.await()
        hidden.await()
        delay(3000)
        check(state.isEmpty())
        return "preview publish update revoke 410"
    }
}
