package com.folzy.sonar.features.settings

internal enum class SignInNavigation { Allow, Block, GoogleUnavailable }

/** Only for the interactive SoundCloud window (main and popup). Never changes YouTube/Spotify navigation. */
internal object SoundCloudSignInNavigation {
    fun decide(scheme: String?, host: String?, mainFrame: Boolean): SignInNavigation {
        if (SoundCloudLoginRules.blocked(scheme, host)) return SignInNavigation.Block
        val name = host?.lowercase()?.trimEnd('.')
        if (name == "accounts.google.com" || name?.endsWith(".accounts.google.com") == true) {
            // Never replace an unrelated visible page with a notice because an iframe tried to load.
            return if (mainFrame) SignInNavigation.GoogleUnavailable else SignInNavigation.Block
        }
        return SignInNavigation.Allow
    }
}
