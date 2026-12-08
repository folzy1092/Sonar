package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Track

/** Где трек стоял в списке (лайки или плейлист) — чтобы вернуть его на то же место после удаления. */
data class PlaylistSpot(val index: Int, val track: Track)
