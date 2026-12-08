package com.folzy.sonar.features.settings

import com.folzy.sonar.core.account.AccountDevice
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.AccountValidation
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.DevicePlatform
import com.folzy.sonar.features.account.RegisterFields
import com.folzy.sonar.features.account.Translate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import org.junit.Test

class AccountSettingsLogicTest {
    private val plain: Translate = { key, params -> params.entries.fold(key) { text, (name, value) -> text.replace("{$name}", value) } }

    private fun user(hasPassword: Boolean = true, telegram: AccountUser.Telegram? = null, number: Int? = 42) = AccountUser(
        id = "u1", login = "ann", username = "ann_s", displayName = "Ann", number = number, telegram = telegram, hasPassword = hasPassword,
    )

    private fun device(
        id: String = "d1",
        name: String = "Pixel",
        current: Boolean = false,
        lastSeenAt: Long = 0,
        appVersion: String? = null,
        os: String? = null,
    ) = AccountDevice(
        id = id, name = name, platform = DevicePlatform.Android, os = os, appVersion = appVersion,
        createdAt = 0, lastSeenAt = lastSeenAt, current = current,
    )

    // --- ошибки

    @Test
    fun unauthorizedMeansSessionEndedNotWrongPassword() {
        assertEquals(AccountSettingsText.SESSION_ENDED, AccountSettingsText.errorText(ApiError(401, "unauthorized", "x"), plain))
    }

    @Test
    fun otherErrorsGoThroughAuthGateTexts() {
        val offline = AccountSettingsText.errorText(ApiError.network("таймаут"), plain)
        assertTrue(offline.isNotBlank())
        assertEquals("Логин занят", AccountSettingsText.errorText(ApiError(409, "login_taken", "Логин занят"), plain))
    }

    @Test
    fun cancellationIsNotSwallowed() {
        assertFailsWith<CancellationException> { AccountSettingsText.errorText(CancellationException("стоп"), plain) }
    }

    @Test
    fun revokeTooNewGetsTwentyFourHoursExplanation() {
        val error = ApiError(403, ApiError.SESSION_TOO_NEW_CODE, "x")
        assertEquals(AccountSettingsText.TOO_NEW, AccountSettingsText.revokeErrorText(error, plain))
        assertEquals(AccountSettingsText.SESSION_ENDED, AccountSettingsText.revokeErrorText(ApiError(401, "unauthorized", "x"), plain))
    }

    // --- карточка и безопасность

    @Test
    fun accountCardTexts() {
        val signed = user()
        assertEquals("@ann_s", AccountSettingsText.accountTitle(signed))
        assertEquals("Логин: ann", AccountSettingsText.accountSubtitle(signed, plain))
        assertEquals("#42", AccountSettingsText.accountNumber(signed))
        assertNull(AccountSettingsText.accountNumber(user(number = null)))
    }

    @Test
    fun passwordTextsDependOnHavingPassword() {
        assertEquals("Сменить пароль", AccountSettingsText.passwordButton(user(hasPassword = true)))
        assertEquals("Задать пароль", AccountSettingsText.passwordButton(user(hasPassword = false)))
        assertNull(AccountSettingsText.passwordFooter(user(hasPassword = true)))
        assertEquals(AccountSettingsText.NO_PASSWORD_YET, AccountSettingsText.passwordFooter(user(hasPassword = false)))
    }

    @Test
    fun telegramCannotBeUnlinkedWithoutPassword() {
        val linked = AccountUser.Telegram(id = 1, username = "ann")
        assertEquals(AccountSettingsText.PASSWORD_REQUIRED_FOR_UNLINK, AccountSettingsText.telegramFooter(user(hasPassword = false, telegram = linked)))
        assertNull(AccountSettingsText.telegramFooter(user(hasPassword = true, telegram = linked)))
        assertNull(AccountSettingsText.telegramFooter(user(hasPassword = false, telegram = null)))
        assertTrue(AccountSettingsText.canUnlinkTelegram(user(hasPassword = true), busy = false))
        assertFalse(AccountSettingsText.canUnlinkTelegram(user(hasPassword = true), busy = true))
        assertFalse(AccountSettingsText.canUnlinkTelegram(user(hasPassword = false), busy = false))
    }

    @Test
    fun telegramTitleFallsBackWhenNoNick() {
        assertEquals("@ann", AccountSettingsText.telegramTitle(AccountUser.Telegram(1, "ann")))
        assertEquals("Привязан", AccountSettingsText.telegramTitle(AccountUser.Telegram(1, null)))
    }

    // --- форма пароля

    @Test
    fun passwordFormProblemsAppearOnlyAfterInput() {
        assertNull(PasswordForm().newProblem)
        assertNull(PasswordForm().repeatProblem)
        assertEquals(AccountValidation.PASSWORD_LENGTH_PROBLEM, PasswordForm(new = "short").newProblem)
        assertNull(PasswordForm(new = "long-enough").newProblem)
        assertEquals(RegisterFields.PASSWORDS_DIFFER, PasswordForm(new = "long-enough", repeat = "other").repeatProblem)
        assertNull(PasswordForm(new = "long-enough", repeat = "long-enough").repeatProblem)
    }

    @Test
    fun passwordFormSaveRules() {
        val ok = PasswordForm(old = "old-password", new = "new-password", repeat = "new-password")
        assertTrue(ok.canSave(busy = false))
        assertFalse(ok.canSave(busy = true))
        assertFalse(ok.copy(old = "").canSave(busy = false), "нужен текущий пароль")
        assertFalse(ok.copy(new = "short", repeat = "short").canSave(busy = false))
        assertFalse(ok.copy(repeat = "different-pass").canSave(busy = false))
        assertEquals("old-password", ok.oldForRequest)
    }

    @Test
    fun passwordFormWithoutPasswordSkipsOldOne() {
        val first = PasswordForm(hasPassword = false, new = "new-password", repeat = "new-password")
        assertTrue(first.canSave(busy = false))
        assertNull(first.oldForRequest)
    }

    // --- устройства

    @Test
    fun agoPicksUnitByElapsedTime() {
        val now = 10L * 24 * 3600 * 1000
        assertEquals("только что", DeviceText.ago(now - 30_000, now, plain))
        assertEquals("только что", DeviceText.ago(now + 5_000, now, plain), "часы устройства впереди — не минус")
        assertEquals("5 мин назад", DeviceText.ago(now - 5 * 60_000, now, plain))
        assertEquals("3 ч назад", DeviceText.ago(now - 3 * 3600_000L, now, plain))
        assertEquals("2 дн назад", DeviceText.ago(now - 2 * 24 * 3600_000L, now, plain))
    }

    @Test
    fun subtitleJoinsSeenVersionAndOs() {
        val now = 1_000_000_000L
        val here = device(current = true, appVersion = "1.2", os = "Android 15")
        assertEquals("Сейчас здесь · Sonar 1.2 · Android 15", DeviceText.subtitle(here, now, plain))
        val other = device(lastSeenAt = now - 10 * 60_000, os = "")
        assertEquals("10 мин назад", DeviceText.subtitle(other, now, plain))
    }

    @Test
    fun splitPutsCurrentDeviceApart() {
        val here = device(id = "a", current = true)
        val other = device(id = "b")
        val third = device(id = "c")
        assertEquals(here to listOf(other, third), DeviceText.split(listOf(other, here, third)))
        assertEquals(null to listOf(other), DeviceText.split(listOf(other)))
    }

    @Test
    fun revokeLabelsAndTexts() {
        val here = device(current = true, name = "Мой Pixel")
        val other = device(name = "ПК")
        assertEquals("Выйти из аккаунта", DeviceText.revokeLabel(here))
        assertEquals("Выйти на устройстве", DeviceText.revokeLabel(other))
        assertEquals("Выйти на «ПК»?", DeviceText.revokeTitle(other, plain))
        assertEquals("Придётся войти заново.", DeviceText.revokeMessage(here))
        assertEquals("На этом устройстве придётся войти заново.", DeviceText.revokeMessage(other))
    }

    @Test
    fun revokingOthersWaitsForTwentyFourHours() {
        val here = device(current = true)
        val other = device()
        assertTrue(DeviceText.canRevoke(here, canRevokeOthers = false))
        assertFalse(DeviceText.canRevoke(other, canRevokeOthers = false))
        assertTrue(DeviceText.canRevoke(other, canRevokeOthers = true))
        assertNull(DeviceText.revokeNote(here, canRevokeOthers = false))
        assertEquals(AccountSettingsText.TOO_NEW, DeviceText.revokeNote(other, canRevokeOthers = false))
        assertNull(DeviceText.revokeNote(other, canRevokeOthers = true))
        assertEquals(AccountSettingsText.TOO_NEW, DeviceText.othersFooter(canRevokeOthers = false))
        assertNull(DeviceText.othersFooter(canRevokeOthers = true))
    }

    @Test
    fun cleanNameTrimsAndDropsEmpty() {
        assertEquals("Pixel", DeviceText.cleanName("  Pixel \n"))
        assertNull(DeviceText.cleanName("   "))
        assertNull(DeviceText.cleanName(""))
    }
}
