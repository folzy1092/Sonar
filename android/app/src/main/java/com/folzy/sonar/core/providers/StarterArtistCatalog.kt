package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.*
import kotlinx.coroutines.CancellationException

data class StarterCandidate(val ref: String, val name: String, val avatar: String? = null, val example: String? = null)

/** Keep the first occurrence on ties. Different artists with identical display names remain distinct. */
internal fun starterRank(source: String, tracks: List<Track>, limit: Int = 8): List<StarterCandidate> {
    val artists = LinkedHashMap<String, StarterCandidate>()
    val counts = HashMap<String, Int>()
    tracks.forEach { track ->
        track.artists.distinctBy { it.ref }.filter { it.ref.startsWith("${source}a:") && it.ref.substringAfter(':').let { id ->
            id.isNotBlank() && id != "0"
        } && it.name.isNotBlank() }.forEach { artist ->
            artists.putIfAbsent(artist.ref, StarterCandidate(artist.ref, artist.name, artist.avatarUrl, track.title))
            counts[artist.ref] = (counts[artist.ref] ?: 0) + 1
        }
    }
    return artists.values.sortedByDescending { counts[it.ref] ?: 0 }.take(limit)
}

internal fun isAttributedUploader(name: String, credit: String?, title: String): Boolean {
    if (name.isBlank()) return false
    if (!credit.isNullOrBlank()) return credit.trim().equals(name.trim(), ignoreCase = true)
    val lead = listOf(" — ", " – ", " - ").firstOrNull { it in title }?.let { title.substringBefore(it).trim() }
    return lead == null || lead.equals(name.trim(), ignoreCase = true)
}

suspend fun MusicCore.starterLikes(source: ServiceID): List<StarterCandidate> {
    val limit = 30
    val tracks: List<Track> = when (source) {
        ServiceID.Sc -> {
            val user = storedSoundCloud()?.takeIf { !it.creds.oauthToken.isNullOrBlank() }?.account?.uid ?: return emptyList()
            withSoundCloud { it.firstLikedTracks(user, limit) }.mapNotNull { raw ->
                val t = SoundCloud.parseTrack(raw) ?: return@mapNotNull null
                t.takeIf { isAttributedUploader(it.artist, raw["publisher_metadata"]["artist"].string, it.title) }
            }
        }
        ServiceID.Ym -> {
            val account = storedYandex() ?: return emptyList()
            val uid = account.account.uid ?: return emptyList()
            withYandex(account) { it.likes(uid, limit) }
        }
        ServiceID.Yt -> clients.youtube(storedYouTube()?.creds ?: return emptyList()).playlist(YouTube.LIKES_ID, limit).tracks
        ServiceID.Sp -> spotify.playlist(SpotifyCore.LIKES_ID, limit).tracks
        else -> emptyList()
    }
    return starterRank(source.raw, tracks)
}

suspend fun MusicCore.starterSearch(source: ServiceID, query: String): List<StarterCandidate> {
    val service = Service.fromId(source)
    val ymGeneration = if (source == ServiceID.Ym) { ready(); currentYandexGeneration() } else null
    val named = try {
        when {
            source == ServiceID.Sp -> spotify.searchMore(query, 12).artists
            source == ServiceID.Ym -> withYandex(generation = ymGeneration) { it.searchMore(query, 12).artists }
            service != null -> searchMore(query, service, 12).artists
            else -> emptyList()
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        emptyList()
    }
    val tracks = when {
        source == ServiceID.Sc -> try {
            withSoundCloud { it.search(query, 10) }.mapNotNull { hit ->
                hit.track.takeIf { isAttributedUploader(it.artist, hit.json["publisher_metadata"]["artist"].string, it.title) }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { if (named.isEmpty()) throw e else emptyList() }
        source == ServiceID.Sp -> try { spotify.search(query, 10) } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (named.isEmpty()) throw e else emptyList() }
        source == ServiceID.Ym -> try { withYandex(generation = ymGeneration) { it.search(query, 10) } }
            catch (e: CancellationException) { throw e } catch (e: Exception) { if (named.isEmpty()) throw e else emptyList() }
        service != null -> try { search(query, service, 10) } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (named.isEmpty()) throw e else emptyList() }
        else -> emptyList()
    }
    val examples = starterRank(source.raw, tracks, 30)
    return withYandexGeneration(ymGeneration) { (named.filter { it.ref.startsWith("${source.raw}a:") && it.ref.substringAfter(':') !in listOf("", "0") && it.name.isNotBlank() }
        .map { artist -> StarterCandidate(artist.ref, artist.name, artist.avatarUrl, examples.find { it.ref == artist.ref }?.example) } +
        examples).distinctBy { it.ref }.take(12) }
}
