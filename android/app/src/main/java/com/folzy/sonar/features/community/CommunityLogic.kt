package com.folzy.sonar.features.community

import com.folzy.sonar.core.community.CommunityCore
import com.folzy.sonar.core.community.CommunityScope
import com.folzy.sonar.core.community.CommunityStore
import com.folzy.sonar.core.community.GroupChat
import com.folzy.sonar.core.community.GroupLock
import com.folzy.sonar.core.community.GroupsCore
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.social.SocialLogic
import com.folzy.sonar.ui.format.tn
import java.time.ZoneId
import java.util.Locale

/**
 * Чистые решения экрана «Сообщество», групповых чатов и входа на Главной — то, что на iPhone зашито во `View`
 * (`ios/Sonar/Features/Community/CommunityScreen.swift`, `GroupChatScreen.swift`).
 */
object CommunityLogic {
    /** Сколько строк «Слушателей» показываем: десять, после «Показать до 50» — пятьдесят. */
    fun limit(more: Boolean): Int = if (more) CommunityCore.TOP_MORE else CommunityCore.TOP

    /** Результат, который относится к выбранным сейчас периоду, кругу и лимиту; чужой (прошлого выбора) — `null`, рисуем заглушку. */
    fun shown(loaded: CommunityStore.Loaded?, key: String): CommunityStore.Loaded? = loaded?.takeIf { it.key == key }

    /** «Показать до 50» — только когда список полный (десять строк пришло) и ещё не раскрывали. */
    fun canShowMore(itemCount: Int, more: Boolean): Boolean = itemCount >= CommunityCore.TOP && !more

    /** Строка группового чата в списке: «Ты: привет», «Аня: 🎵 Трек», «Пока пусто». */
    fun groupPreview(chat: GroupChat, messages: List<DMMessage>, me: String, nameOf: (String) -> String): String {
        val last = messages.lastOrNull { it.threadId == GroupsCore.thread(chat.id) } ?: chat.last ?: return t("Пока пусто")
        if (last.deleted) return t("Сообщение удалено")
        val who = if (last.from == me) t("Ты") else nameOf(last.from)
        val what = last.text.ifEmpty { "🎵 " + t("Трек") }
        return "$who: $what"
    }

    /** Счётчик на входе в «Сообщество»: непрочитанные групповых чатов плюс личных. */
    fun totalUnread(groupUnread: Int, threadsUnread: Int): Int = groupUnread + threadsUnread

    /** Пусто в таблице: у друзей и у всех Sonar причины разные. */
    fun emptyListeners(scope: CommunityScope): String =
        if (scope == CommunityScope.Friends) {
            t("Друзья за этот период ничего не слушали, или они прячут статистику.")
        } else {
            t("За этот период пусто.")
        }

    /** Заглушка вместо всего экрана: офлайн или нет аккаунта. */
    fun unavailable(offline: Boolean): String =
        if (offline) {
            t("Включён офлайн-режим: «Сообщество» появится, когда вернётся сеть.")
        } else {
            t("Друзья, чаты и слушатели живут на сервере Sonar. Войди в аккаунт.")
        }

    fun hours(hours: Double, locale: Locale): String = t("{n} ч", mapOf("n" to CommunityCore.hoursLabel(hours, locale)))

    fun plays(plays: Int): String = "$plays " + tn(plays, "прослушивание", "прослушивания", "прослушиваний")

    /** Подпись под плейлистом: сколько открыли и сохранили. */
    fun playlistStats(opens: Int, saves: Int): String? =
        if (opens > 0 || saves > 0) t("открыли {o} · сохранили {s}", mapOf("o" to "$opens", "s" to "$saves")) else null

    /** Почему в групповом чате нет поля ввода. */
    fun lockText(lock: GroupLock, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): String = when (lock) {
        GroupLock.ReadOnly -> t("Здесь пишут только Sonar и модераторы: читай и слушай.")
        is GroupLock.Muted ->
            lock.until?.let { t("Ты в муте в чатах до {date}", mapOf("date" to SocialLogic.muteDate(it, locale, zone))) }
                ?: t("Ты в муте в чатах")
    }

    /** Мут кончится через столько мс (с запасом секунда); дольше недели не ждём, прошедший — `null`. */
    fun muteWaitMs(until: Long?, now: Long): Long? {
        if (until == null) return null
        val left = until - now
        return if (left in 1 until MUTE_WAIT_MAX_MS) left + MUTE_WAIT_PAD_MS else null
    }

    private const val MUTE_WAIT_MAX_MS = 7L * 86_400_000
    private const val MUTE_WAIT_PAD_MS = 1_000L
}
