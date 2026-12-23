package com.folzy.sonar.core.net

import com.folzy.sonar.core.account.ApiError
import java.io.IOException
import javax.net.ssl.SSLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.MockWebServer
import org.junit.Test

class SonarNetworkCheckTest {
    private val healthy = ProbeHttp.Reply(200, true)
    private fun check(control: Int?, sonar: ProbeHttp.Reply?, tls: Boolean = false) =
        SonarNetworkCheck({ "https://try-sonar.ru/api" }, { false }, { false }, { 1L }, { _, isHealth ->
            if (isHealth && tls) throw SSLException("untrusted")
            if (isHealth) sonar ?: throw IOException("transport")
            else control?.let { ProbeHttp.Reply(it) } ?: throw IOException("control blocked")
        })

    @Test fun onlyExact204CanSuggestVpnAndNoPreflightCanVetoSonar() = runTest {
        assertEquals(SonarNetworkCheck.ONLY_SONAR_RU, check(204, null).run())
        for (code in listOf(200, 302, 401, 503, null)) {
            assertEquals(SonarNetworkCheck.BOTH_UNKNOWN, check(code, null).run())
            assertEquals(SonarNetworkCheck.ONLINE, check(code, healthy).run())
        }
        assertEquals(ApiError.TLS_HINT, check(204, null, tls = true).run())
        assertEquals(ApiError.SERVER_RESPONSE_HINT, check(null, ProbeHttp.Reply(502)).run())
        assertEquals(SonarNetworkCheck.UNEXPECTED, check(204, ProbeHttp.Reply(200, false)).run())
        assertEquals(SonarNetworkCheck.UNEXPECTED, check(204, ProbeHttp.Reply(403)).run())
    }

    @Test fun noRequestsWhenOfflineOrDisabledEvenHalfwayThroughProbe() = runTest {
        var offline = true
        var routeMissing = false
        var requests = 0
        val checker = SonarNetworkCheck({ "https://try-sonar.ru/api" }, { offline }, { routeMissing }, { 1L }, { _, _ ->
            requests++
            offline = true
            ProbeHttp.Reply(204)
        })
        assertEquals(ApiError.OFFLINE_HINT, checker.run())
        offline = false; routeMissing = true
        assertEquals(ApiError.NO_NETWORK_HINT, checker.run())
        assertEquals(0, requests)
        routeMissing = false
        assertEquals(ApiError.OFFLINE_HINT, checker.run())
        assertEquals(1, requests)
    }

    @Test fun concurrentRequestsShareOnePairAndCacheExpiresOrChangesWithNetwork() = runTest {
        var network = 4L
        var clock = 0L
        val calls = mutableListOf<String>()
        val hold = CompletableDeferred<Unit>()
        val checker = SonarNetworkCheck({ "https://try-sonar.ru/api" }, { false }, { false }, { network }, { url, isHealth ->
            calls += url
            if (!isHealth) hold.await()
            if (isHealth) healthy else ProbeHttp.Reply(204)
        }, { clock })
        val first = async { checker.run() }
        val second = async { checker.run() }
        hold.complete(Unit)
        assertEquals(SonarNetworkCheck.ONLINE, first.await())
        assertEquals(SonarNetworkCheck.ONLINE, second.await())
        assertEquals(listOf(ProbeHttp.CONTROL, "https://try-sonar.ru/api/health"), calls)
        network++
        checker.run()
        assertEquals(4, calls.size)
        clock += 16_000
        checker.run()
        assertEquals(6, calls.size)
    }

    @Test fun changedRouteCannotBorrowAProbeFromOldNetwork() = runTest {
        var network = 1L
        val seen = mutableListOf<String>()
        val checker = SonarNetworkCheck({ "https://try-sonar.ru/api" }, { false }, { false }, { network }, { url, _ ->
            seen += url
            network++
            ProbeHttp.Reply(204)
        })
        assertEquals(SonarNetworkCheck.RETRY, checker.run())
        assertEquals(listOf(ProbeHttp.CONTROL), seen)
    }

    @Test fun truncatedHealthBodyPreservesHttpStatusAndCannotImplicateVpn() = runBlocking {
        OfflineFlag.set(false)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true}""")
                .onResponseBody(SocketEffect.CloseSocket()).build())
            val checker = SonarNetworkCheck({ "https://try-sonar.ru/api" }, { false }, { false }, { 1L }, { _, isHealth ->
                if (!isHealth) ProbeHttp.Reply(204) else ProbeHttp.get(server.url("/health").toString(), true)
                    .also { assertEquals(ProbeHttp.Reply(200, false), it) }
            })
            assertEquals(SonarNetworkCheck.UNEXPECTED, checker.run())
        }
    }

    @Test fun cancellingInFlightProbeNeverPublishesAnHttpOrTransportResult() = runBlocking {
        OfflineFlag.set(false)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true}""")
                .bodyDelay(200, java.util.concurrent.TimeUnit.MILLISECONDS).build())
            val result = async(kotlinx.coroutines.Dispatchers.IO) { ProbeHttp.get(server.url("/health").toString(), true) }
            assertTrue(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) != null)
            result.cancel()
            result.join()
            assertTrue(result.isCancelled)
        }
    }

    @Test fun transportDoesNotFollowRedirectsOrReplayCookiesAndRejectsCaptiveHtml() = runBlocking {
        OfflineFlag.set(false)
        assertTrue(Http.client.dispatcher === ProbeHttp.client.dispatcher)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", server.url("/secret").toString())
                .addHeader("Set-Cookie", "probe=do-not-replay").build())
            assertEquals(302, ProbeHttp.get(server.url("/probe").toString(), false).code)
            assertEquals(1, server.requestCount)
            val first = server.takeRequest()
            assertNull(first.headers["Authorization"])
            assertNull(first.headers["Cookie"])
            assertNull(first.headers["Referer"])
            server.enqueue(MockResponse.Builder().code(200).body("<html>sign in</html>").build())
            assertFalse(ProbeHttp.get(server.url("/health").toString(), true).healthy)
            assertNull(server.takeRequest().headers["Cookie"])
            server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true}""").build())
            assertTrue(ProbeHttp.get(server.url("/health").toString(), true).healthy)
        }
    }
}
