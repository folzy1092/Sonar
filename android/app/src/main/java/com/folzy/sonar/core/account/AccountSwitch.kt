package com.folzy.sonar.core.account

// Что делать с очередью плеера и её снимками, когда меняется аккаунт Sonar (docs/RELIABILITY_7.md п.7). Чистое решение — без
// Android и плеера: `SessionHooks` зовёт его на каждый вход. Порт правил Windows (`player.svelte.ts`) и iPhone. **Менять
// во всех местах: Windows, iOS, Android.**
object AccountSwitch {
    /** Ключ «без входа в Sonar»: так подписаны снимки очереди, пока аккаунта нет. */
    const val LOCAL = "local"

    enum class Action {
        /** Тот же аккаунт (повторный вход, восстановленная сессия): очередь и снимки не трогаем. */
        KEEP,

        /** Из «без входа» в аккаунт: очередь остаётся, дальше пишется под новым id (снимок надо переписать сразу). */
        ADOPT,

        /** Один пользователь сменился другим: очередь и снимки прежнего стираем, как при выходе. */
        ERASE,
    }

    /** [previous] — аккаунт, под которым играли (null или [LOCAL] — без входа), [next] — вошедший. */
    fun decide(previous: String?, next: String): Action = when {
        previous == null || previous == LOCAL -> Action.ADOPT
        previous == next -> Action.KEEP
        else -> Action.ERASE
    }
}
