package com.smartmanager.installments.play

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.smartmanager.accounts.AccountNotice
import com.smartmanager.accounts.AccountUiState
import com.smartmanager.installments.R
import com.smartmanager.installments.core.accounts.AccountError
import com.smartmanager.installments.core.accounts.AccountInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

private fun actions(
    onGoogle: () -> Unit = {}, onRegister: (String, String) -> Unit = { _, _ -> }, onLogin: (String, String) -> Unit = { _, _ -> }, onVerify: (String) -> Unit = {},
    onForgot: (String) -> Unit = {}, onReset: (String, String) -> Unit = { _, _ -> }, onSignOut: () -> Unit = {}, onDelete: () -> Unit = {},
) = AccountActions(onGoogle, onRegister, onLogin, onVerify, onForgot, onReset, onSignOut, onDelete, {}, {})

private val ali = AccountInfo("acc_1", "ali@example.com", emailVerified = true, hasPassword = true, google = false)

@Config(sdk = [34], qualifiers = "en-rUS-w411dp-h891dp-xxhdpi")
class AccountSectionEnglishTests : PlayUiBase() {
    @Test fun googleButtonOnlyWhenConfigured() {
        show { AccountSection(AccountUiState(), googleEnabled = true, a = actions()) }
        rule.onNodeWithText(str(R.string.pa_google)).assertExists()
        shot("play-account-signed-out-en")
    }

    @Test fun googleButtonHiddenWithoutWebClientId() {
        show { AccountSection(AccountUiState(), googleEnabled = false, a = actions()) }
        rule.onNodeWithText(str(R.string.pa_google)).assertDoesNotExist()
        rule.onNodeWithText(str(R.string.pa_btn_signin)).assertExists()
    }

    @Test fun signInPassesTheTypedValues() {
        var got: Pair<String, String>? = null
        show { AccountSection(AccountUiState(), true, actions(onLogin = { e, p -> got = e to p })) }
        rule.onNodeWithText(str(R.string.pa_btn_signin)).assertIsNotEnabled()
        rule.onNodeWithText(str(R.string.pa_email)).performScrollTo().performTextInput("ali@example.com")
        rule.onNodeWithText(str(R.string.pa_password)).performScrollTo().performTextInput("correct horse battery")
        rule.onNodeWithText(str(R.string.pa_btn_signin)).performScrollTo().assertIsEnabled().performClick()
        assertEquals("ali@example.com" to "correct horse battery", got)
    }

    @Test fun createAccountAndForgotPasswordUseTheirOwnButtons() {
        var created: Pair<String, String>? = null; var forgot: String? = null
        show { AccountSection(AccountUiState(), true, actions(onRegister = { e, p -> created = e to p }, onForgot = { forgot = it })) }
        rule.onNodeWithText(str(R.string.pa_mode_create)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.pa_email)).performScrollTo().performTextInput("new@example.com")
        rule.onNodeWithText(str(R.string.pa_password)).performScrollTo().performTextInput("another long password")
        rule.onNodeWithText(str(R.string.pa_btn_create)).performScrollTo().performClick()
        assertEquals("new@example.com" to "another long password", created)
        rule.onNodeWithText(str(R.string.pa_mode_forgot)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.pa_password)).assertDoesNotExist()
        rule.onNodeWithText(str(R.string.pa_btn_send_code)).performScrollTo().performClick()
        assertEquals("new@example.com", forgot)
    }

    @Test fun verificationStepNeedsSixDigits() {
        var code: String? = null
        show { AccountSection(AccountUiState(awaitingCodeFor = "ali@example.com", notice = AccountNotice.VERIFICATION_SENT), true, actions(onVerify = { code = it })) }
        rule.onNodeWithText(str(R.string.pa_code_sent, "ali@example.com")).assertExists()
        rule.onNodeWithText(str(R.string.pa_note_verification_sent)).assertExists()
        rule.onNodeWithText(str(R.string.pa_btn_verify)).assertIsNotEnabled()
        rule.onNodeWithText(str(R.string.pa_code)).performScrollTo().performTextInput("12a3456")
        rule.onNodeWithText(str(R.string.pa_btn_verify)).performScrollTo().assertIsEnabled().performClick()
        assertEquals("123456", code)
    }

    @Test fun resetStepAsksForCodeAndNewPassword() {
        var reset: Pair<String, String>? = null
        show { AccountSection(AccountUiState(resetFor = "ali@example.com"), true, actions(onReset = { c, p -> reset = c to p })) }
        rule.onNodeWithText(str(R.string.pa_btn_change_password)).assertIsNotEnabled()
        rule.onNodeWithText(str(R.string.pa_code)).performScrollTo().performTextInput("654321")
        rule.onNodeWithText(str(R.string.pa_password_new)).performScrollTo().performTextInput("a brand new password")
        rule.onNodeWithText(str(R.string.pa_btn_change_password)).performScrollTo().assertIsEnabled().performClick()
        assertEquals("654321" to "a brand new password", reset)
    }

    @Test fun errorsAreExplainedInWords() {
        show { AccountSection(AccountUiState(error = AccountError.TOO_MANY_ATTEMPTS, retryAfterSeconds = 600), true, actions()) }
        rule.onNodeWithText(str(R.string.pa_err_too_many, 10)).assertExists()
    }

    @Test fun invalidCredentialsMessage() {
        show { AccountSection(AccountUiState(error = AccountError.INVALID_CREDENTIALS), true, actions()) }
        rule.onNodeWithText(str(R.string.pa_err_invalid_credentials)).assertExists()
    }

    @Test fun signedInShowsAccountAndConfirmsDeletion() {
        var deleted = 0; var out = 0
        show { AccountSection(AccountUiState(account = ali), true, actions(onDelete = { deleted++ }, onSignOut = { out++ })) }
        rule.onNodeWithText("ali@example.com").assertExists()
        rule.onNodeWithText(str(R.string.pa_provider_email)).assertExists()
        rule.onNodeWithText(str(R.string.pa_linked_hint)).assertExists()
        rule.onNodeWithText(str(R.string.pa_sign_out)).performScrollTo().performClick(); assertEquals(1, out)
        rule.onNodeWithText(str(R.string.pa_delete)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.pa_delete_text)).assertExists()
        rule.onNodeWithText(str(R.string.pa_cancel)).performClick(); assertEquals(0, deleted)
        rule.onNodeWithText(str(R.string.pa_delete)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.pa_delete_confirm)).performClick(); assertEquals(1, deleted)
    }

    @Test fun googleAndPasswordAccountSaysBoth() {
        show { AccountSection(AccountUiState(account = ali.copy(google = true)), true, actions()) }
        rule.onNodeWithText(str(R.string.pa_provider_both)).assertExists()
    }
}

@Config(sdk = [34], qualifiers = "ar-rTN-w411dp-h891dp-xxhdpi")
class AccountSectionArabicTests : PlayUiBase() {
    @Test fun arabicSignInFormRenders() {
        show("ar") { AccountSection(AccountUiState(), true, actions()) }
        rule.onNodeWithText(str(R.string.pa_google)).assertExists()
        rule.onNodeWithText(str(R.string.pa_btn_signin)).assertExists()
        shot("play-account-signed-out-ar")
    }
}
