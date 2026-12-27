package com.folzy.sonar.core.history

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.features.stats.ListeningCalendar
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Theme
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Только синтетический журнал в cacheDir. Нажать «Изменить», исключить запись, сохранить и вернуть исходную. */
class ListeningDetailsCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val folder = File(targetContext.cacheDir, "history-test-${System.nanoTime()}").apply { mkdirs() }
        val result = runCatching {
            val activity = startActivitySync(Intent(targetContext, SonarActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SonarActivity
            val log = PlayLog(File(folder, "plays.json"))
            val store = PlaylistStore(File(folder, "returns.json"))
            val now = System.currentTimeMillis() - 10_000
            fun play(index: Int, from: Long, to: Long) {
                val start = now + from * 1000
                val credits = if (index == 1) emptyList() else listOf(
                    ArtistRef("sca:1", "Studio"), ArtistRef("sca:2", "North"),
                )
                val track = Track("sc:$index", "Row $index", "Studio", credits, durationMs = 180_000)
                log.started(track, start, ((to - from) * 1000).toInt(), listOf(PlaySpan(start, now + to * 1000)))
            }
            play(1, -3500000, -3499900)
            play(1, -3200, -3100)
            play(2, -160, -70)
            play(3, -76, 0)
            val owner = SonarApp.account.ownerGeneration.value
            runOnMainSync {
                activity.setContent {
                    SonarTheme {
                        val env = PageEnv(PaddingValues(vertical = 44.dp), Modifier.fillMaxSize().background(Theme.background), true, 0) {}
                        ListeningCalendar(env, owner, log, store, { true }) {}
                    }
                }
            }
            runBlocking {
                withTimeout(240_000) {
                    log.revision.first { it >= 5 }
                    check(log.rows.count { it.excluded } == 1)
                    log.revision.first { it >= 6 }
                    check(log.rows.none { it.excluded || it.correctionMs != null })
                    delay(1200)
                }
            }
        }
        folder.deleteRecursively()
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", result.fold({ "PASS listening edits" }, { "FAIL ${it.javaClass.simpleName}" }))
        })
    }
}
