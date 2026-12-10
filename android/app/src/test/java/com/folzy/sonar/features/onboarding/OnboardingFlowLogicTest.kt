package com.folzy.sonar.features.onboarding

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.onboarding.OnboardingCore.Step
import com.folzy.sonar.features.account.AuthStep
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Какой экран потока на виду, какие кнопки на шаге 2 и как схлопываются просьбы перечитать сервисы. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingFlowLogicTest {
    @Test
    fun `flow is open on account, service and while the step is not chosen yet`() {
        assertTrue(OnboardingFlowLogic.isOpen(Step.Account))
        assertTrue(OnboardingFlowLogic.isOpen(Step.Service))
        assertTrue(OnboardingFlowLogic.isOpen(null))
    }

    @Test
    fun `flow is closed on tips offer, tips and hidden`() {
        assertFalse(OnboardingFlowLogic.isOpen(Step.TipsOffer))
        assertFalse(OnboardingFlowLogic.isOpen(Step.Tips))
        assertFalse(OnboardingFlowLogic.isOpen(Step.Hidden))
    }

    @Test
    fun `screen follows the step and dots follow the screen`() {
        assertEquals(OnboardingScreen.Account, OnboardingFlowLogic.screen(Step.Account, waitingSync = false))
        assertEquals(OnboardingScreen.Service, OnboardingFlowLogic.screen(Step.Service, waitingSync = false))
        assertEquals(OnboardingScreen.Checking, OnboardingFlowLogic.screen(null, waitingSync = false))
        assertEquals(0, OnboardingScreen.Account.dot)
        assertEquals(1, OnboardingScreen.Service.dot)
        assertEquals(1, OnboardingScreen.Checking.dot)
    }

    @Test
    fun `waiting for the first sync shows checking instead of cards`() {
        assertEquals(OnboardingScreen.Checking, OnboardingFlowLogic.screen(Step.Service, waitingSync = true))
        assertEquals(OnboardingScreen.Checking, OnboardingFlowLogic.screen(null, waitingSync = true))
    }

    @Test
    fun `no service connected gives only the hint and later for an old account`() {
        val view = OnboardingFlowLogic.serviceView(canContinue = false, more = false, createdHere = false)

        assertFalse(view.showNext)
        assertFalse(view.showConnectMore)
        assertFalse(view.summary)
        assertTrue(view.showHint)
        assertTrue(view.showLater)
    }

    @Test
    fun `new account never gets later`() {
        assertFalse(OnboardingFlowLogic.serviceView(canContinue = false, more = false, createdHere = true).showLater)
        assertFalse(OnboardingFlowLogic.serviceView(canContinue = true, more = false, createdHere = true).showLater)
    }

    @Test
    fun `one service connected collapses cards and offers next and connect more`() {
        val view = OnboardingFlowLogic.serviceView(canContinue = true, more = false, createdHere = true)

        assertTrue(view.summary)
        assertTrue(view.showNext)
        assertTrue(view.showConnectMore)
        assertFalse(view.showHint)
    }

    @Test
    fun `connect more brings the cards back but keeps next`() {
        val view = OnboardingFlowLogic.serviceView(canContinue = true, more = true, createdHere = false)

        assertFalse(view.summary)
        assertTrue(view.showNext)
        assertFalse(view.showConnectMore)
        assertFalse(view.showHint)
        assertTrue(view.showLater)
    }

    @Test
    fun `title and summary text depend on who connected the service`() {
        assertEquals("Подключи сервис", OnboardingFlowLogic.serviceTitle(summary = false))
        assertEquals("Можно идти дальше", OnboardingFlowLogic.serviceTitle(summary = true))
        assertEquals("Подключено: {names}", OnboardingFlowLogic.summaryKey(touched = true))
        assertEquals("Уже подключено: {names}", OnboardingFlowLogic.summaryKey(touched = false))
    }

    @Test
    fun `cards are the services with a login on android in registry order`() {
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp), OnboardingFlowLogic.cards().map { it.id })
    }

    @Test
    fun `connected services come back in card order without strangers`() {
        val connected = listOf(ServiceID.Yt, ServiceID.Ym, ServiceID.Sp, ServiceID.Sc)

        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp), OnboardingFlowLogic.connectedInOrder(connected))
        assertEquals(listOf(ServiceID.Sp), OnboardingFlowLogic.connectedInOrder(listOf(ServiceID.Sp, ServiceID.Vk)))
        assertEquals(emptyList(), OnboardingFlowLogic.connectedInOrder(null))
    }

    @Test
    fun `login windows exist for soundcloud, yandex and youtube, spotify has its own section`() {
        assertEquals(Service.Soundcloud, OnboardingFlowLogic.serviceOf(ServiceID.Sc))
        assertEquals(Service.Yandex, OnboardingFlowLogic.serviceOf(ServiceID.Ym))
        assertEquals(Service.Youtube, OnboardingFlowLogic.serviceOf(ServiceID.Yt))
        assertNull(OnboardingFlowLogic.serviceOf(ServiceID.Sp))
    }

    @Test
    fun `banned person skips the welcome page`() {
        assertEquals(AuthStep.Login, OnboardingFlowLogic.shownPage(AuthStep.Welcome, banned = true))
        assertEquals(AuthStep.Register, OnboardingFlowLogic.shownPage(AuthStep.Register, banned = true))
        assertEquals(AuthStep.Welcome, OnboardingFlowLogic.shownPage(AuthStep.Welcome, banned = false))
    }

    @Test
    fun `kicks during a running refresh merge into one more refresh`() = runTest {
        var runs = 0
        val gate = CompletableDeferred<Unit>()
        val refresher = OnboardingRefresher {
            runs += 1
            if (runs == 1) gate.await()
        }
        val loop = launch { refresher.run() }

        refresher.kick()
        runCurrent()
        assertEquals(1, runs)
        refresher.kick()
        refresher.kick()
        refresher.kick()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, runs)
        loop.cancel()
    }
}
