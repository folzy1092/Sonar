package com.folzy.sonar.core.remote

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class WifiSocketFactoryTest {
    @Test
    fun wifiIsPickedEvenWhenCellularComesFirst() {
        val networks = listOf(NetworkOption(1, isWifi = false), NetworkOption(2, isWifi = true), NetworkOption(3, isWifi = true))

        assertEquals(2L, pickWifi(networks))
    }

    @Test
    fun noWifiMeansDefaultRoute() {
        assertNull(pickWifi(listOf(NetworkOption(1, isWifi = false))))
        assertNull(pickWifi(emptyList()))
    }
}
