package com.smartmanager.installments.data.access

import com.smartmanager.installments.core.access.AccessApi
import com.smartmanager.installments.core.access.AccessApiError
import com.smartmanager.installments.core.access.AccessResult
import com.smartmanager.installments.data.repo.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class GateError { BAD_EMAIL, INVALID_CODE, TOO_SOON, NETWORK, UNAVAILABLE, OTHER }

data class GateUi(val codeSent: Boolean = false, val email: String = "", val busy: Boolean = false, val error: GateError? = null, val verified: Boolean = false, val resendAtElapsedMs: Long = 0L)

/**
 * First-launch e-mail verification (existing passwordless OTP of the activation backend). It verifies ownership of the address and stores the
 * session exactly where the normal sign-in keeps it, but it does NOT register an installation, so it never starts the free trial and never
 * counts as a business: the trial (and the welcome offer) start only when the owner chooses to start the real business.
 */
class EmailGate(
    private val api: AccessApi,
    private val secrets: SecretStore,
    private val language: () -> String,
    private val elapsed: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _state = MutableStateFlow(GateUi(verified = !secrets.get(AccessKeys.TOKEN).isNullOrEmpty()))
    val state: StateFlow<GateUi> = _state.asStateFlow()

    /** Reads the stored session (and keeps the screen state in step with it: after signing out, no stale "verified" or code-sent state is left over). */
    fun isVerified(): Boolean {
        val v = !secrets.get(AccessKeys.TOKEN).isNullOrEmpty()
        val s = _state.value
        if (v != s.verified || (!v && (s.codeSent || s.error != null))) _state.value = s.copy(verified = v, codeSent = if (v) s.codeSent else false, error = null)
        return v
    }

    private fun fail(e: AccessApiError) = when (e) {
        AccessApiError.BAD_EMAIL -> GateError.BAD_EMAIL
        AccessApiError.INVALID_CODE -> GateError.INVALID_CODE
        AccessApiError.TOO_SOON, AccessApiError.RATE_LIMITED -> GateError.TOO_SOON
        AccessApiError.NETWORK -> GateError.NETWORK
        AccessApiError.EMAIL_NOT_CONFIGURED, AccessApiError.NOT_CONFIGURED -> GateError.UNAVAILABLE
        else -> GateError.OTHER
    }

    fun requestCode(email: String) {
        val e = email.trim()
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, error = null)
        scope.launch {
            _state.value = when (val r = api.requestCode(e)) {
                is AccessResult.Ok -> _state.value.copy(busy = false, codeSent = true, email = e, resendAtElapsedMs = elapsed() + RESEND_MS)
                is AccessResult.Err -> _state.value.copy(busy = false, error = fail(r.error))
            }
        }
    }

    fun verify(code: String, marketingOptIn: Boolean) {
        val s = _state.value
        if (s.busy || !s.codeSent) return
        _state.value = s.copy(busy = true, error = null)
        scope.launch {
            _state.value = when (val r = api.verifyEmail(s.email, code.trim(), marketingOptIn, language())) {
                is AccessResult.Ok -> {
                    secrets.put(AccessKeys.TOKEN, r.value.token); secrets.put(AccessKeys.EMAIL, r.value.email)
                    secrets.put(AccessKeys.LINKED, ""); secrets.put(AccessKeys.PROMO_ACTIVATED, "")
                    _state.value.copy(busy = false, verified = true, error = null)
                }
                is AccessResult.Err -> _state.value.copy(busy = false, error = fail(r.error))
            }
        }
    }

    fun changeEmail() { _state.value = _state.value.copy(codeSent = false, error = null) }
    fun resendRemainingMs(): Long = (_state.value.resendAtElapsedMs - elapsed()).coerceAtLeast(0)

    companion object { const val RESEND_MS = 60_000L }
}
