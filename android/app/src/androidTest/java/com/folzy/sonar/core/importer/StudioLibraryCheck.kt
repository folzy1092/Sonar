package com.folzy.sonar.core.importer

import android.app.Activity
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.library.BatchAccess
import com.folzy.sonar.core.library.BatchStatus
import com.folzy.sonar.core.library.Editions
import com.folzy.sonar.core.library.LibraryAction
import com.folzy.sonar.core.library.LibraryBatch
import com.folzy.sonar.core.library.PlaylistCompare
import com.folzy.sonar.core.library.PlaylistCompare.Group
import com.folzy.sonar.core.library.RemovedTracks
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.VersionReview
import com.folzy.sonar.features.home.HomeLayout
import com.folzy.sonar.features.home.HomeSection
import com.folzy.sonar.features.home.KeepHomeReading
import com.folzy.sonar.playback.Recording
import com.folzy.sonar.playback.TrackBookmarks
import com.folzy.sonar.playback.bookmarkWork
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Синтетические строки, отдельный каталог данных и заданные ответы поставщиков без выхода в сеть. */
internal suspend fun checkStudioLibrary(directory: File): String {
    val root = Files.createTempDirectory(directory.toPath(), "library-").toFile()
    val original = Track("sc:411", "River", "Studio", durationMs = 90_000)
    val other = original.copy(ref = "ym:412", title = "River (Live)")
    val gone = original.copy(ref = "sc:413", title = "Up", available = false)
    try {
        val left = listOf(original, original.copy(), gone)
        val right = listOf(original, other)
        val access = object : BatchAccess {
            var pin: ServiceID? = null
            var local = false
            var fail = true
            val tags = mutableMapOf<String, List<String>>()
            override fun tags(ref: String) = tags[ref].orEmpty()
            override fun source(ref: String) = pin
            override suspend fun choices(track: Track) = listOf(ServiceID.Sc, ServiceID.Ym)
            override fun saved(ref: String) = local
            override fun broken(ref: String) = ref == gone.ref
            override fun setTags(ref: String, tags: List<String>): Boolean {
                if (fail && ref == gone.ref) return false
                this.tags[ref] = tags
                return true
            }
            override fun setSource(ref: String, source: ServiceID?): Boolean { pin = source; return true }
            override fun setLocal(track: Track, save: Boolean): BatchStatus { local = save; return BatchStatus.Done }
        }
        val batch = LibraryBatch.rows(left)
        check(batch.size == 2 && batch.first().count == 2)
        suspend fun commit(i: Int, action: LibraryAction): BatchStatus {
            val row = LibraryBatch.preview(access, batch[i], action)
            return LibraryBatch.apply(access, row, action) { true }
        }
        val tag = LibraryAction.Tag("run", true)
        val statuses = batch.indices.map { commit(it, tag) }
        check(statuses == listOf(BatchStatus.Done, BatchStatus.Failed))
        access.fail = false
        check(batch.indices.filter { statuses[it].retry }.map { commit(it, tag) } == listOf(BatchStatus.Done))
        check(access.tags.size == 2)
        check(commit(0, LibraryAction.Local(true)) == BatchStatus.Done && access.local)
        check(commit(1, LibraryAction.Repair) == BatchStatus.Done && access.pin == ServiceID.Ym)
        check(RemovedTracks.isRemoved(gone.ref, ServiceError.http("SoundCloud", 404)))
        check(!RemovedTracks.isRemoved(gone.ref, ServiceError.http("SoundCloud", 429)))
        check(!RemovedTracks.isRemoved(gone.ref, Exception("offline")))
        check(Editions.groups(left + right, emptySet()).groups.single().items == right)
        check(Editions.groups(left + right, setOf(Editions.pair(original.ref, other.ref))).separated.size == 1)

        fun lists() = PlaylistStore(File(root, "test-lists.json"), writer = Executor { it.run() })
        val store = lists()
        val a = checkNotNull(store.createSetCopy("A", left))
        val b = checkNotNull(store.createSetCopy("B", right))
        fun compare(repeat: Boolean) = PlaylistCompare(
            PlaylistCompare.Input("A", left, false), PlaylistCompare.Input("B", right, false), repeat)
        check(compare(false)[Group.Common] == listOf(original))
        check(compare(false)[Group.Second] == listOf(other))
        val c = checkNotNull(store.createSetCopy("C", compare(true)[Group.Both]))
        check(lists().playlist(c)?.tracks == left + right)
        check(store.saveVersion(checkNotNull(store.playlist(a))))
        val version = store.versions(a).first()
        store.removeAt(listOf(PlaylistSpot(0, original)), a)
        val review = checkNotNull(store.reviewVersion(a, version))
        val rows = review.rows()
        check(rows[0].change == VersionReview.Change.Added && rows[1].from == 0 && !rows.last().track.available)
        check(store.restoreVersion(review))
        check(lists().playlist(a)?.tracks == left && lists().playlist(b)?.tracks == right)
        val marks = TrackBookmarks(root, "demo", "one")
        val mark = marks.add(emptyList(), Recording(original.ref, 90_000),
            bookmarkWork(original.title, original.artist), 14_789, "Река") { true }
        check(TrackBookmarks(root, "demo", "one").read() == mark && TrackBookmarks(root, "demo", null).read().isEmpty())
        return "N04 retry=1/2, N05 split, N06 list=5 rows, N07 restored duplicate+unavailable, N08 404/429/offline, I08 reopened"
    } finally {
        root.deleteRecursively()
    }
}

/** Реальная LazyColumn с динамическими высотами и теми же ключами секций. */
internal suspend fun checkHomeReading(activity: Activity): String = withContext(Dispatchers.Main) {
    val state = LazyListState()
    val layout = mutableStateOf(HomeLayout())
    val short = mutableStateOf(false)
    val view = ComposeView(activity)
    val base = layout.value.visible(false)
    val anchor = base[2]
    val following = base[3]
    view.setContent {
        val visible = layout.value.visible(false).map { it.name }
        KeepHomeReading(state, visible, true)
        LazyColumn(state = state, modifier = Modifier.height(224.dp)) {
            items(visible, key = { it }) { key ->
                val shrink = key == anchor.name && short.value
                Box(Modifier.height(if (shrink) 45.dp else 106.dp))
            }
        }
    }
    activity.addContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    suspend fun waitFor(section: HomeSection, offset: Int) {
        withTimeout(4_000) {
            delay(250)
            while (state.layoutInfo.visibleItemsInfo.none { it.key == section.name && it.offset == -offset }) delay(25)
        }
    }
    try {
        waitFor(base.first(), 0)
        state.requestScrollToItem(2, 31)
        waitFor(anchor, 31)
        short.value = true
        waitFor(anchor, 31)
        layout.value = layout.value.copy(hidden = setOf(base[0]))
        waitFor(anchor, 31)
        layout.value = layout.value.copy(hidden = setOf(base[0], anchor))
        waitFor(following, 0)
        layout.value = HomeLayout.read("")
        waitFor(following, 0)
        "K01 Compose key=${anchor.name}, offset=31, height, hide above, hide current -> ${following.name}, reset"
    } finally {
        (view.parent as? ViewGroup)?.removeView(view)
        view.disposeComposition()
    }
}
