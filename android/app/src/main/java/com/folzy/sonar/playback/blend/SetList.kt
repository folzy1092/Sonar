package com.folzy.sonar.playback.blend

/** Источник сета и идентификаторы разрешённых вхождений в плейлисте. */
data class SetList(val kind: String, val id: String = "", val serviceOwner: String? = null, val itemIds: List<String> = emptyList())
