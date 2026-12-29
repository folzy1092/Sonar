package com.folzy.sonar.features.player

/** One target for the player shortcuts: Speed cannot be open at the same time as an EQ/Blend sheet. */
internal enum class PlayerQuickPanel {
    Closed, Equalizer, Blend, Speed;

    companion object {
        /** A new tap on the quick sound button does not restore the tab of the dismissed sheet. */
        fun openSound(): PlayerQuickPanel = Equalizer
    }
}
