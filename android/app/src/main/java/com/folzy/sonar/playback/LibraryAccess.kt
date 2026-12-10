package com.folzy.sonar.playback

// Кому `SessionEvents` отдаёт команды дерева плеера (Android Auto). Отдельный файл без Android — его гоняет `LibraryAccessTest`.

/** Кто, кроме нас, листает дерево плеера: Android Auto, штатный медиацентр машины, системная шторка и Ассистент. */
internal val LIBRARY_PACKAGES = setOf(
    "com.google.android.projection.gearhead",
    "com.android.car.media",
    "com.android.systemui",
    "com.google.android.googlequicksearchbox",
)

/** Дерево (`onGetChildren` и др.) — своим, системным контроллерам и из [LIBRARY_PACKAGES]; остальным приложениям — только обычные команды. */
internal fun mayBrowseLibrary(ours: Boolean, platformTrusted: Boolean, packageName: String): Boolean =
    ours || platformTrusted || packageName in LIBRARY_PACKAGES
