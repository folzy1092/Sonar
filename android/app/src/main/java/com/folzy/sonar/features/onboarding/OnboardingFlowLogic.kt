package com.folzy.sonar.features.onboarding

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.onboarding.OnboardingCore.Step
import com.folzy.sonar.features.account.AuthStep
import kotlinx.coroutines.channels.Channel

// Логика экранов первого запуска без Compose (docs/ONBOARDING.md §2 шаги 1–2): какой экран на виду, какие кнопки на шаге 2,
// как собрать строку «Подключено: …». Порт тех частей `OnboardingView.swift`, `OnboardingAccountStep.swift` и
// `OnboardingServiceStep.swift`, где вид зависит от состояния. Что показывать и кому, решает ядро (`OnboardingCore.startStep`) —
// здесь только вид. Экраны — `OnboardingFlow.kt`, `OnboardingAccountStep.kt`, `OnboardingServiceStep.kt`.

/** Что сейчас на экране потока. [Checking] — вошли, но шаг ещё не выбран (читаем сервисы или ждём первый обмен входами). */
enum class OnboardingScreen(val dot: Int) {
    Account(0),
    Service(1),
    Checking(1),
}

/** Какие части шага 2 на экране. */
data class ServiceStepView(
    /** Карточки свёрнуты в строку «Подключено: …» (есть сервис, «Подключить ещё» не нажимали). */
    val summary: Boolean,
    /** «Дальше»: подключён хотя бы один сервис. */
    val showNext: Boolean,
    /** «Подключить ещё»: только на свёрнутом виде. */
    val showConnectMore: Boolean,
    /** Подсказка «Кнопка «Дальше» появится…»: пока ничего не подключено. */
    val showHint: Boolean,
    /** «Позже»: только старому аккаунту. */
    val showLater: Boolean,
)

object OnboardingFlowLogic {
    /** Точек прогресса сверху: аккаунт, сервис, подсказки. */
    const val DOT_COUNT = 3

    /** «Проверяю входы…» появляется через 0,4 с: быстрый ответ не мигает. */
    const val CHECKING_DELAY_MS = 400L

    /** Предложение «Показать, что где?» появляется через 0,5 с: шаг 2 ещё закрывается. */
    const val OFFER_DELAY_MS = 500L

    /** Сервисы, в которые на Android можно войти. Подключённые видит `OnboardingStore.connectedIds` — список там же. */
    private val loginServices = setOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp)

    /** Карточки шага 2: по порядку реестра, только с возможностью входа. */
    fun cards(): List<ServiceInfo> =
        ServiceRegistry.all.filter { it.id in loginServices && it.implemented && (it.caps.login || it.caps.key) }

    /** Поток занимает экран: шаги 1–2 и «считаю» (`step == null`, вошли, шаг ещё не выбран). Остальные шаги — обычное приложение. */
    fun isOpen(step: Step?): Boolean = step == null || step == Step.Account || step == Step.Service

    /** Экран потока. Ждём первый обмен входами ([waitingSync]) — «Проверяю входы…» вместо карточек. */
    fun screen(step: Step?, waitingSync: Boolean): OnboardingScreen = when {
        step == Step.Account -> OnboardingScreen.Account
        step == Step.Service && !waitingSync -> OnboardingScreen.Service
        else -> OnboardingScreen.Checking
    }

    /** Шаг 2: кнопки и вид карточек. [more] — нажали «Подключить ещё»: карточки снова на экране и больше не сворачиваются. */
    fun serviceView(canContinue: Boolean, more: Boolean, createdHere: Boolean): ServiceStepView {
        val summary = canContinue && !more
        return ServiceStepView(
            summary = summary,
            showNext = canContinue,
            showConnectMore = summary,
            showHint = !canContinue,
            showLater = !createdHere,
        )
    }

    /** Заголовок шага 2 (ключ словаря). */
    fun serviceTitle(summary: Boolean): String = if (summary) "Можно идти дальше" else "Подключи сервис"

    /** Строка «Подключено: …» (ключ словаря): сам подключил — «Подключено», приехало с другого устройства — «Уже подключено». */
    fun summaryKey(touched: Boolean): String = if (touched) "Подключено: {names}" else "Уже подключено: {names}"

    /** Подключённые сервисы по порядку карточек; чужих и `null` (ещё не читали) нет. */
    fun connectedInOrder(connected: List<ServiceID>?): List<ServiceID> {
        val ids = connected.orEmpty().toSet()
        return cards().map { it.id }.filter { it in ids }
    }

    /** Сервис ядра для окон входа «Сервисов»; `null` — Spotify (не в `Service`: у него свой раздел [ServiceID.Sp]) и сервисы без входа. */
    fun serviceOf(id: ServiceID): Service? = when (id) {
        ServiceID.Sc -> Service.Soundcloud
        ServiceID.Ym -> Service.Yandex
        ServiceID.Yt -> Service.Youtube
        else -> null
    }

    /** Заблокированному приветствие не нужно: сразу вход (как на iPhone, `shown`). */
    fun shownPage(page: AuthStep, banned: Boolean): AuthStep = if (banned && page == AuthStep.Welcome) AuthStep.Login else page
}

/**
 * Одно чтение сервисов за раз: пока `refresh` идёт (и ждёт первый обмен входами, до 8 с), новые просьбы сливаются в одно
 * повторное чтение. Иначе второй `refresh` оборвал бы ожидание первого (`OnboardingRefresher` iPhone).
 */
class OnboardingRefresher(private val refresh: suspend () -> Unit) {
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    /** Попросить перечитать; зовётся откуда угодно. */
    fun kick() {
        kicks.trySend(Unit)
    }

    /** Цикл чтения: живёт, пока жива корутина. */
    suspend fun run() {
        for (ignored in kicks) refresh()
    }
}
