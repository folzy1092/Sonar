package com.folzy.sonar.core.account

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.format.tn
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

// Подписка Sonar Deep — порт `ios/Sonar/Core/Account/SonarDeep.swift` (ПК — `windows/src/lib/subscription.ts`): в приложении
// выбирают тариф и срок, оплата — на сайте `try-sonar.ru/pay`. Платно — только функции Sonar, не доступ к музыке. Тарифы,
// скидки, список «что даёт» и правило `subscriptionOf` — **менять в обоих местах: ПК, iPhone, Android**.
// Не перенесено с iPhone: `gatedSpace` / `gatedReverb` / `deepBadgeText` — на Android пока нет ни пространственного звука,
// ни профиля со значком (появятся вместе с ними).

object SonarDeep {
    /** Название подписки (бренд, не переводится). */
    const val NAME = "Sonar Deep"

    /** Сайт: оплата — `/pay`. */
    const val SITE_URL = "https://try-sonar.ru"

    data class Plan(
        val id: String,
        /** Бренд, не переводится. */
        val name: String,
        /** Сколько аккаунтов: ты и ещё N − 1. */
        val seats: Int,
        /** Цена за месяц при оплате помесячно, ₽. */
        val monthly: Int,
    )

    data class Period(
        val id: String,
        val months: Int,
        /** Скидка за срок, доля (0.25 = −25 %). */
        val discount: Double,
    )

    val plans: List<Plan> = listOf(
        Plan("ping", "Ping", seats = 1, monthly = 150),
        Plan("echo", "Echo", seats = 2, monthly = 285),
        Plan("pod", "Pod", seats = 3, monthly = 425),
        Plan("fleet", "Fleet", seats = 4, monthly = 570),
    )

    val periods: List<Period> = listOf(
        Period("1m", months = 1, discount = 0.0),
        Period("3m", months = 3, discount = 0.1),
        Period("6m", months = 6, discount = 0.15),
        Period("12m", months = 12, discount = 0.25),
    )

    /** Что даёт Sonar Deep — ключи перевода (общие с ПК), по важности. */
    val perks: List<String> = listOf(
        "Объёмный звук 3D · 8D · 12D · 16D",
        "Реверб и пространство: зал, клуб, собор",
        "Сведение: DJ-переходы между треками и сеты без пауз",
        "Sonar Mix под себя: тонкая подстройка, свои волны, больше настроений",
        "Подробная статистика: история без срока, итоги за любой период, экспорт",
        "Больше устройств и пульт-плюс: управление очередью и звуком ПК с iPhone, передача трека с той же секунды",
        "Перевод текстов песен",
        "Кэш треков без лимита",
        "Плейлисты без лимита",
        "Больше умных плейлистов",
        "Перенос плейлистов из сервисов без лимита",
        "Свои темы оверлея и OBS-плашки",
        "Приоритет у баг-репортов и идей в боте",
        "Чат подписчиков",
        "Доступ к бета-версиям",
    )

    /** Округление цены за срок — вниз до 5 ₽, но не меньше 5. */
    private const val PRICE_STEP = 5

    fun plan(id: String?): Plan? = plans.firstOrNull { it.id == id }

    /** Цена за весь срок, ₽: месяц — как есть, дольше — со скидкой, округлено вниз до 5 ₽ (как ПК `price`). */
    fun price(plan: Plan, period: Period): Int {
        if (period.months == 1) return plan.monthly
        val raw = (plan.monthly * period.months) * (1 - period.discount)
        return maxOf(PRICE_STEP, floor(raw / PRICE_STEP).toInt() * PRICE_STEP)
    }

    /** Скидка в процентах от помесячной оплаты — по итоговой цене. */
    fun savedPercent(plan: Plan, period: Period): Int {
        if (period.months == 1) return 0
        val full = (plan.monthly * period.months).toDouble()
        return ((1 - price(plan, period) / full) * 100).roundToInt()
    }

    /** «1 799 ₽» — узкий неразрывный пробел между тысячами и неразрывный перед ₽, как на ПК. */
    fun rub(amount: Int): String {
        val digits = Math.abs(amount).toString()
        val groups = digits.reversed().chunked(3).map { it.reversed() }.reversed()
        return (if (amount < 0) "-" else "") + groups.joinToString(" ") + " ₽"
    }

    /** «1 год» / «3 месяца» — срок подписки на языке интерфейса. */
    fun periodLabel(months: Int): String =
        if (months == 12) t("1 год") else tn(months, "{n} месяц", "{n} месяца", "{n} месяцев").replace("{n}", months.toString())

    /**
     * Строка под тарифами: кому достаётся Deep — «только для тебя» / «для тебя и ещё одного друга…» (ПК `seatsNote` в
     * `Subscription.svelte`); друзья — с аккаунтом Sonar.
     */
    fun seatsNote(seats: Int): String = when (val friends = seats - 1) {
        in Int.MIN_VALUE..0 -> t("Deep только для тебя")
        1 -> t("Deep для тебя и ещё одного друга, у которого есть аккаунт Sonar")
        2 -> t("Deep для тебя и ещё двух друзей, у которых есть аккаунт Sonar")
        3 -> t("Deep для тебя и ещё трёх друзей, у которых есть аккаунт Sonar")
        else -> tn(
            friends,
            "Deep для тебя и ещё {n} друга, у которого есть аккаунт Sonar",
            "Deep для тебя и ещё {n} друзей, у которых есть аккаунт Sonar",
            "Deep для тебя и ещё {n} друзей, у которых есть аккаунт Sonar",
        ).replace("{n}", friends.toString())
    }

    /** Ссылка на оплату: аккаунт сайт берёт из входа на сайте, а `u` — подсказка, чей аккаунт оплачивается. */
    fun payUrl(plan: String, period: String, username: String?): String {
        val name = cleanUsername(username.orEmpty())
        val query = buildList {
            add("plan" to plan)
            add("period" to period)
            if (name.isNotEmpty()) add("u" to name)
        }.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
        return "$SITE_URL/pay?$query"
    }

    /** @username без «@» и пробелов, как ПК `cleanUsername`. */
    fun cleanUsername(raw: String): String = raw.trim().trimStart('@')

    // --- статус подписки аккаунта

    /** Уровень: бесплатный, Sonar Deep (своя или место в чужой) или разработчик Sonar (всё открыто). */
    enum class Tier { Free, Deep, Dev }

    /** Подписка аккаунта (как ПК `Subscription`): открыто ли Sonar Deep, сняты ли бесплатные лимиты, до какого числа. */
    data class Subscription(
        val tier: Tier,
        /** Открыты функции Sonar Deep. */
        val deep: Boolean,
        /** Бесплатные лимиты (плейлисты, перенос, кэш) не действуют. */
        val unlimited: Boolean,
        /** Конец срока, мс Unix; `null` — без срока. */
        val until: Long? = null,
        /** Тариф своей подписки или той, где у тебя место. */
        val plan: String? = null,
        /** Место в чужой подписке. */
        val seat: Boolean = false,
        /** Сервер включил оплату (`PAYMENTS_ENABLED`) — пределы и замки Deep действуют. */
        val enforced: Boolean = false,
    )

    /** Ники разработчиков Sonar (без «@», в нижнем регистре) — как ПК `DEV_USERNAMES`. Только для значка «Dev» у чужих профилей. */
    val devUsernames: Set<String> = setOf("folzy")

    /** Ник для сравнения: без пробелов по краям, без «@» в начале, в нижнем регистре (ПК `normalizeUsername`). */
    fun normalizeUsername(raw: String?): String = cleanUsername(raw.orEmpty()).trim().lowercase(Locale.ROOT)

    /**
     * Подписка аккаунта — единственное место, где она решается (порт ПК `subscriptionOf`): поле `subscription` из `GET /me`
     * (живое после оплаты на сайте); «Dev» — флаг `dev` с сервера. Пределы и замки включает сервер (`limits`).
     * Срок с сервера уже прошёл, а `/me` ещё не перечитан — Deep не действует.
     */
    fun subscriptionOf(username: String?, server: ServerSubscription? = null, now: Long = System.currentTimeMillis()): Subscription {
        val enforced = server?.limits == true
        val nick = normalizeUsername(username)
        if (server?.dev == true || (server == null && nick.isNotEmpty() && nick in devUsernames)) {
            return Subscription(Tier.Dev, deep = true, unlimited = true, enforced = enforced)
        }
        val expired = server?.until?.let { it <= now } ?: false
        if (server == null || !server.deep || expired) {
            return Subscription(Tier.Free, deep = false, unlimited = false, enforced = enforced)
        }
        return Subscription(
            Tier.Deep,
            deep = true,
            unlimited = true,
            until = server.until,
            plan = plan(server.plan)?.id,
            seat = server.via == "seat",
            enforced = enforced,
        )
    }

    /** Настоящая подписка вошедшего аккаунта (iPhone `mineReal()`) с проверкой подписи сервера; без аккаунта — бесплатная. */
    fun mineReal(user: AccountUser?, now: Long = System.currentTimeMillis()): Subscription =
        subscriptionOf(null, SubscriptionSignature.verified(user), now)

    /**
     * Права, по которым работает приложение (iPhone `SonarDeep.mine()`): настоящие или, в режиме «Тестировать как
     * бесплатный пользователь» (`FreeTestMode`), бесплатный Sonar с пределами. Значок «Dev» и инструменты — [mineReal].
     */
    fun mine(user: AccountUser?, now: Long = System.currentTimeMillis()): Subscription =
        DeepAccess.effective(mineReal(user, now), signedIn = user != null, testFree = FreeTestMode.activeFor(user?.id))

    /** «5 декабря 2026» на языке интерфейса (iPhone `date.formatted(date: .long, time: .omitted)`). */
    fun dateText(millis: Long, locale: Locale): String =
        DateFormat.getDateInstance(DateFormat.LONG, locale).format(Date(millis))
}
