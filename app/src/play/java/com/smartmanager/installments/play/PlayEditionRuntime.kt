package com.smartmanager.installments.play

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartmanager.accounts.AccountManager
import com.smartmanager.accounts.GoogleSignIn
import com.smartmanager.billing.KeystoreSecureStore
import com.smartmanager.billing.SubscriptionConfig
import com.smartmanager.installments.core.accounts.AccountApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import com.smartmanager.billing.SubscriptionManager
import com.smartmanager.installments.BuildConfig
import com.smartmanager.installments.EditionRuntime
import com.smartmanager.installments.R
import com.smartmanager.installments.core.licensing.PublicKeyRing
import com.smartmanager.installments.data.repo.LedgerError
import com.smartmanager.installments.data.repo.LedgerException
import com.smartmanager.installments.data.repo.WriteGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The Google Play SUBSCRIPTION edition. Nothing here touches the offline license system. */
class PlayEditionRuntime(private val context: Context) : EditionRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val secure = KeystoreSecureStore(context)
    private val entitlementKeys = loadEntitlementKeys(context)

    /** Optional SmartManager account (Google sign-in or e-mail). Needs the backend; without it the account UI is hidden. */
    val accounts = AccountManager(
        AccountApi(BuildConfig.PLAY_BACKEND_URL, AccountManager.deviceId(secure), context.packageName, setOf(BuildConfig.PLAY_PRODUCT_ID), entitlementKeys),
        GoogleSignIn(BuildConfig.GOOGLE_WEB_CLIENT_ID), secure,
    )

    val manager = SubscriptionManager(
        context,
        SubscriptionConfig(
            packageName = context.packageName,
            productId = BuildConfig.PLAY_PRODUCT_ID,
            backendUrl = BuildConfig.PLAY_BACKEND_URL.ifBlank { null },
            playPublicKeyBase64 = BuildConfig.PLAY_LICENSE_KEY.ifBlank { null },
            entitlementKeys = entitlementKeys,
        ),
        store = secure, account = accounts,
    )

    init {
        // Signing in or out changes which subscription applies: re-check right away.
        scope.launch { accounts.state.map { it.account?.id }.distinctUntilChanged().drop(1).collect { manager.refresh() } }
    }

    /** Customers who already own a paid SmartManager license (website / direct version) can restore it with an e-mail code. */
    val restore = LicenseRestore(context, KeystoreSecureStore(context, "smi_play_license_restore", "smi_play_license_restore_key_v1"))

    override val writesAllowed: StateFlow<Boolean> = combine(manager.state.map { it.access.granted }, restore.granted) { play, licensed -> play || licensed }.stateIn(scope, SharingStarted.Eagerly, false)
    override val writeGuard = WriteGuard { if (!writesAllowed.value) throw LedgerException(LedgerError.LICENSE_READ_ONLY) }

    override fun onResume() { scope.launch { manager.refresh() }; restore.onResume() }

    override fun assistantIdentity() = restore.assistantIdentity()

    /** A paid SmartManager license (lifetime / term) is shown on its own page; a Google Play subscription keeps the subscription page exactly as it is. */
    @Composable private fun usesLicense(): Boolean {
        val s by manager.state.collectAsStateWithLifecycle()
        val licensed by restore.granted.collectAsStateWithLifecycle()
        return licensed && !s.access.granted
    }

    @Composable override fun settingsTitle(): String = stringResource(if (usesLicense()) R.string.pl_license_title else R.string.ps_settings_title)

    @Composable override fun SettingsSection() {
        if (usesLicense()) LicenseSettings(restore)
        else SubscriptionSettings(manager, ::openManage) { if (accounts.available) AccountPanel() }
    }

    @Composable private fun AccountPanel() {
        val st by accounts.state.collectAsStateWithLifecycle()
        val activity = LocalContext.current.findActivity()
        AccountSection(st, accounts.googleEnabled, AccountActions(
            onGoogle = { activity?.let { act -> scope.launch { accounts.signInWithGoogle(act) } } },
            onRegister = { e, p -> scope.launch { accounts.register(e, p) } },
            onLogin = { e, p -> scope.launch { accounts.login(e, p) } },
            onVerify = { c -> scope.launch { accounts.verifyEmail(c) } },
            onForgot = { e -> scope.launch { accounts.forgotPassword(e) } },
            onReset = { c, p -> scope.launch { accounts.resetPassword(c, p) } },
            onSignOut = { scope.launch { accounts.signOut() } },
            onDelete = { scope.launch { accounts.deleteAccount() } },
            onCancelSteps = accounts::cancelSteps, onDismiss = accounts::dismiss,
        ))
    }

    @Composable override fun Gate(shell: @Composable () -> Unit) {
        val s by manager.state.collectAsStateWithLifecycle()
        var readOnlyChosen by rememberSaveable { mutableStateOf(false) }
        var showAccount by rememberSaveable { mutableStateOf(false) }
        var showRestore by rememberSaveable { mutableStateOf(false) }
        val licensed by restore.granted.collectAsStateWithLifecycle()
        val activity = LocalContext.current.findActivity()
        LaunchedEffect(Unit) { manager.refresh(); manager.loadOffers() } // refresh on launch (resume is handled by onResume)
        val actions = SubscriptionActions(
            onSubscribe = { activity?.let(manager::purchase) },
            onRestore = { scope.launch { manager.restore() } },
            onManage = ::openManage,
            onRetry = { scope.launch { manager.refresh(); manager.loadOffers() } },
            onReadOnly = { readOnlyChosen = true },
            onDismissMessage = manager::consumeMessage,
            onSelectPlan = manager::selectPlan,
        )
        when {
            !s.ready -> Box(Modifier.fillMaxSize())
            showAccount && !s.access.granted && !licensed -> AccountFullScreen(onBack = { showAccount = false }) { AccountPanel() }
            showRestore && !licensed -> LicenseRestoreScreen(restore, onBack = { showRestore = false })
            s.access.granted || licensed || readOnlyChosen -> Column(Modifier.fillMaxSize()) {
                if (!licensed || s.access.granted) SubscriptionBanner(s, onSubscribe = { readOnlyChosen = false })
                Box(Modifier.weight(1f)) { shell() }
            }
            else -> LockedScreen(s, actions, onAccount = if (accounts.available) ({ showAccount = true }) else null, onRestoreLicense = if (restore.available) ({ showRestore = true }) else null)
        }
    }

    private fun openManage() {
        val url = SubscriptionManager.manageUrl(context.packageName, BuildConfig.PLAY_PRODUCT_ID)
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private companion object {
        fun loadEntitlementKeys(context: Context): PublicKeyRing {
            val id = context.resources.getIdentifier("entitlement_public_key", "raw", context.packageName)
            val pem = if (id != 0) context.resources.openRawResource(id).bufferedReader().use { it.readText() } else ""
            // A placeholder / malformed key is skipped: it simply verifies nothing (the on-device check is then used).
            return runCatching { PublicKeyRing.fromPems(listOf(pem)) }.getOrElse { PublicKeyRing(emptyMap()) }
        }
    }
}

private tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
