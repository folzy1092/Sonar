package com.folzy.sonar.core.remote

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

// ПК из mDNS, ссылка из QR, список без повторов.

class RemotePCTest {
    @Test
    fun pcFromService() {
        val pc = RemotePC.fromService("Sonar (PC)", "192.168.1.5", 53120, mapOf("id" to "pc-1", "v" to "1", "name" to "Folzy-PC"))

        assertEquals("pc-1", pc?.id)
        assertEquals("Folzy-PC", pc?.name)
        assertEquals("192.168.1.5", pc?.host)
        assertEquals("Sonar", RemotePC.fromService("Sonar", "h", 53120, mapOf("id" to "pc-1"))?.name)
        assertNull(RemotePC.fromService("Sonar", "h", 53120, emptyMap()))
        assertNull(RemotePC.fromService("Sonar", "h", 53120, mapOf("id" to "pc-1", "v" to "2")))
        assertNull(RemotePC.fromService("Sonar", "h", 0, mapOf("id" to "pc-1")))
    }

    @Test
    fun txtBytesBecomeStrings() {
        assertEquals(mapOf("id" to "pc-1", "name" to "Дом"), txtOf(mapOf("id" to "pc-1".toByteArray(), "name" to "Дом".toByteArray(), "flag" to null)))
    }

    @Test
    fun listIsSortedAndUniqueById() {
        val list = listOf(
            RemotePC("b", "beta", "h1", 1),
            RemotePC("a", "Alpha", "h2", 1),
            RemotePC("a", "Alpha-cable", "h3", 1),
        ).uniqueSorted()

        assertEquals(listOf("a", "b"), list.map { it.id })
        assertEquals("Alpha", list.first().name)
    }

    @Test
    fun pairLink() {
        val link = RemotePairLink.parse("sonar://remote/pair?pc=pc-1&name=Folzy%20PC&host=192.168.1.5&port=53120&code=123456")

        assertNotNull(link)
        assertEquals("123456", link.code)
        assertEquals("pc-1", link.pc.id)
        assertEquals("Folzy PC", link.pc.name)
        assertEquals("192.168.1.5", link.pc.host)
        assertEquals(53120, link.pc.port)
    }

    @Test
    fun pairLinkAcceptsHostnamesAndIPv6WithoutMixingThePortOrPathIntoTheHost() {
        fun link(host: String) = RemotePairLink.parse("sonar://remote/pair?pc=test&host=$host&port=53120&code=123456")
        assertEquals("pc.local", link("pc.local")?.pc?.host)
        assertEquals("::1", link("%3A%3A1")?.pc?.host)
        assertEquals("[::1]", link("%5B%3A%3A1%5D")?.pc?.host)
        for (host in listOf("pc.local%2Fextra", "pc.local%3A80", "not%20a%20host", "%5Bbroken%5D")) {
            assertNull(link(host), host)
        }
    }

    @Test
    fun pairLinkRejectsBadLinks() {
        val bad = listOf(
            "sonar://remote/pair?pc=pc-1&host=h&port=53120&code=12345",
            "sonar://remote/pair?pc=pc-1&host=h&port=0&code=123456",
            "sonar://remote/pair?pc=pc-1&host=h&port=70000&code=123456",
            "sonar://remote/pair?host=h&port=53120&code=123456",
            "sonar://remote/pair?pc=pc-1&port=53120&code=123456",
            "sonar://remote/other?pc=pc-1&host=h&port=53120&code=123456",
            "https://remote/pair?pc=pc-1&host=h&port=53120&code=123456",
            "sonar://remote/pair?pc=pc-1",
            "not a link",
        )
        for (link in bad) assertNull(RemotePairLink.parse(link), link)
    }

    @Test
    fun pairLinkWithoutNameUsesHost() {
        assertEquals("10.0.0.2", RemotePairLink.parse("sonar://remote/pair?pc=pc-1&host=10.0.0.2&port=53120&code=000111")?.pc?.name)
    }
}
