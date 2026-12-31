package com.folzy.sonar.core.providers

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** Collection metadata and external links are deliberately separate from playable ServiceID accounts. */
enum class CatalogBrand(val label: String) { Apple("Apple Music"), Deezer("Deezer"), VK("VK Музыка") }

data class CatalogLink(val brand: CatalogBrand, val kind: String, val url: String) {
    val importable: Boolean get() = when (brand) {
        CatalogBrand.Apple -> kind in setOf("album", "playlist", "song")
        CatalogBrand.Deezer -> kind in setOf("album", "playlist", "track")
        CatalogBrand.VK -> false
    }
    val importSourceUrl: String? get() {
        if (importable) return url
        if (brand != CatalogBrand.Apple || kind != "track") return null
        val song = url.substringAfter("?i=", "")
        val storefront = URI(url).path.split('/').getOrNull(1) ?: return null
        return "https://music.apple.com/$storefront/song/-/$song"
    }

    /** Readable, reusable public import source; different storefronts/collection IDs never collide.
     * Apple localizes the slug. Neither tracking params nor that display label identify the list. */
    val sourceRef: String get() = if (!importable || brand != CatalogBrand.Apple) url else
        url.substringBeforeLast('/').substringBeforeLast('/') + "/-/" + url.substringAfterLast('/')

    companion object {
        private val applePath = Regex("/([A-Za-z]{2})/(album|playlist|song|artist)/([^/]{1,1024})/([a-zA-Z0-9._-]+)/?")
        private val appleAlbum = Regex("[0-9]{1,24}")
        private val appleList = Regex("pl\\.[A-Za-z0-9._-]{1,160}")
        private val deezerPath = Regex("/(?:[a-z]{2}(?:-[a-z]{2})?/)?(track|artist|album|playlist)/([1-9][0-9]{0,18})/?", RegexOption.IGNORE_CASE)
        private const val PAIR = "(-?[1-9][0-9]{0,18})_([1-9][0-9]{0,18})"
        private val vkPath = Regex("/(audio|music/(?:track|playlist|album)/)$PAIR/?")
        private val vkOverlayPath = Regex("/(?:music|(?:id|club|public|audios)-?[1-9][0-9]{0,18})?/?")
        private val vkOverlay = Regex("z=audio_playlist$PAIR")

        private val hosts = setOf("music.apple.com", "www.deezer.com", "deezer.com", "vk.com", "m.vk.com", "www.vk.com")
        /** Prevent even an unsupported/private catalog link from becoming a cross-provider search query. */
        fun onCatalogHost(input: String): Boolean {
            val authority = input.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            // Even a pasted link with whitespace around its authority must not reach history or a different provider.
            return authority.substringAfterLast('@').substringBefore(':').trim().takeWhile { !it.isWhitespace() }
                .lowercase(Locale.ROOT) in hosts
        }

        fun parse(input: String): CatalogLink? {
            if (input.isEmpty() || input.length > 2048 || input.any { it <= ' ' || it.code == 127 || it == '\\' }) return null
            val u = try { URI(if ("://" in input) input else "https://$input") } catch (_: java.net.URISyntaxException) { return null }
            if (u.scheme != "https") return null
            // Compare the entire authority: no credentials, ports, suffix lookalikes or redirects.
            return when (u.rawAuthority?.lowercase(Locale.ROOT)) {
                "music.apple.com" -> {
                    val (_, storefront, kind, slug, id) = applePath.matchEntire(u.rawPath)?.groupValues ?: return null
                    val decoded = try { URLDecoder.decode(slug, "UTF-8") } catch (_: IllegalArgumentException) { return null }
                    if (decoded in setOf(".", "..") || decoded.any { it in "/\\?#" || it.code < 32 || it.code == 127 }) return null
                    if (!(if (kind == "playlist") appleList else appleAlbum).matches(id)) return null
                    val canonical = "https://music.apple.com/${storefront.lowercase(Locale.ROOT)}/$kind/$slug/$id"
                    // Decode each parameter individually: an escaped '&' inside tracking data is not a new selector.
                    val selectors = u.rawQuery.orEmpty().split('&').filter {
                        URLDecoder.decode(it.substringBefore('='), "UTF-8").equals("i", ignoreCase = true)
                    }
                    if (selectors.isNotEmpty()) {
                        val selector = selectors.singleOrNull()?.substringAfter('=', "") ?: return null
                        val song = URLDecoder.decode(selector, "UTF-8")
                        if (kind != "album" || !appleAlbum.matches(song)) return null
                        CatalogLink(CatalogBrand.Apple, "track", "$canonical?i=$song")
                    } else CatalogLink(CatalogBrand.Apple, kind, canonical)
                }
                "www.deezer.com", "deezer.com" -> {
                    val (_, rawKind, id) = deezerPath.matchEntire(u.rawPath)?.groupValues ?: return null
                    if (id.toLongOrNull() == null) return null
                    val kind = rawKind.lowercase(Locale.ROOT)
                    CatalogLink(CatalogBrand.Deezer, kind, "https://www.deezer.com/$kind/$id")
                }
                "vk.com", "m.vk.com", "www.vk.com" -> {
                    if (input.length > 400 || u.rawFragment != null) return null
                    val (kind, owner, id) = if (u.rawQuery != null) {
                        if (!vkOverlayPath.matches(u.rawPath)) return null
                        val match = vkOverlay.matchEntire(u.rawQuery) ?: return null
                        Triple("playlist", match.groupValues[1], match.groupValues[2])
                    } else {
                        val (_, prefix, owner, id) = vkPath.matchEntire(u.rawPath)?.groupValues ?: return null
                        Triple(if (prefix == "audio") "track" else prefix.trim('/').substringAfter('/'), owner, id)
                    }
                    val ownerId = owner.toLongOrNull() ?: return null
                    if (ownerId == Long.MIN_VALUE || id.toLongOrNull() == null) return null
                    val path = if (kind == "track") "/audio" else "/music/$kind/"
                    CatalogLink(CatalogBrand.VK, kind, "https://vk.com$path${owner}_$id")
                }
                else -> null
            }
        }
    }
}
