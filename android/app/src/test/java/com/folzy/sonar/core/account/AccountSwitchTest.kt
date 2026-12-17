package com.folzy.sonar.core.account

import kotlin.test.assertEquals
import org.junit.Test

// Что делать с очередью и снимками при смене аккаунта (docs/RELIABILITY_7.md п.7).
class AccountSwitchTest {
    @Test
    fun fromLocalToUserAdoptsQueue() {
        assertEquals(AccountSwitch.Action.ADOPT, AccountSwitch.decide(null, "u1"))
        assertEquals(AccountSwitch.Action.ADOPT, AccountSwitch.decide(AccountSwitch.LOCAL, "u1"))
    }

    @Test
    fun fromOneUserToAnotherErases() {
        assertEquals(AccountSwitch.Action.ERASE, AccountSwitch.decide("u1", "u2"))
    }

    @Test
    fun sameUserKeeps() {
        assertEquals(AccountSwitch.Action.KEEP, AccountSwitch.decide("u1", "u1"))
    }
}
