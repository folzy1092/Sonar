package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.playback.SimilarAutoplay

@Composable
internal fun SimilarAutoplayRow() {
    val prefs = LocalContext.current.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val key = SimilarAutoplay.KEY
    SettingsCard {
        ToggleRow(R.drawable.ic_list_expand, t("Авто похожие"), t("После очереди играют похожие треки"),
            mobileFlag(key, true), {
                prefs.edit().putBoolean(key, it).apply()
                LocalSettings.drop(key)
            })
    }
}
