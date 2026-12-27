package com.folzy.sonar.features.friends

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.CoverLoader
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private fun https(raw: String?): String? = raw?.takeIf { it.length <= 2048 }?.let {
    runCatching { URI(it) }.getOrNull()?.takeIf { u ->
        u.scheme == "https" && !u.host.isNullOrEmpty() && u.userInfo == null
    }?.toString()
}

/** URL selection for both shelves. A selected URL only becomes a rendered image after Coil success. */
internal data class FriendPortraitCandidate(val url: String, val portrait: Boolean)

internal fun friendPortraitCandidate(artist: FriendProfile.TopArtist, header: String?, failed: Set<String>): FriendPortraitCandidate? {
    val confirmed = artist.verifiedRef != null
    val known = if (confirmed) https(artist.avatarUrl) else null
    val fresh = if (confirmed) https(header) else null
    return listOfNotNull(known?.let { FriendPortraitCandidate(it, true) },
        fresh?.let { FriendPortraitCandidate(it, true) },
        https(artist.coverUrl)?.let { FriendPortraitCandidate(it, false) }).firstOrNull { it.url !in failed }
}

/** At most one fallback metadata call at once. Queued duplicate IDs share a positive or short negative entry. */
private object PortraitHeaders {
    private val gate = Mutex()
    private data class Entry(val url: String?, val expires: Long)
    private val cache = LinkedHashMap<Pair<Long,String>,Entry>()

    suspend fun lookup(owner: Long, ref: String): String? = gate.withLock {
        if (owner != SonarApp.account.ownerGeneration.value.toLong()) return@withLock null
        val key = owner to ref
        val now = SystemClock.elapsedRealtime()
        cache[key]?.takeIf { it.expires > now }?.let { return@withLock it.url }
        if (OfflineFlag.isOn) return@withLock null
        val url = try { https(SonarApp.music.profileArtistHeader(ref)) }
                  catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { null }
        if (OfflineFlag.isOn || owner != SonarApp.account.ownerGeneration.value.toLong()) return@withLock null
        if (cache.size >= 64) cache.remove(cache.keys.first())
        cache[key] = Entry(url, SystemClock.elapsedRealtime() + if (url == null) 60_000L else 3_600_000L)
        url
    }
}

@Composable
internal fun FriendArtistPortrait(artist: FriendProfile.TopArtist, size: Dp) {
    val context = LocalContext.current
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    key(owner, artist, offline) {
        val known = artist.verifiedRef?.let { https(artist.avatarUrl) }
        var header by remember { mutableStateOf<String?>(null) }
        var failed by remember { mutableStateOf(emptySet<String>()) }
        val ref = artist.verifiedRef
        val needHeader = ref != null && (known == null || known in failed)
        LaunchedEffect(needHeader) {
            if (needHeader && ref != null) header = PortraitHeaders.lookup(owner.toLong(), ref)
        }
        val url = friendPortraitCandidate(artist, header, failed)?.url
        Box(Modifier.size(size).clip(CircleShape)) {
            CoverImage(null, size, size / 2)
            if (url != null) key(url) {
                val request = remember {
                    ImageRequest.Builder(context).data(url)
                        .networkCachePolicy(if (offline) CachePolicy.DISABLED else CachePolicy.ENABLED).build()
                }
                AsyncImage(model = request, imageLoader = CoverLoader.get(context), contentDescription = null,
                    contentScale = ContentScale.Crop, modifier = Modifier.size(size),
                    onError = { failed = failed + url })
            }
        }
    }
}
