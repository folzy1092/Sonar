package com.folzy.sonar.features.player

internal enum class PlayerMaterial(val raw: String) {
    Matte("matte"), Glass("glass");
    companion object {
        fun stored(raw: String?): PlayerMaterial = entries.firstOrNull { it.raw == raw } ?: Matte
    }
}

/** Internal renderer choices, not additional user selectable materials. */
internal enum class PlayerBackdropKind { Unknown, Artwork, Gradient, Dynamic }
internal enum class PlayerSurfaceRender { Solid, BlurredArtwork, Translucent }

internal enum class GlassFinish(val raw: String, val title: String) {
    Balanced("balance", "Баланс"), Ultra("ultra", "Ультра"), Clear("no_blur", "Без размытия");
    companion object { fun read(raw: String?) = entries.firstOrNull { it.raw == raw } ?: Ultra }
}

internal data class PlayerSurfaceSpec(val material: PlayerMaterial, val opacity: Int, val finish: GlassFinish = GlassFinish.Ultra) {
    companion object {
        const val GLASS = "appearance.glass"
        const val ALPHA = "appearance.opacity"
        const val FINISH = "appearance.glass_type"
        const val APPEARANCE_OPACITY = 80
        const val MATERIAL = "player.surface_material"
        const val OPACITY = "player.surface_opacity"
        const val DEFAULT_OPACITY = 35
        const val MIN_OPACITY = 5
        const val MAX_OPACITY = 100
        const val GLASS_MIN_SDK = 31
        val OPACITY_STOPS = (MIN_OPACITY..MAX_OPACITY step 5).toList()
        fun unified(glass: Boolean?, alpha: Int?, legacy: String?, legacyAlpha: Int?, finish: String?): PlayerSurfaceSpec {
            val chosen = glass?.let { if (it) "glass" else "matte" } ?: legacy
            val default = if (glass == null && legacy == "glass") DEFAULT_OPACITY else APPEARANCE_OPACITY
            return read(chosen, alpha ?: legacyAlpha ?: default).copy(finish = GlassFinish.read(finish))
        }
        fun read(material: String?, opacity: Int?) = PlayerSurfaceSpec(
            PlayerMaterial.stored(material), (opacity ?: DEFAULT_OPACITY).coerceIn(MIN_OPACITY, MAX_OPACITY),
        )
    }
    val chromeFadeAlpha: Float get() = 0.92f * if (showsOpacity) opacity / 100f else 1f
    // Balanced adds a little more material, without changing the saved percentage or the foreground.
    val tintAlpha: Float get() = (opacity / 100f).let { if (finish == GlassFinish.Balanced) it + (1f - it) * 0.18f else it }

    // Позиция ручки не меняет уже сохранённый процент до первого движения.
    val opacityIndex: Int get() = OPACITY_STOPS.indices.minBy { kotlin.math.abs(OPACITY_STOPS[it] - opacity) }
    val showsOpacity: Boolean get() = material == PlayerMaterial.Glass
    fun renderer(sdk: Int, artworkReady: Boolean, backdrop: PlayerBackdropKind): PlayerSurfaceRender =
        when {
            !showsOpacity || backdrop == PlayerBackdropKind.Unknown -> PlayerSurfaceRender.Solid
            finish != GlassFinish.Clear && backdrop == PlayerBackdropKind.Artwork && sdk >= GLASS_MIN_SDK && artworkReady -> PlayerSurfaceRender.BlurredArtwork
            else -> PlayerSurfaceRender.Translucent
        }
}
