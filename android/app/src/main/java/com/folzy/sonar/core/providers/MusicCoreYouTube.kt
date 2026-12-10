package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.StreamSource
import kotlin.coroutines.cancellation.CancellationException

// YouTube Music в ядре — зеркало iOS `ios/Sonar/Core/Providers/MusicCore.swift` (`youTubeClient`, `youTubeStream`,
// `youTubeVisitor`, `connectYouTube`, `youTubeHigh`). **Менять во всех местах: iOS, Windows, Android.** Расширения `MusicCore`
// в своём файле, чтобы `MusicCore.kt` не рос. Вход (cookie) и «Лайки» — `MusicCore.connectYouTube`, `MusicCorePlaylists.kt`.

/** Состояние YouTube Music на сеанс: `visitorData` гостя и качество потока. */
internal class YouTubeState {
    /** `visitorData` гостя — без неё `player` чаще просит «подтверди, что ты не бот». */
    @Volatile
    var visitor: String? = null

    /** «Высокое» качество — AAC 256, если есть (`audio.yt_quality` ≠ `normal`). */
    @Volatile
    var high: Boolean = true
}

/** YouTube Music: с cookie, если подключён, иначе гостем. До конца чтения входа с диска ждёт — иначе гость вместо входа. */
internal suspend fun MusicCore.youTubeClient(): YouTube = clients.youtube(storedYouTube()?.creds)

/**
 * Поток YouTube Music берётся гостем (клиент VISIONOS cookie не принимает). Не открылся — ещё раз с новой visitorData;
 * вторая ошибка уходит наверх с причиной от YouTube. Играет телефон со своего IP: `player` отвечает ссылкой на googlevideo
 * (для плеера к ней добавляется `Range`, см. `GVideo.rangeClient`).
 */
internal suspend fun MusicCore.youTubeStream(videoId: String, fresh: Boolean): StreamSource {
    YouTube.requireVideoId(videoId)
    val guest = clients.youtube(null)
    return try {
        guest.stream(videoId, youTubeVisitor(fresh), youTubeState.high)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        if (fresh) throw error
        guest.stream(videoId, youTubeVisitor(true), youTubeState.high)
    }
}

private suspend fun MusicCore.youTubeVisitor(fresh: Boolean): String {
    if (!fresh) youTubeState.visitor?.let { return it }
    val visitor = clients.youTubeVisitor()
    youTubeState.visitor = visitor
    return visitor
}
