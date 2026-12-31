package com.smartmanager.installments.data.access

import android.util.Base64
import com.smartmanager.installments.core.access.AccessApi
import com.smartmanager.installments.core.access.AccessApiError
import com.smartmanager.installments.core.access.AccessDecision
import com.smartmanager.installments.core.access.AccessEntitlement
import com.smartmanager.installments.core.access.AccessEnvelope
import com.smartmanager.installments.core.access.AccessPolicy
import com.smartmanager.installments.core.access.AccessResult
import com.smartmanager.installments.core.access.AccessState
import com.smartmanager.installments.core.access.AccessVerify
import com.smartmanager.installments.core.access.PlanInfo
import com.smartmanager.installments.core.access.Reminder
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.repo.SecretStore
import com.smartmanager.installments.util.AppClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import java.security.SecureRandom

enum class AccessMessage { CODE_SENT, SIGNED_IN, SIGNED_OUT, CODE_INVALID, BAD_EMAIL, TOO_SOON, NETWORK, PAYMENT_CONFIRMED, PAYMENT_PENDING, PAYMENT_FAILED, RESTORED, NOT_SIGNED_IN, PAYMENTS_UNAVAILABLE, EMAIL_UNAVAILABLE, ERROR, STATUS_REFRESHED, ACCOUNT_DELETED, DELETE_BILLING_FAILED }

data class AccessUi(
    val ready: Boolean = false,
    val decision: AccessDecision = AccessPolicy.decide(null, 0, null),
    val entitlement: AccessEntitlement? = null,
    /** Local fallback trial used only until the first successful registration with the server (offline-first). */
    val provisional: Boolean = false,
    val email: String? = null,
    val busy: Boolean = false,
    val codeSent: Boolean = false,
    val plans: List<PlanInfo> = emptyList(),
    val message: AccessMessage? = null,
    val pendingPayment: String? = null,
)

/** Storage keys shared with the first-launch e-mail gate (which verifies the e-mail before the business exists). */
object AccessKeys { const val TOKEN = "acc.token"; const val EMAIL = "acc.email"; const val LINKED = "acc.linked"; const val PROMO_ACTIVATED = "acc.promo.act"; const val WELCOME_SHOWN = "acc.promo.welcome." }

/** The customer's welcome offer as the app shows it. [fetchedElapsedMs] is the phone's monotonic clock at the fetch: the countdown never trusts the phone's date. */
data class PromoUi(val status: com.smartmanager.installments.core.access.PromoStatus? = null, val fetchedElapsedMs: Long = 0L, val showWelcome: Boolean = false) {
    val offer get() = status?.offer
}

/**
 * Account / trial / entitlement logic of the DIRECT edition (only created when a backend URL is configured).
 *
 *  - Business data never leaves the phone: the only data sent is installation id, a random device key, app version, e-mail (sign-in).
 *  - The legacy offline license is NOT handled here and is never touched; the UI consults it first.
 *  - Access never blocks viewing/exporting data: "not granted" only makes the app read-only (via the write guard).
 */
class AccessRuntime(
    private val api: AccessApi,
    private val secrets: SecretStore,
    private val clock: AppClock,
    private val keyRing: PublicKeyRing,
    private val productId: String,
    private val appVersion: String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val provisionalDays: Int = 7,
    /** Stable per-device value (Android ID of this app's signing key). New installs derive their device key from it so a reinstall on the same phone is recognised. */
    private val deviceSeed: () -> String? = { null },
) {
    private val _state = MutableStateFlow(AccessUi())
    val state: StateFlow<AccessUi> = _state.asStateFlow()
    private val _promo = MutableStateFlow(PromoUi())
    val promo: StateFlow<PromoUi> = _promo.asStateFlow()
    val granted: StateFlow<Boolean> = state.map { it.decision.granted }.stateIn(scope, SharingStarted.Eagerly, false)

    private val installationId: String by lazy { secrets.get(K_INST) ?: ("inst-" + randomId(12)).also { secrets.put(K_INST, it) } }
    // Existing installs keep the key they already registered with. New installs: a hash of the device seed (survives uninstall/reinstall), else random.
    private val deviceKey: String by lazy {
        secrets.get(K_KEY) ?: run {
            val seed = runCatching { deviceSeed() }.getOrNull()?.takeIf { it.length >= 8 && it != "9774d56d682e549c" }
            val k = if (seed != null) "dk-" + Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(("smi-device|$productId|$seed").toByteArray()), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING).take(40)
            else "dk-" + randomId(24)
            secrets.put(K_KEY, k); k
        }
    }
    private var lastSync = 0L

    init {
        // First decision is made SYNCHRONOUSLY so the UI is never left waiting (a blank screen). Any storage problem falls back to "ready, not granted".
        try {
            if (secrets.get(K_FIRST) == null) secrets.put(K_FIRST, clock.nowMillis().toString())
            recompute(ready = true)
        } catch (e: Exception) {
            _state.value = _state.value.copy(ready = true, provisional = true)
        }
        scope.launch {
            try { sync(force = true) } catch (e: Exception) { /* offline or server problem: keep what we have */ }
            while (true) { delay(60_000); try { recompute() } catch (e: Exception) { /* keep last state */ } }
        }
    }

    private fun randomId(bytes: Int) = Base64.encodeToString(ByteArray(bytes).also { SecureRandom().nextBytes(it) }, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun cached(): AccessEntitlement? = secrets.get(K_ENT)?.let { (AccessEnvelope.verify(it, keyRing, productId, installationId) as? AccessVerify.Ok)?.entitlement }

    private fun provisionalEntitlement(): AccessEntitlement {
        val first = secrets.get(K_FIRST)?.toLongOrNull() ?: clock.nowMillis()
        return AccessEntitlement("provisional", productId, installationId, null, "trial", "active", first, first + provisionalDays * 86_400_000L, 0, "provisional", first)
    }

    private fun recompute(ready: Boolean = _state.value.ready) {
        val now = clock.nowMillis()
        val last = secrets.get(K_SEEN)?.toLongOrNull()
        val real = cached()
        val ent = real ?: provisionalEntitlement()
        val d = AccessPolicy.decide(ent, now, last)
        secrets.put(K_SEEN, maxOf(now, last ?: 0L).toString())
        _state.value = _state.value.copy(ready = ready, decision = d, entitlement = real, provisional = real == null, email = secrets.get(K_EMAIL))
    }

    private fun accept(e: AccessEntitlement, raw: String) { secrets.put(K_ENT, raw); recompute() }

    /** Registers (first call starts the server-side trial) or refreshes the signed entitlement. Safe offline: failures change nothing. */
    suspend fun sync(force: Boolean = false): Boolean {
        if (!api.configured) return false
        val now = clock.nowMillis()
        if (!force && now - lastSync < 15 * 60_000) return true
        lastSync = now
        var reached = false
        when (val r = api.register(installationId, deviceKey, appVersion)) {
            is AccessResult.Ok -> { accept(r.value.first, r.value.second); reached = true }
            is AccessResult.Err -> {}
        }
        if (_state.value.plans.isEmpty()) (api.plans() as? AccessResult.Ok)?.let { _state.value = _state.value.copy(plans = it.value) }
        if (reached) try { syncPromo() } catch (e: Exception) { /* offers are optional: never break the trial/entitlement sync */ }
        return reached
    }

    /**
     * Welcome offer: needs a signed-in account whose installation is linked. The first time, the server is told that the real business trial is running
     * (that is when the countdown starts, on the server's clock); afterwards the status is just refreshed.
     */
    private suspend fun syncPromo() {
        val t = token() ?: run { _promo.value = PromoUi(); return }
        if (secrets.get(AccessKeys.LINKED) != "1") {
            // An account verified before this installation existed (first-launch gate): attach it, exactly like "Restore purchase" does.
            when (val r = api.restorePurchase(t, installationId)) {
                is AccessResult.Ok -> { accept(r.value.first, r.value.second); secrets.put(AccessKeys.LINKED, "1") }
                is AccessResult.Err -> { if (r.error == AccessApiError.UNAUTHORIZED) { secrets.put(AccessKeys.TOKEN, ""); secrets.put(AccessKeys.EMAIL, ""); recompute() }; return }
            }
        }
        val first = secrets.get(AccessKeys.PROMO_ACTIVATED) != "1"
        when (val r = if (first) api.activatePromotion(t, installationId) else api.promotionStatus(t)) {
            is AccessResult.Ok -> {
                if (first) secrets.put(AccessKeys.PROMO_ACTIVATED, "1")
                val st = r.value
                val seen = st.offer?.let { secrets.get(AccessKeys.WELCOME_SHOWN + it.entitlementId) == "1" } ?: true
                _promo.value = PromoUi(st, android.os.SystemClock.elapsedRealtime(), showWelcome = !seen)
            }
            is AccessResult.Err -> if (r.error == AccessApiError.UNAUTHORIZED) { secrets.put(AccessKeys.TOKEN, ""); secrets.put(AccessKeys.EMAIL, ""); _promo.value = PromoUi(); recompute() }
        }
    }

    /** The welcome pop-up is shown once per offer; dismissing it never affects eligibility. */
    fun dismissWelcome() {
        _promo.value.offer?.let { secrets.put(AccessKeys.WELCOME_SHOWN + it.entitlementId, "1") }
        _promo.value = _promo.value.copy(showWelcome = false)
    }
    fun showWelcomeAgain() { if (_promo.value.offer != null) _promo.value = _promo.value.copy(showWelcome = true) }

    /**
     * Pulls the latest signed entitlement right now. Used when the License / Account screen opens and by its "Refresh" button, so a license that
     * SmartManager activated for the signed-in e-mail (manual activation, payment on the website) shows up without waiting for the next app start.
     * [showResult] reports the outcome (updated / no connection); the silent form is for the automatic refresh on screen open.
     */
    fun refreshStatus(showResult: Boolean) = scope.launch {
        busy(true)
        val reached = try { sync(force = true) } catch (e: Exception) { false }
        busy(false)
        if (showResult) say(if (reached) AccessMessage.STATUS_REFRESHED else AccessMessage.NETWORK)
    }

    fun onResume() {
        scope.launch {
            recompute()
            val pending = _state.value.pendingPayment
            if (pending != null) pollPayment(pending, attempts = 1) else sync()
        }
    }

    private fun say(m: AccessMessage?) { _state.value = _state.value.copy(message = m) }
    fun dismissMessage() = say(null)
    private fun busy(b: Boolean) { _state.value = _state.value.copy(busy = b) }

    private fun mapError(e: AccessApiError) = when (e) {
        AccessApiError.NETWORK -> AccessMessage.NETWORK
        AccessApiError.INVALID_CODE -> AccessMessage.CODE_INVALID
        AccessApiError.BAD_EMAIL -> AccessMessage.BAD_EMAIL
        AccessApiError.TOO_SOON, AccessApiError.RATE_LIMITED -> AccessMessage.TOO_SOON
        AccessApiError.PAYMENTS_NOT_CONFIGURED -> AccessMessage.PAYMENTS_UNAVAILABLE
        AccessApiError.EMAIL_NOT_CONFIGURED -> AccessMessage.EMAIL_UNAVAILABLE
        AccessApiError.UNAUTHORIZED -> AccessMessage.NOT_SIGNED_IN
        else -> AccessMessage.ERROR
    }

    fun requestCode(email: String) = scope.launch {
        busy(true)
        when (val r = api.requestCode(email.trim())) {
            is AccessResult.Ok -> _state.value = _state.value.copy(codeSent = true, message = AccessMessage.CODE_SENT)
            is AccessResult.Err -> say(mapError(r.error))
        }
        busy(false)
    }

    fun verifyCode(email: String, code: String) = scope.launch {
        busy(true)
        when (val r = api.verifyCode(email.trim(), code.trim(), installationId, deviceKey)) {
            is AccessResult.Ok -> {
                secrets.put(K_TOKEN, r.value.token); secrets.put(K_EMAIL, r.value.email)
                secrets.put(AccessKeys.LINKED, "1"); secrets.put(AccessKeys.PROMO_ACTIVATED, "") // the server linked this installation: tell it about the real business trial next
                // Signing in only attaches the purchase side; local business data is never touched or replaced.
                _state.value = _state.value.copy(codeSent = false, message = AccessMessage.SIGNED_IN)
                sync(force = true)
            }
            is AccessResult.Err -> say(mapError(r.error))
        }
        busy(false)
    }

    fun cancelCode() { _state.value = _state.value.copy(codeSent = false) }

    /** Signs out of the account. [after] runs once the session is cleared (the UI uses it to go back to the first screen). Business data is never touched. */
    fun signOut(after: () -> Unit = {}) = scope.launch {
        secrets.get(K_TOKEN)?.let { api.signOut(it) }
        secrets.put(K_TOKEN, ""); secrets.put(K_EMAIL, ""); secrets.put(AccessKeys.LINKED, ""); secrets.put(AccessKeys.PROMO_ACTIVATED, "")
        _promo.value = PromoUi()
        recompute(); say(AccessMessage.SIGNED_OUT)
        after()
    }

    /**
     * Deletes the SmartManager account on the server (personal data removed, licenses revoked, recurring billing stopped) and forgets everything local that
     * belongs to it, including the cached license. The business data on the phone is never touched. If billing cannot be stopped nothing is deleted.
     */
    fun deleteAccount(after: () -> Unit = {}) = scope.launch {
        val t = token() ?: run { say(AccessMessage.NOT_SIGNED_IN); return@launch }
        busy(true)
        when (val r = api.deleteAccount(t)) {
            is AccessResult.Ok -> {
                secrets.put(K_TOKEN, ""); secrets.put(K_EMAIL, ""); secrets.put(AccessKeys.LINKED, ""); secrets.put(AccessKeys.PROMO_ACTIVATED, ""); secrets.put(K_ENT, "")
                _promo.value = PromoUi()
                recompute(); say(AccessMessage.ACCOUNT_DELETED); busy(false)
                after()
            }
            is AccessResult.Err -> { say(if (r.error == AccessApiError.CANCEL_FAILED) AccessMessage.DELETE_BILLING_FAILED else mapError(r.error)); busy(false) }
        }
    }

    private fun token(): String? = secrets.get(K_TOKEN)?.takeIf { it.isNotEmpty() }

    /** Hosted checkout in the external browser. [openUrl] is called with the provider's https URL; returning from the browser activates nothing. */
    fun upgrade(planId: String, openUrl: (String) -> Unit) = scope.launch {
        val t = token() ?: run { say(AccessMessage.NOT_SIGNED_IN); return@launch }
        busy(true)
        when (val r = api.checkout(t, planId)) {
            is AccessResult.Ok -> { _state.value = _state.value.copy(pendingPayment = r.value.paymentRef, message = AccessMessage.PAYMENT_PENDING); openUrl(r.value.checkoutUrl) }
            is AccessResult.Err -> say(mapError(r.error))
        }
        busy(false)
        _state.value.pendingPayment?.let { pollPayment(it, attempts = 24) }
    }

    private suspend fun pollPayment(ref: String, attempts: Int) {
        val t = token() ?: return
        repeat(attempts) { i ->
            when (val r = api.paymentStatus(t, ref)) {
                is AccessResult.Ok -> when (r.value) {
                    "succeeded" -> { _state.value = _state.value.copy(pendingPayment = null); sync(force = true); say(AccessMessage.PAYMENT_CONFIRMED); return }
                    "failed" -> { _state.value = _state.value.copy(pendingPayment = null); say(AccessMessage.PAYMENT_FAILED); return }
                }
                is AccessResult.Err -> {}
            }
            if (i < attempts - 1) delay(5_000)
        }
    }

    /** Restore PURCHASE (entitlements of the verified account). Never restores business data: that is Backup & Restore. */
    fun restorePurchase() = scope.launch {
        val t = token() ?: run { say(AccessMessage.NOT_SIGNED_IN); return@launch }
        busy(true)
        when (val r = api.restorePurchase(t, installationId)) {
            is AccessResult.Ok -> { accept(r.value.first, r.value.second); say(AccessMessage.RESTORED) }
            is AccessResult.Err -> say(mapError(r.error))
        }
        busy(false)
    }

    /** Credentials the AI assistant uses to identify this installation to the backend (same as for the trial). */
    fun assistantCredentials(): Pair<String, String> = installationId to deviceKey
    suspend fun registerNow() = sync(force = true)

    val reminder: Reminder get() = _state.value.decision.reminder
    val signedIn: Boolean get() = token() != null

    private companion object {
        const val K_INST = "acc.inst"; const val K_KEY = "acc.devkey"; const val K_ENT = "acc.ent"; const val K_TOKEN = AccessKeys.TOKEN
        const val K_EMAIL = AccessKeys.EMAIL; const val K_SEEN = "acc.seen"; const val K_FIRST = "acc.first"
    }
}

/** Explains in the UI why access is limited. */
fun AccessState.limited(): Boolean = this == AccessState.EXPIRED || this == AccessState.SUSPENDED || this == AccessState.REVOKED || this == AccessState.NONE
