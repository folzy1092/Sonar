package com.folzy.sonar.features.settings

import com.folzy.sonar.app.nav.Route
import com.folzy.sonar.core.model.ServiceID

/** Reuse the canonical destinations: links from other tabs/stored stacks continue to work. */
internal fun SettingsEntry.settingsRoute(): Route = when (this) {
    SettingsEntry.Stats -> Route.Stats
    SettingsEntry.Privacy -> Route.Privacy
    SettingsEntry.Subscription -> Route.Subscription
    SettingsEntry.Taste -> Route.Taste
    SettingsEntry.Updates -> Route.Updates
    SettingsEntry.Storage -> Route.Storage
    else -> Route.SettingsPage(this)
}

internal val SettingsEntry.serviceId: ServiceID? get() = when (this) {
    SettingsEntry.SoundCloud -> ServiceID.Sc
    SettingsEntry.Yandex -> ServiceID.Ym
    SettingsEntry.Youtube -> ServiceID.Yt
    SettingsEntry.Spotify -> ServiceID.Sp
    else -> null
}
