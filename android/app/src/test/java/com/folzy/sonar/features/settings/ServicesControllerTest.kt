package com.folzy.sonar.features.settings

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.providers.SoundCloudCreds
import com.folzy.sonar.core.providers.YandexLogin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServicesControllerTest {
    private class FakeBackend : ServicesBackend {
        override val status: MutableStateFlow<MusicCore.Status> = MutableStateFlow(MusicCore.Status())
        val calls = mutableListOf<String>()
        var signedIn = true
        var token: String? = null
        var failure: Exception? = null
        val code = YandexLogin.DeviceCode("d1", "ABC123", "https://ya.ru/device", expiresIn = 300, interval = 2)
        var tokenWait: CompletableDeferred<String> = CompletableDeferred("y0_token")
        var startedWith: String? = null

        override suspend fun connectSoundCloud(creds: SoundCloudCreds): ServiceAccount {
            calls += "sc:${creds.clientId}:${creds.oauthToken}"
            failure?.let { throw it }
            return ServiceAccount(name = "sc").also { status.value = status.value.copy(soundCloud = it) }
        }

        override suspend fun connectYandex(token: String): ServiceAccount {
            calls += "ya:$token"
            failure?.let { throw it }
            return ServiceAccount(name = "ya").also { status.value = status.value.copy(yandex = it) }
        }

        override suspend fun publicClientId() = "public-id"

        override suspend fun soundCloudSignedIn() = signedIn.also { calls += "signedIn" }

        override fun soundCloudToken() = token

        override fun disconnect(service: Service) {
            calls += "disconnect:$service"
            status.value = when (service) {
                Service.Soundcloud -> status.value.copy(soundCloud = null)
                Service.Yandex -> status.value.copy(yandex = null)
                else -> status.value
            }
        }

        override fun forgetSoundCloudSession() {
            calls += "forget"
        }

        override suspend fun yandexStart(deviceId: String): YandexLogin.DeviceCode {
            startedWith = deviceId
            failure?.let { throw it }
            return code
        }

        override suspend fun yandexWaitToken(code: YandexLogin.DeviceCode): String = tokenWait.await()
    }

    private fun controller(scope: TestScope, backend: FakeBackend, offline: Boolean = false) =
        ServicesController(scope, backend, isOffline = { offline }, deviceId = { "phone-1" }, describe = { error, _ -> "ошибка: ${error.message}" })

    @Test
    fun refreshMarksSoundCloudStaleWhenTokenRejected() = runTest {
        val backend = FakeBackend().apply { signedIn = false; status.value = MusicCore.Status(soundCloud = ServiceAccount(name = "a")) }
        val controller = controller(this, backend)
        controller.refresh()
        assertTrue(controller.state.value.soundCloudStale)
        backend.signedIn = true
        controller.refresh()
        assertFalse(controller.state.value.soundCloudStale)
    }

    @Test
    fun refreshDoesNothingOfflineOrWithoutAccount() = runTest {
        val backend = FakeBackend()
        controller(this, backend).refresh()
        controller(this, backend.apply { status.value = MusicCore.Status(soundCloud = ServiceAccount()) }, offline = true).refresh()
        assertTrue(backend.calls.isEmpty(), "сеть не трогаем: ни аккаунта, ни связи")
    }

    @Test
    fun yandexLoginWalksThroughCodeToConnected() = runTest {
        val backend = FakeBackend().apply { tokenWait = CompletableDeferred() }
        val controller = controller(this, backend)
        assertEquals(YandexStep.Idle, controller.state.value.yandex)

        controller.startYandexLogin()
        assertEquals(YandexStep.Starting, controller.state.value.yandex)
        assertEquals(Service.Yandex, controller.state.value.busy)

        runCurrent()
        assertEquals(YandexStep.Code(backend.code), controller.state.value.yandex)
        assertEquals("phone-1", backend.startedWith)

        backend.tokenWait.complete("y0_token")
        advanceUntilIdle()
        assertEquals(listOf("ya:y0_token"), backend.calls)
        assertEquals(YandexStep.Idle, controller.state.value.yandex)
        assertNull(controller.state.value.busy)
        assertNull(controller.state.value.error)
        assertEquals("ya", backend.status.value.yandex?.name)
    }

    @Test
    fun yandexLoginCancelReturnsToIdleWithoutError() = runTest {
        val backend = FakeBackend().apply { tokenWait = CompletableDeferred() }
        val controller = controller(this, backend)
        controller.startYandexLogin()
        runCurrent()
        controller.cancelYandexLogin()
        advanceUntilIdle()
        assertEquals(YandexStep.Idle, controller.state.value.yandex)
        assertNull(controller.state.value.busy)
        assertNull(controller.state.value.error, "отмена — не ошибка")
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun yandexLoginFailureShowsTextAndFreesButtons() = runTest {
        val backend = FakeBackend().apply { failure = IllegalStateException("нет связи") }
        val controller = controller(this, backend)
        controller.startYandexLogin()
        advanceUntilIdle()
        assertEquals("ошибка: нет связи", controller.state.value.error)
        assertEquals(YandexStep.Idle, controller.state.value.yandex)
        assertNull(controller.state.value.busy)
    }

    @Test
    fun secondActionIsIgnoredWhileBusy() = runTest {
        val backend = FakeBackend().apply { tokenWait = CompletableDeferred() }
        val controller = controller(this, backend)
        controller.startYandexLogin()
        runCurrent()
        controller.connectYandex("y0_other")
        controller.connectSoundCloud("id", "tok")
        controller.openSoundCloudLogin()
        advanceUntilIdle()
        assertTrue(backend.calls.isEmpty())
        assertFalse(controller.state.value.soundCloudLoginOpen)
        controller.cancelYandexLogin()
        advanceUntilIdle()
    }

    @Test
    fun soundCloudLoginTokenConnectsAndClosesWindow() = runTest {
        val backend = FakeBackend().apply { token = "old-token" }
        val controller = controller(this, backend)
        controller.openSoundCloudLogin()
        assertTrue(controller.state.value.soundCloudLoginOpen)
        assertEquals("old-token", controller.state.value.staleToken, "прежний токен окно входа не возьмёт")

        controller.soundCloudTokenReceived("new-token")
        advanceUntilIdle()
        assertFalse(controller.state.value.soundCloudLoginOpen)
        assertEquals(listOf("sc:public-id:new-token"), backend.calls)
        assertNull(controller.state.value.staleToken)
        assertFalse(controller.state.value.soundCloudStale)
    }

    @Test
    fun soundCloudLoginIsNotOpenedOffline() = runTest {
        val controller = controller(this, FakeBackend(), offline = true)
        controller.openSoundCloudLogin()
        assertFalse(controller.state.value.soundCloudLoginOpen)
    }

    @Test
    fun connectErrorIsShownAndStaleStaysOnFailure() = runTest {
        val backend = FakeBackend().apply { failure = IllegalStateException("401") }
        val controller = controller(this, backend)
        controller.connectSoundCloud("id", "tok")
        advanceUntilIdle()
        assertEquals("ошибка: 401", controller.state.value.error)
        assertNull(controller.state.value.busy)
        backend.failure = null
        controller.connectSoundCloud("id", "tok")
        advanceUntilIdle()
        assertNull(controller.state.value.error, "новая попытка стирает старую ошибку")
    }

    @Test
    fun disconnectSoundCloudAlsoForgetsWebSession() = runTest {
        val backend = FakeBackend().apply { status.value = MusicCore.Status(soundCloud = ServiceAccount(name = "a")) }
        val controller = controller(this, backend)
        controller.disconnect(Service.Soundcloud)
        assertEquals(listOf("disconnect:${Service.Soundcloud}", "forget"), backend.calls)
        assertNull(backend.status.value.soundCloud)
    }

    @Test
    fun disconnectYandexLeavesWebSessionAlone() = runTest {
        val backend = FakeBackend()
        controller(this, backend).disconnect(Service.Yandex)
        assertEquals(listOf("disconnect:${Service.Yandex}"), backend.calls)
    }

    @Test
    fun switchAccountOpensFreshLoginAfterDisconnect() = runTest {
        val backend = FakeBackend().apply { status.value = MusicCore.Status(soundCloud = ServiceAccount(name = "a")); token = "tok" }
        val controller = controller(this, backend)
        controller.switchAccount(Service.Soundcloud)
        assertTrue(controller.state.value.soundCloudLoginOpen)
        assertEquals(listOf("disconnect:${Service.Soundcloud}", "forget"), backend.calls)
    }

    @Test
    fun switchYandexAccountStartsCodeLogin() = runTest {
        val backend = FakeBackend().apply { tokenWait = CompletableDeferred() }
        val controller = controller(this, backend)
        controller.switchAccount(Service.Yandex)
        runCurrent()
        assertIs<YandexStep.Code>(controller.state.value.yandex)
        controller.cancelYandexLogin()
        advanceUntilIdle()
    }

    @Test
    fun yandexLoginSurvivesLeavingTheScreen() = runTest {
        val backend = FakeBackend().apply { tokenWait = CompletableDeferred() }
        val controller = controller(this, backend)
        // экран подписан на состояние, пока открыт; уход со страницы — отмена подписки, сам контроллер живёт выше
        val screen = launch { controller.state.collect { } }
        controller.startYandexLogin()
        runCurrent()
        assertEquals(YandexStep.Code(backend.code), controller.state.value.yandex)

        screen.cancel()
        advanceTimeBy(60_000)
        assertEquals(YandexStep.Code(backend.code), controller.state.value.yandex, "поллинг кода продолжается")
        assertEquals(Service.Yandex, controller.state.value.busy)

        val returned = launch { controller.state.collect { } }
        backend.tokenWait.complete("y0_token")
        advanceUntilIdle()
        assertEquals(listOf("ya:y0_token"), backend.calls)
        assertEquals("ya", backend.status.value.yandex?.name)
        assertEquals(YandexStep.Idle, controller.state.value.yandex)
        returned.cancel()
    }
}
