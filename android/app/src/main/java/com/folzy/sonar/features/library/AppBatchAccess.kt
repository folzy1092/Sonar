package com.folzy.sonar.features.library

import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.library.BatchAccess
import com.folzy.sonar.core.library.BatchStatus
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.playSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Короткий захват владельца перед изменением. Поиск совпадения у сервиса идёт вне блокировки. */
internal class AppBatchAccess(private val generation: Long) : BatchAccess {
    private val store = SonarApp.library
    private val downloads = SonarApp.downloads
    override fun tags(ref: String) = store.moods(ref)
    override fun source(ref: String) = store.source(ref)
    override fun broken(ref: String) = ref.startsWith("sc:") && SonarApp.removedTracks.isMarked(ref)
    override fun saved(ref: String) = downloads.isDownloaded(ref)
    override suspend fun choices(track: Track): List<ServiceID> {
        if (OfflineFlag.isOn) return emptyList()
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(12000L) { SonarApp.music.playSources(track) }.orEmpty()
        }
    }
    override fun setTags(ref: String, tags: List<String>) = SonarApp.account.withCurrentOwner(generation) {
        store.rememberMoods(tags, ref)
        store.moods(ref) == tags
    } == true

    override fun setSource(ref: String, source: ServiceID?) = SonarApp.account.withCurrentOwner(generation) {
        store.rememberSource(source, ref)
        store.source(ref) == source
    } == true

    override fun setLocal(track: Track, save: Boolean): BatchStatus {
        val result = SonarApp.account.withCurrentOwner(generation) {
            if (!save) {
                downloads.remove(track.ref)
                if (saved(track.ref)) BatchStatus.Failed else BatchStatus.Done
            } else if (downloads.isQueued(track.ref) || downloads.enqueueReviewed(listOf(track), generation) == 1) {
                BatchStatus.Queued
            } else if (saved(track.ref)) BatchStatus.Done else BatchStatus.Failed
        } ?: return BatchStatus.Changed
        if (result == BatchStatus.Queued) downloads.resume()
        return result
    }
}
