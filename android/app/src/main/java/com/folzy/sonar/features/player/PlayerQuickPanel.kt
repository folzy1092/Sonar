package com.folzy.sonar.features.player

/** One target for the player shortcuts: Speed cannot be open at the same time as an EQ/Blend sheet. */
internal enum class PlayerQuickPanel {
    Closed, Equalizer, Blend, Speed;

    /** A live remote switch must drop the Blend controls without closing EQ or mutating saved effects. */
    fun available(blendOff: Boolean): PlayerQuickPanel = if (this == Blend && blendOff) Equalizer else this

    companion object {
        /** A new tap on the quick sound button does not restore the tab of the dismissed sheet. */
        fun openSound(): PlayerQuickPanel = Equalizer
    }
}
