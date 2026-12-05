package com.smartmanager.accounts

import android.app.Activity
import com.smartmanager.billing.AccountBridge
import com.smartmanager.billing.SecureStore
import com.smartmanager.installments.core.accounts.AccountApi
import com.smartmanager.installments.core.accounts.AccountError
import com.smartmanager.installments.core.accounts.AccountInfo
import com.smartmanager.installments.core.accounts.AccountValidation
import com.smartmanager.installments.core.accounts.ApiResult
import com.smartmanager.installments.core.accounts.SessionInfo
import com.smartmanager.installments.core.subscription.VerifyOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/** One-shot confirmations for the UI. */
enum class AccountNotice { VERIFICATION_SENT, RESET_SENT, PASSWORD_CHANGED, SIGNED_OUT, ACCOUNT_DELETED, GOOGLE_CANCELLED, NO_GOOGLE_ACCOUNT }

data class AccountUiState(
    val account: AccountInfo? = null,
    val busy: Boolean = false,
    val error: AccountError? = null,
    val retryAfterSeconds: Int? = null,
    val notice: AccountNotice? = null,
    /** E-mail whose verification code the person must type next (after sign-up, or when signing in with an unverified address). */
    val awaitingCodeFor: String? = null,
    /** E-mail whose password-reset code was sent. */
    val resetFor: String? = null,
)

/**
 * Optional SmartManager account: "Sign in with Google" or e-mail + password (verified by a code, password reset by a code).
 * The session token lives in the Android-Keystore-encrypted store. The app works fully without an account; the account only lets a
 * Google Play subscription follow the person to another phone or Google account ([AccountBridge]).
 */
class AccountManager(
    private val api: AccountApi,
    private val google: GoogleSignIn,
    private val store: SecureStore,
) : AccountBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(AccountUiState())
    val state: StateFlow<AccountUiState> = _state
    val googleEnabled: Boolean get() = google.enabled && api.configured
    val available: Boolean get() = api.configured

    init {
        loadCached()
        if (token() != null) scope.launch { refreshMe() }
    }

    override val accountId: String? get() = _state.value.account?.id

    // ---------------------------------------------------------------- bridge used by the subscription logic
    override suspend fun linkPurchase(purchaseToken: String): Boolean {
        val t = token() ?: return false
        return when (val r = withContext(Dispatchers.IO) { api.linkPurchase(t, purchaseToken) }) {
            is ApiResult.Ok -> true
            is ApiResult.Err -> { if (r.error == AccountError.UNAUTHORIZED) endSessionLocally(); false }
        }
    }

    override suspend fun entitlement(): VerifyOutcome {
        val t = token() ?: return VerifyOutcome.Unavailable
        val r = withContext(Dispatchers.IO) { api.entitlement(t) }
        // A 401 comes back as Unavailable from the API; check the session so a revoked session signs this phone out.
        if (r == VerifyOutcome.Unavailable) scope.launch { refreshMe() }
        return r
    }

    // ---------------------------------------------------------------- sign in / up
    suspend fun signInWithGoogle(activity: Activity) = busy {
        when (val g = google.getIdToken(activity)) {
            is GoogleResult.Token -> finishSession(withContext(Dispatchers.IO) { api.google(g.idToken, g.nonce) })
            GoogleResult.Cancelled -> _state.update { it.copy(notice = AccountNotice.GOOGLE_CANCELLED) }
            GoogleResult.NoAccount -> _state.update { it.copy(notice = AccountNotice.NO_GOOGLE_ACCOUNT) }
            is GoogleResult.Failed -> _state.update { it.copy(error = AccountError.GOOGLE_REJECTED) }
        }
    }

    suspend fun register(email: String, password: String) = busy {
        val e = AccountValidation.normalizeEmail(email)
        val problem = AccountValidation.emailProblem(e) ?: AccountValidation.passwordProblem(password)
        if (problem != null) { _state.update { it.copy(error = problem) }; return@busy }
        when (val r = withContext(Dispatchers.IO) { api.register(e, password) }) {
            is ApiResult.Ok -> _state.update { it.copy(awaitingCodeFor = e, notice = AccountNotice.VERIFICATION_SENT) }
            is ApiResult.Err -> fail(r)
        }
    }

    suspend fun verifyEmail(code: String) = busy {
        val e = _state.value.awaitingCodeFor ?: return@busy
        finishSession(withContext(Dispatchers.IO) { api.verifyEmail(e, code.trim()) })
    }

    suspend fun login(email: String, password: String) = busy {
        val e = AccountValidation.normalizeEmail(email)
        if (AccountValidation.emailProblem(e) != null) { _state.update { it.copy(error = AccountError.BAD_EMAIL) }; return@busy }
        when (val r = withContext(Dispatchers.IO) { api.login(e, password) }) {
            is ApiResult.Ok -> finishSession(r)
            is ApiResult.Err -> {
                // the backend has just e-mailed a new code: go straight to the code step
                if (r.error == AccountError.EMAIL_NOT_VERIFIED) _state.update { it.copy(awaitingCodeFor = e, error = r.error) } else fail(r)
            }
        }
    }

    suspend fun forgotPassword(email: String) = busy {
        val e = AccountValidation.normalizeEmail(email)
        if (AccountValidation.emailProblem(e) != null) { _state.update { it.copy(error = AccountError.BAD_EMAIL) }; return@busy }
        when (val r = withContext(Dispatchers.IO) { api.forgot(e) }) {
            is ApiResult.Ok -> _state.update { it.copy(resetFor = e, notice = AccountNotice.RESET_SENT) }
            is ApiResult.Err -> fail(r)
        }
    }

    suspend fun resetPassword(code: String, newPassword: String) = busy {
        val e = _state.value.resetFor ?: return@busy
        AccountValidation.passwordProblem(newPassword)?.let { p -> _state.update { it.copy(error = p) }; return@busy }
        when (val r = withContext(Dispatchers.IO) { api.reset(e, code.trim(), newPassword) }) {
            is ApiResult.Ok -> _state.update { it.copy(resetFor = null, notice = AccountNotice.PASSWORD_CHANGED) }
            is ApiResult.Err -> fail(r)
        }
    }

    suspend fun signOut() = busy {
        token()?.let { t -> withContext(Dispatchers.IO) { api.logout(t) } } // best effort: the local sign-out always happens
        endSessionLocally(AccountNotice.SIGNED_OUT)
    }

    /** Deletes the account on the server (e-mail, sign-in methods, linked subscription references, devices). Does not cancel the Google Play subscription. */
    suspend fun deleteAccount() = busy {
        val t = token() ?: return@busy
        when (val r = withContext(Dispatchers.IO) { api.delete(t) }) {
            is ApiResult.Ok -> endSessionLocally(AccountNotice.ACCOUNT_DELETED)
            is ApiResult.Err -> if (r.error == AccountError.UNAUTHORIZED) endSessionLocally(AccountNotice.ACCOUNT_DELETED) else fail(r)
        }
    }

    fun dismiss() { _state.update { it.copy(error = null, retryAfterSeconds = null, notice = null) } }
    /** Back out of the code steps (wrong e-mail typed ...). */
    fun cancelSteps() { _state.update { it.copy(awaitingCodeFor = null, resetFor = null, error = null, notice = null) } }

    // ---------------------------------------------------------------- internals
    private suspend fun refreshMe() {
        val t = token() ?: return
        when (val r = withContext(Dispatchers.IO) { api.me(t) }) {
            is ApiResult.Ok -> { store.put(K_ACCOUNT, encode(r.value)); _state.update { it.copy(account = r.value) } }
            is ApiResult.Err -> if (r.error == AccountError.UNAUTHORIZED) endSessionLocally() // signed out elsewhere (or password reset): sign out here too
        }
    }

    private fun finishSession(r: ApiResult<SessionInfo>) {
        when (r) {
            is ApiResult.Ok -> {
                store.put(K_TOKEN, r.value.token); store.put(K_ACCOUNT, encode(r.value.account))
                _state.update { AccountUiState(account = r.value.account) }
            }
            is ApiResult.Err -> fail(r)
        }
    }

    private fun fail(r: ApiResult.Err) { _state.update { it.copy(error = r.error, retryAfterSeconds = r.retryAfterSeconds) } }

    private fun endSessionLocally(notice: AccountNotice? = null) {
        store.remove(K_TOKEN); store.remove(K_ACCOUNT)
        _state.update { AccountUiState(notice = notice) }
    }

    private suspend fun busy(block: suspend () -> Unit) {
        _state.update { it.copy(busy = true, error = null, notice = null) }
        try { block() } finally { _state.update { it.copy(busy = false) } }
    }

    private fun token(): String? = store.get(K_TOKEN)
    private fun loadCached() {
        val a = store.get(K_ACCOUNT)?.let(::decode)
        if (a != null && token() != null) _state.update { it.copy(account = a) }
    }
    private fun encode(a: AccountInfo) = listOf(a.id, a.email, a.emailVerified, a.hasPassword, a.google).joinToString("\u001f")
    private fun decode(s: String): AccountInfo? = s.split("\u001f").takeIf { it.size == 5 }?.let { AccountInfo(it[0], it[1], it[2].toBoolean(), it[3].toBoolean(), it[4].toBoolean()) }

    companion object {
        private const val K_TOKEN = "account_session"
        private const val K_ACCOUNT = "account_info"
        private const val K_DEVICE = "account_device_id"

        /** Random per-installation id sent at sign-in (the backend limits how many devices stay signed in). Not a hardware identifier. */
        fun deviceId(store: SecureStore): String = store.get(K_DEVICE) ?: ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }.also { store.put(K_DEVICE, it) }
    }
}
