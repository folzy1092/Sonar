package com.folzy.sonar.core.onboarding

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.onboarding.OnboardingCore.Step
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Поток первого запуска на Android (`OnboardingStore`): те же сценарии, что в `windows/src/lib/onboarding.svelte.test.ts` и
 * `ios/SonarTests/OnboardingStoreTests.swift`. Источники и настройки подменены, время — виртуальное (`runTest`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingStoreTest {
    private open class FakeSources : OnboardingSources {
        private val tick = MutableStateFlow(0)
        override var signedIn = false
        override var serverEnabled = true
        override var serverReachable = true
        override var offline = false
        override var firstSync: Job? = null
        var firstSyncBegan = 0
            private set

        override fun beginFirstSync() {
            firstSyncBegan += 1
        }
        var services: List<ServiceID> = emptyList()
        var reads = 0
            private set

        override val changes: Flow<Any?> get() = tick

        /** Источник поменялся — как это делают потоки аккаунта и офлайн-режима. */
        fun touch() {
            tick.value += 1
        }

        override suspend fun connectedServices(): List<ServiceID> {
            reads += 1
            return services
        }
    }

    private class MemorySettings : OnboardingSettings {
        val values = mutableMapOf<String, Any>()

        override fun bool(key: String) = values[key] as? Boolean ?: false

        override fun string(key: String) = values[key] as? String

        override fun setBool(key: String, value: Boolean) {
            values[key] = value
        }

        override fun setString(key: String, value: String) {
            values[key] = value
        }
    }

    private val source = FakeSources()
    private val settings = MemorySettings()

    private fun makeStore(syncWaitMs: Long = 200) = OnboardingStore(source, settings, syncWaitMs)

    // --- старт

    @Test
    fun signedOutAccountStepSurvivesFirstHealthFailureAndRetry() {
        val store = makeStore()
        assertEquals(Step.Account, store.step)
        source.serverReachable = false
        assertEquals(Step.Account, store.step)
        source.serverReachable = true
        assertEquals(Step.Account, store.step)
        source.offline = true
        assertEquals(Step.Hidden, store.step)
        source.offline = false
        assertEquals(Step.Account, store.step)
    }

    @Test
    fun signedOutWithServerSwitchedOffShowsNothing() {
        val store = makeStore()
        source.serverEnabled = false
        assertEquals(Step.Hidden, store.step, "сервер выключен — шага «аккаунт» нет, даже если он отвечает")
        source.serverEnabled = true
        assertEquals(Step.Account, store.step)
    }

    @Test
    fun signedInIsLoadingUntilServicesAreRead() = runTest {
        source.signedIn = true
        val store = makeStore()
        assertNull(store.step, "ещё считаю — ничего не рисуем")
        store.refresh()
        assertEquals(Step.Service, store.step)
        assertFalse(store.canContinue)
    }

    @Test
    fun existingUserWithServiceGetsTipsOfferAndDoneStaysOff() = runTest {
        source.signedIn = true
        source.services = listOf(ServiceID.Sc)
        val store = makeStore()
        store.refresh()
        assertEquals(Step.TipsOffer, store.step)
        assertFalse(store.done)
    }

    @Test
    fun finishedDeviceIsLeftAloneAndNothingIsRead() = runTest {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        source.signedIn = true
        val store = makeStore()
        assertEquals(Step.Hidden, store.step)
        store.refresh()
        assertEquals(Step.Hidden, store.step)
        assertEquals(0, source.reads)
    }

    // --- шаг 2

    @Test
    fun continueNeedsAService() = runTest {
        source.signedIn = true
        val store = makeStore()
        store.refresh()
        store.finishService()
        assertEquals(Step.Service, store.step, "без сервисов «Дальше» ничего не делает")
        source.services = listOf(ServiceID.Sc)
        store.refresh()
        assertEquals(Step.Service, store.step, "шаг не закрывается сам")
        assertTrue(store.canContinue)
        store.finishService()
        assertEquals(Step.TipsOffer, store.step, "старый аккаунт — сначала предложение")
    }

    @Test
    fun disconnectingTheOnlyServiceTakesContinueAway() = runTest {
        source.signedIn = true
        source.services = listOf(ServiceID.Sc)
        val store = makeStore()
        store.markCreatedHere()
        store.refresh()
        assertEquals(Step.Tips, store.step)
        source.services = emptyList()
        store.refresh()
        assertFalse(store.canContinue)
    }

    @Test
    fun beginFirstSyncHookReachesTheSources() {
        val store = makeStore()
        store.beginFirstSync()
        assertEquals(1, source.firstSyncBegan)
    }

    // --- «Позже»

    @Test
    fun postponeClosesFlowUntilNextLaunchWithoutDone() = runTest {
        source.signedIn = true
        val store = makeStore()
        store.refresh()
        store.postpone()
        assertEquals(Step.Hidden, store.step)
        assertFalse(store.done)
        assertFalse(settings.bool(OnboardingCore.DONE_KEY))
        store.refresh()
        assertEquals(Step.Hidden, store.step, "повторное чтение не возвращает поток")
        store.reset() // следующий запуск — состояние с нуля
        store.refresh()
        assertEquals(Step.Service, store.step)
    }

    @Test
    fun postponeDoesNothingForNewAccount() = runTest {
        source.signedIn = true
        val store = makeStore()
        store.markCreatedHere()
        store.refresh()
        store.postpone()
        assertEquals(Step.Service, store.step)
        assertFalse(store.postponed)
    }

    @Test
    fun offlineHidesFlowAndLeavingItBringsItBack() = runTest {
        source.signedIn = true
        val store = makeStore()
        store.refresh()
        source.offline = true
        assertEquals(Step.Hidden, store.step)
        source.offline = false
        assertEquals(Step.Service, store.step)
    }

    @Test
    fun offlineAtDecisionTimeDoesNotLoseTheFlow() = runTest {
        source.signedIn = true
        source.offline = true
        val store = makeStore()
        store.refresh()
        assertEquals(Step.Hidden, store.step)
        source.offline = false
        assertEquals(Step.Service, store.step)
    }

    // --- новый аккаунт

    @Test
    fun newAccountOnFinishedDeviceGetsFullFlow() = runTest {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        source.signedIn = true
        val store = makeStore()
        store.markCreatedHere()
        assertFalse(store.closed)
        store.refresh()
        assertEquals(Step.Service, store.step)
        source.services = listOf(ServiceID.Sc)
        store.refresh()
        store.finishService()
        assertEquals(Step.Tips, store.step, "новый аккаунт — подсказки сразу")
        store.finish()
        assertEquals(Step.Hidden, store.step)
        assertTrue(settings.bool(OnboardingCore.DONE_KEY))
    }

    @Test
    fun createdHereMarkIsRemovedOnFailureAndOnReset() {
        val store = makeStore()
        store.markCreatedHere()
        assertTrue(store.createdHere)
        store.unmarkCreatedHere()
        assertFalse(store.createdHere)
        store.markCreatedHere()
        store.reset()
        assertFalse(store.createdHere)
    }

    // --- ожидание первого обмена

    @Test
    fun servicesArrivedDuringSyncSkipStepTwo() = runTest {
        source.signedIn = true
        source.firstSync = launch {
            delay(30)
            source.services = listOf(ServiceID.Sc)
        }
        val store = makeStore(syncWaitMs = 5_000)
        store.refresh()
        assertEquals(Step.TipsOffer, store.step)
        assertFalse(store.waitingSync)
        assertEquals(2, source.reads, "до обмена и после него")
    }

    @Test
    fun syncEndedWithoutServicesShowsStepTwo() = runTest {
        source.signedIn = true
        source.firstSync = CompletableDeferred(Unit)
        val store = makeStore(syncWaitMs = 5_000)
        store.refresh()
        assertEquals(Step.Service, store.step)
    }

    @Test
    fun hungSyncShowsCardsAfterTheDeadline() = runTest {
        source.signedIn = true
        source.firstSync = CompletableDeferred<Unit>()
        val store = makeStore(syncWaitMs = 8_000)
        store.refresh()
        assertEquals(Step.Service, store.step)
        assertEquals(8_000, currentTime, "ждали ровно срок")
        assertFalse(store.waitingSync)
    }

    @Test
    fun waitingFlagIsOnWhileSyncRunsAndHidesTheStepUntilThen() = runTest {
        source.signedIn = true
        val gate = CompletableDeferred<Unit>()
        source.firstSync = gate
        val store = makeStore(syncWaitMs = 8_000)
        val pending = launch { store.refresh() }
        runCurrent()
        assertTrue(store.waitingSync)
        assertNull(store.step, "пока ждём — ни карточек, ни «Дальше»")
        gate.complete(Unit)
        pending.join()
        assertFalse(store.waitingSync)
        assertEquals(Step.Service, store.step)
        assertEquals(0, currentTime, "дождались сразу, без таймаута")
    }

    @Test
    fun syncIsNotAwaitedWhenServiceIsAlreadyHere() = runTest {
        source.signedIn = true
        source.services = listOf(ServiceID.Sc)
        source.firstSync = CompletableDeferred<Unit>()
        val store = makeStore(syncWaitMs = 5_000)
        store.refresh()
        assertEquals(Step.TipsOffer, store.step)
        assertEquals(0, currentTime)
        assertEquals(1, source.reads)
    }

    @Test
    fun newAccountDoesNotAwaitSync() = runTest {
        source.signedIn = true
        source.firstSync = CompletableDeferred<Unit>()
        val store = makeStore(syncWaitMs = 5_000)
        store.markCreatedHere()
        store.refresh()
        assertEquals(Step.Service, store.step)
        assertEquals(0, currentTime)
    }

    @Test
    fun resetWhileWaitingWakesUpAndLeavesStateEmpty() = runTest {
        source.signedIn = true
        source.firstSync = CompletableDeferred<Unit>()
        val store = makeStore(syncWaitMs = 5_000)
        val pending = launch { store.refresh() }
        runCurrent()
        assertTrue(store.waitingSync)
        store.reset()
        pending.join()
        assertEquals(0, currentTime, "ожидание разбужено выходом, а не таймаутом")
        assertFalse(store.waitingSync)
        assertNull(store.step, "старый ответ состояние не трогает: снова считаем")
        assertNull(store.connected)
    }

    @Test
    fun resetDuringTheFirstReadKeepsTheOldAnswerOut() = runTest {
        source.signedIn = true
        val slow = object : FakeSources() {
            override suspend fun connectedServices(): List<ServiceID> {
                delay(100)
                return listOf(ServiceID.Sc)
            }
        }
        slow.signedIn = true
        val store = OnboardingStore(slow, settings)
        val pending = launch { store.refresh() }
        runCurrent()
        store.reset()
        pending.join()
        assertNull(store.connected, "ответ прошлой жизни потока не записывается")
        assertNull(store.step)
    }

    // --- настройки и подсчёт

    @Test
    fun seenTipsComeFromSettingsAndGarbageIsEmpty() {
        assertEquals(emptyList(), makeStore().seenTips)
        settings.setString(OnboardingCore.TIPS_KEY, """["mix","search","mix","nope"]""")
        assertEquals(listOf("mix", "search"), makeStore().seenTips)
        settings.setString(OnboardingCore.TIPS_KEY, "не json")
        assertEquals(emptyList(), makeStore().seenTips)
    }

    @Test
    fun connectedIdsListStoredLoginsInRegistryOrder() {
        val account = ServiceAccount(name = "Тест")
        assertEquals(emptyList(), OnboardingStore.connectedIds(MusicCore.Status()))
        assertEquals(
            listOf(ServiceID.Sc, ServiceID.Ym),
            OnboardingStore.connectedIds(MusicCore.Status(soundCloud = account, yandex = account)),
        )
        assertEquals(listOf(ServiceID.Ym), OnboardingStore.connectedIds(MusicCore.Status(yandex = account)))
        assertEquals(listOf(ServiceID.Yt), OnboardingStore.connectedIds(MusicCore.Status(youtube = account)))
        assertEquals(
            listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt),
            OnboardingStore.connectedIds(MusicCore.Status(soundCloud = account, yandex = account, youtube = account)),
        )
        assertEquals(listOf(ServiceID.Sp), OnboardingStore.connectedIds(MusicCore.Status(spotify = account)))
        assertEquals(
            listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp),
            OnboardingStore.connectedIds(MusicCore.Status(soundCloud = account, yandex = account, youtube = account, spotify = account)),
        )
    }

    @Test
    fun storeKeepsNamesAndCountIsTheirNumber() = runTest {
        source.signedIn = true
        source.services = listOf(ServiceID.Ym, ServiceID.Sc)
        val store = makeStore()
        assertNull(store.connectedServices)
        assertNull(store.connected)
        store.refresh()
        assertEquals(listOf(ServiceID.Ym, ServiceID.Sc), store.connectedServices)
        assertEquals(2, store.connected)
        store.reset()
        assertNull(store.connectedServices)
    }

    @Test
    fun resetKeepsDoneAndSeenTipsOnDisk() {
        source.signedIn = true
        val store = makeStore()
        store.markTipSeen("mix")
        store.finish()
        store.reset()
        assertTrue(store.done)
        assertEquals(listOf("mix"), store.seenTips)
        assertTrue(settings.bool(OnboardingCore.DONE_KEY))
    }

    // --- подсказки (шаг 3)

    private suspend fun tipsStore(newAccount: Boolean = true): OnboardingStore {
        source.signedIn = true
        source.services = listOf(ServiceID.Sc)
        val store = makeStore()
        if (newAccount) store.markCreatedHere()
        store.refresh()
        return store
    }

    @Test
    fun acceptOfferStartsTips() = runTest {
        val store = tipsStore(newAccount = false)
        assertEquals(Step.TipsOffer, store.step)
        assertTrue(store.offerOn)
        assertFalse(store.tipsOn)
        store.acceptOffer()
        assertEquals(Step.Tips, store.step)
        assertTrue(store.tipsOn)
        assertFalse(store.done)
    }

    @Test
    fun declineOfferFinishesFlow() = runTest {
        val store = tipsStore(newAccount = false)
        store.declineOffer()
        assertEquals(Step.Hidden, store.step)
        assertTrue(store.done, "«Не надо» — поток пройден")
    }

    @Test
    fun offerAnswersDoNothingOutsideTheOffer() = runTest {
        val store = tipsStore()
        assertEquals(Step.Tips, store.step)
        store.declineOffer()
        assertEquals(Step.Tips, store.step, "новый аккаунт без плашки: «Не надо» ничего не закрывает")
        assertFalse(store.done)
        store.acceptOffer()
        assertEquals(Step.Tips, store.step)
    }

    @Test
    fun tipsGoInCoreOrderAndSkipInvisibleOnes() = runTest {
        val store = tipsStore()
        val onScreen = setOf("search", "library", "settings")
        val visible: (String) -> Boolean = { it in onScreen }
        assertEquals("search", store.pickTip(visible))
        store.advanceTip("search", visible)
        assertEquals(listOf("search"), store.seenTips)
        assertEquals("library", store.pickTip(visible), "mix и player не на экране — пропущены")
        store.advanceTip("library", visible)
        assertEquals(Step.Tips, store.step)
        store.advanceTip("settings", visible)
        assertEquals(listOf("search", "library", "settings"), store.seenTips)
        assertEquals(Step.Hidden, store.step, "показывать нечего — поток пройден")
        assertTrue(store.done)
    }

    @Test
    fun advanceTipKeepsFlowWhileSomethingVisibleIsLeft() = runTest {
        val store = tipsStore()
        store.advanceTip("search") { true }
        assertEquals(Step.Tips, store.step)
        assertFalse(store.done)
        assertEquals("mix", store.pickTip { true })
    }

    @Test
    fun markTipSeenHasNoDuplicatesAndPersistsAsJson() {
        val store = makeStore()
        store.markTipSeen("mix")
        store.markTipSeen("mix")
        store.markTipSeen("sync")
        assertEquals(listOf("mix", "sync"), store.seenTips)
        assertEquals("""["mix","sync"]""", settings.string(OnboardingCore.TIPS_KEY))
    }

    @Test
    fun advanceTipOutsideTipsStepDoesNothing() = runTest {
        val store = tipsStore(newAccount = false)
        assertEquals(Step.TipsOffer, store.step)
        store.advanceTip("search") { false }
        assertEquals(emptyList(), store.seenTips)
        assertEquals(Step.TipsOffer, store.step)
    }

    // --- повтор из «О приложении»

    @Test
    fun skipFirstTipsOnceButNeverCancelPendingArtistChoiceFromReplay() = runTest {
        source.signedIn = true
        source.services = listOf(ServiceID.Sc)
        val store = makeStore()
        store.markCreatedHere()
        store.refresh()
        store.finishService()
        assertTrue(store.tipsOn)

        var skipped = 0
        store.skipTips { skipped++ }
        store.skipTips { skipped++ } // queued duplicate taps do not repeat the decision
        assertEquals(1, skipped)
        assertEquals(Step.Hidden, store.step)

        store.showTipsAgain()
        assertTrue(store.replay)
        store.skipTips { skipped++ }
        assertEquals(1, skipped)
        assertFalse(store.replay)
        assertEquals(Step.Hidden, store.step)
    }

    @Test
    fun showTipsAgainReplaysInMemoryAndKeepsDoneOnDisk() {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        source.signedIn = true
        val store = makeStore()
        store.markTipSeen("search")
        assertTrue(store.canShowTipsAgain)
        store.showTipsAgain()
        assertEquals(Step.Tips, store.step)
        assertEquals(emptyList(), store.seenTips, "показанные забыты")
        assertTrue(store.replay)
        assertTrue(store.done, "done на диске не сбрасываем: закрыли посреди повтора — плашка не вернётся")
        assertTrue(settings.bool(OnboardingCore.DONE_KEY))

        store.advanceTip("search") { it == "search" }
        assertEquals(Step.Hidden, store.step)
        assertFalse(store.replay)
        assertTrue(store.done)
    }

    @Test
    fun showTipsAgainSurvivesRestartAsNothing() = runTest {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        source.signedIn = true
        makeStore().showTipsAgain()
        val next = makeStore() // новый запуск: память пуста, на диске done
        assertEquals(Step.Hidden, next.step)
        next.refresh()
        assertEquals(Step.Hidden, next.step)
    }

    @Test
    fun showTipsAgainIsBlockedOfflineAndSignedOut() {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        val store = makeStore()
        assertFalse(store.canShowTipsAgain, "без входа")
        store.showTipsAgain()
        assertFalse(store.replay)
        assertEquals(Step.Account, store.step, "подсказки не начались: человеку по-прежнему нужен вход")
        source.signedIn = true
        source.offline = true
        assertFalse(store.canShowTipsAgain, "офлайн-режим")
        store.showTipsAgain()
        assertFalse(store.replay)
        assertEquals(Step.Hidden, store.step)
        source.offline = false
        assertTrue(store.canShowTipsAgain)
    }

    @Test
    fun offlineHidesReplayAndLeavingItBringsItBack() {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        source.signedIn = true
        val store = makeStore()
        store.showTipsAgain()
        source.offline = true
        assertEquals(Step.Hidden, store.step)
        source.offline = false
        assertEquals(Step.Tips, store.step)
    }

    @Test
    fun resetEndsReplay() {
        settings.setBool(OnboardingCore.DONE_KEY, true)
        source.signedIn = true
        val store = makeStore()
        store.showTipsAgain()
        store.reset()
        assertFalse(store.replay)
        assertEquals(Step.Hidden, store.step)
    }

    @Test
    fun showTipsAgainAfterPostponeReplaysToo() = runTest {
        source.signedIn = true
        val store = makeStore()
        store.refresh()
        store.postpone()
        assertEquals(Step.Hidden, store.step)
        store.showTipsAgain()
        assertEquals(Step.Tips, store.step)
    }

    // --- поток шагов для экрана

    @Test
    fun stepsFlowFollowsSourcesAndState() = runTest {
        val store = makeStore()
        val seen = mutableListOf<Step?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.steps.toList(seen) }
        assertEquals(listOf<Step?>(Step.Account), seen)

        source.signedIn = true
        source.touch()
        assertEquals(listOf<Step?>(Step.Account, null), seen, "вошли, но сервисы ещё не читали")

        store.refresh()
        advanceUntilIdle()
        assertEquals(Step.Service, seen.last())

        source.offline = true
        source.touch()
        assertEquals(Step.Hidden, seen.last())
        source.offline = false
        source.touch()
        assertEquals(Step.Service, seen.last())
    }

    // --- первый обмен

    @Test
    fun firstSyncSignalCompletesOnFinishAndOnClear() {
        val signal = FirstSyncSignal()
        assertNull(signal.job, "входа не было")
        signal.begin()
        val job = assertNotNull(signal.job)
        assertTrue(job.isActive)
        signal.finish()
        assertTrue(job.isCompleted)

        signal.begin()
        val next = assertNotNull(signal.job)
        assertTrue(next.isActive)
        signal.clear()
        assertTrue(next.isCompleted, "выход будит ждущих")
        assertNull(signal.job)
        signal.finish() // без входа — ничего не ломает
    }
}
