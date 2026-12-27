package com.folzy.sonar.features.friends

import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.Audience
import com.folzy.sonar.core.social.ServerTaste
import kotlinx.serialization.json.JsonElement
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendNow
import com.folzy.sonar.core.social.FriendNowTrack
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.core.social.FriendRequest
import com.folzy.sonar.core.social.InboxAnswer
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.format.tn
import kotlinx.coroutines.delay

// Чистая логика экранов друзей — то, что на iPhone лежит прямо в `FriendsScreens.swift` (`known`, `answerText`, `liked`,
// `moreLikes`) и `FriendSocial.swift`. Тексты возвращаются ключами словаря (русская строка), на экран — `t(key)`.

/** Что показать справа от человека в результатах поиска. */
enum class FoundState { Friend, Requested, Blocked, Add }

object FriendsLogic {
    /** Дополнительное ограничение, пока локальная правка приватности ещё не дошла до сервера.
     * Если ответ содержит закрытый источник, его процент тоже использовать нельзя. */
    fun allowedTaste(
        result: ServerTaste?,
        profile: FriendProfile?,
        privacy: Map<String, JsonElement>,
    ): ServerTaste? {
        if (result == null || profile == null || result.percent !in 0..100) return null
        val artists = profile.stats != null && Audience.of(privacy["privacy.stats"]).visibleToFriend(true)
        val likes = profile.likes != null && Audience.of(privacy["privacy.likes"]).visibleToFriend(true)
        if ((!artists && result.artists.isNotEmpty()) || (!likes && result.tracks.isNotEmpty())) return null
        return result.takeIf { artists || likes }
    }

    /** Поиск начинается с двух знаков ника (iPhone `cleanNick(query).count >= 2`). */
    const val SEARCH_MIN = 2

    /** Пауза после ввода, пока не ушёл запрос поиска. */
    const val SEARCH_DEBOUNCE_MS = 250L

    /** «Сейчас слушают друзья» обновляется раз в 30 с, пока открыта Главная (iPhone `FriendsStore.nowEvery`). */
    const val NOW_EVERY_MS = 30_000L

    /** Сколько ждать загрузки трека друга перед перемоткой: 60 раз по 100 мс, как на iPhone. */
    const val JOIN_WAIT_STEPS = 60
    const val JOIN_WAIT_MS = 100L

    /** Сколько общих исполнителей показывает «Схожесть». */
    const val TASTE_ARTISTS_SHOWN = 8

    /** Подпись друга: имя, а без имени — ник. */
    fun displayName(member: FriendMember): String = member.displayName.ifEmpty { member.username }

    /** Первая буква имени для аватара без картинки. */
    fun initial(member: FriendMember): String {
        val name = displayName(member)
        if (name.isEmpty()) return ""
        return name.substring(0, name.offsetByCodePoints(0, 1)).uppercase()
    }

    /** Кому «Добавить» уже не нужно: друзья, отправленные заявки и только что отправленные в этом окне. */
    fun known(friends: List<FriendMember>?, outgoing: List<FriendRequest>, sent: Set<String>): Set<String> =
        friends.orEmpty().mapTo(HashSet()) { it.username } + outgoing.map { it.user.username } + sent

    fun foundState(member: FriendMember, friends: List<FriendMember>?, known: Set<String>): FoundState = when {
        member.blocked -> FoundState.Blocked
        member.username !in known -> FoundState.Add
        friends.orEmpty().any { it.username == member.username } -> FoundState.Friend
        else -> FoundState.Requested
    }

    /** Ключ подписи справа от человека в поиске. */
    fun foundLabel(state: FoundState): String? = when (state) {
        FoundState.Friend -> "В друзьях"
        FoundState.Requested -> "Запрос отправлен"
        FoundState.Blocked -> "Разблокировать"
        FoundState.Add -> null
    }

    /** Подпись ответа на предложение (iPhone `FriendsScreen.answerText`): `next` · `queue`, всё остальное — «Не надо». */
    fun answerKey(raw: String): String = when (raw) {
        InboxAnswer.Next.raw -> "Играет следом"
        InboxAnswer.Queue.raw -> "В очереди"
        else -> "Не надо"
    }

    /** «N общий друг / общих друга / общих друзей» на языке интерфейса. */
    fun mutualText(n: Int): String = tn(n, "{n} общий друг", "{n} общих друга", "{n} общих друзей")
        .replace("{n}", n.toString())

    /** Заголовок большого имени в профиле: имя, а без имени — «@ник». */
    fun profileTitle(profile: FriendProfile?, username: String): String =
        profile?.displayName?.takeIf { it.isNotEmpty() } ?: "@$username"

    /** Значок подписки у имени: сервер шлёт `deep: true` только у подписчиков (iPhone `deepBadgeText(nil, serverDeep:)`). */
    fun deepBadge(profile: FriendProfile?): String? = if (profile?.deep == true) "Deep" else null

    /** Любимые из профиля, потом догруженные страницами; повторы по ссылке (ref) убираются. */
    fun likedTracks(first: List<Track>, extra: List<Track>): List<Track> {
        val seen = first.mapTo(HashSet()) { it.ref }
        return first + extra.filter { it.ref !in seen }
    }

    /** Сколько любимых ещё не показано: «и ещё N». */
    fun moreLikes(total: Int?, shown: Int): Int = maxOf(0, (total ?: 0) - shown)

    /** «и ещё N» показываем, пока сервер не сказал «дальше нет», и только с сетью. */
    fun showMoreLikes(more: Int, exhausted: Boolean, offline: Boolean): Boolean = more > 0 && !exhausted && !offline

    /** Откуда продолжать листать любимые: сервер назвал `next`, а до первой страницы — сколько уже показано. */
    fun likesCursor(next: Int?, shown: Int): Int = next ?: shown

    /** Играющие друзья для полосы на Главной. */
    fun playing(now: List<FriendNow>): List<FriendNow> = now.filter { it.nowPlaying != null }

    /** Трек друга для `play`: только то, что знает сервер о «сейчас играет». */
    fun trackOf(now: FriendNowTrack): Track =
        Track(ref = now.ref, title = now.title, artist = now.artist, durationMs = now.durationMs ?: 0, coverUrl = now.coverUrl)

    /** Подпись очереди при тапе по полосе друзей. */
    fun joinContext(username: String): String = "friend:$username"

    /**
     * «Слушать вместе»: включить трек друга и перемотать на его секунду. Перемотка — когда трек загрузился (до этого длина 0
     * и позицию прижмёт к нулю); секунда считается на тот момент (`FriendsStore.position`). Общая для полосы на Главной и
     * раздела «Сейчас» в «Сообществе».
     */
    suspend fun join(player: PlayerController, friend: FriendNow) {
        val now = friend.nowPlaying ?: return
        player.play(listOf(trackOf(now)), 0, joinContext(friend.user.username))
        for (step in 0 until JOIN_WAIT_STEPS) {
            val state = player.state.value
            if (state.current?.ref == now.ref && state.durationMs > 0) {
                player.seek(SonarApp.friends.position(now))
                return
            }
            delay(JOIN_WAIT_MS)
        }
    }

    /** Реакции доступны только другу, с сетью и при известном треке (iPhone: `relation == .friend`, не офлайн, есть `track`). */
    fun canReactRow(isFriend: Boolean, offline: Boolean, track: Track?): Boolean = isFriend && !offline && track != null

    /** Текст ошибки для плашки: ключ словаря из [ApiError] — на языке интерфейса, остальное — как есть. */
    fun errorText(error: Throwable): String = (error as? ApiError)?.text() ?: error.localizedMessage ?: t("Сервер ответил непонятно")
}
