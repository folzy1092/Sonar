package com.folzy.sonar.ui.theme

/** Native presentation only. Options and combination order follow MiniStyle and TabBarStyle on iOS. */
internal object MobileLook {
    const val MODE = "appearance.mode"
    const val STYLE = "appearance.surface"
    const val TINT = "appearance.tint"
    const val STRENGTH = "appearance.cover_strength"
    const val DIM = "appearance.bg_dim"
    const val BLUR = "appearance.bg_blur"
    val ranges = mapOf(DIM to 0..90, BLUR to 0..40)
    val numbers = mapOf(DIM to 0, BLUR to 0)
    const val BACKDROP = "appearance.background"
    const val TRACK_COLOR = "appearance.cover_theme"
    const val PRESET = "appearance.preset"
    const val TAB = "appearance.tab_style"
    const val ADAPT = "tabs.adapt"
    const val MOTION = "appearance.animations"
    const val ART = "appearance.mini_background"
    const val SHAPE = "appearance.cover_shape"
    const val CORNERS = "appearance.corner_radius"
    const val PROGRESS = "appearance.progress_indicator"
    const val PLAYER_STYLE = "player.style"
    const val PLAYER_BG = "player.background"
    const val ALIGN = "player.title_align"
    const val SLIDER = "player.slider"
    const val PLAY = "player.play_button"
    const val AVATARS = "player.artist_avatars"
    const val REUPLOAD = "lyrics.reupload_display"
    val flags = listOf("line", "fill", "ring")
    val choices = mapOf(
        PLAYER_STYLE to "large standard vinyl", PLAYER_BG to "cover_blur none cover_color",
        ALIGN to "left center right", SLIDER to "normal thin smooth wavy wave_bars", PLAY to "circle square clean",
        STYLE to "classic echo signal edge tactile monolith", TINT to "duo calm full", STRENGTH to "medium weak strong",
        BACKDROP to "cover_color standard cover custom", MODE to "dark light system", PRESET to "neutral amoled crimson nord sky mint violet blossom sakura terminal aqua sunset slate",
        TAB to "floating standard rounded compact", ART to "cover_color cover theme",
        SHAPE to "circle rounded hidden", CORNERS to "pill none soft rounded",
        PROGRESS to "ring none line fill line,fill line,ring fill,ring line,fill,ring",
    )
    val bools = mapOf(ADAPT to false, MOTION to true, TRACK_COLOR to true, AVATARS to true, REUPLOAD to true)
    fun allowed(key: String, raw: String?) = choices.getValue(key).split(' ').let { if (raw in it) raw!! else it.first() }
    fun flags(raw: String) = flags.filter { it in raw.split(',') }
    fun toggle(raw: String, flag: String): String {
        require(flag in flags)
        val current = flags(raw)
        return flags.filter { (it in current) xor (it == flag) }.joinToString(",").ifEmpty { "none" }
    }
    fun radius(corners: String, height: Float): Float = when (corners) {
        "none" -> 4f; "soft" -> 14f; "rounded" -> 22f; else -> height / 2
    }.coerceAtMost(height / 2)
    fun width(style: String, screen: Float, inset: Float, count: Int): Float = when (style) {
        "standard", "rounded" -> screen
        "compact" -> minOf((screen - 2 * inset).coerceAtLeast(0f), count * 58f + 12f)
        else -> (screen - 2 * inset).coerceAtLeast(0f)
    }
    data class Mini(val art: String, val shape: String, val corners: String, val progress: String) {
        fun fields() = mapOf(ART to art, SHAPE to shape, CORNERS to corners, PROGRESS to progress)
    }
    val presets = linkedMapOf(
        "minimal" to Mini("theme", "rounded", "soft", "line"),
        "capsule" to Mini("cover_color", "circle", "pill", "ring"),
        "deck" to Mini("cover", "hidden", "none", "line"),
        "standard" to Mini("cover", "rounded", "rounded", "fill"),
    )
    /** An imported legacy profile owns its line toggle until the user next edits modern progress. */
    fun overlay(disk: Map<String, Any>, local: Map<String, Any>): Map<String, Any> {
        val fields = disk + local
        return if (PROGRESS !in local && local["android.mini.line"] is Boolean) fields - PROGRESS else fields
    }
    fun mini(fields: Map<String, Any>): Mini {
        fun value(key: String) = allowed(key, fields[key] as? String)
        // Explicit settings from old Android profiles are kept. Unconfigured installs get the iOS ring.
        val progress = if (fields[PROGRESS] == null && fields["android.mini.line"] is Boolean)
            if (fields["android.mini.line"] == true) "line" else "none" else value(PROGRESS)
        return Mini(value(ART), value(SHAPE), value(CORNERS), progress)
    }
}
