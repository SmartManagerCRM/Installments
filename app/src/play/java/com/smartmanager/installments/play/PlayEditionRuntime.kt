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
import com.smartmanager.billing.SubscriptionConfig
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The Google Play SUBSCRIPTION edition. Nothing here touches the offline license system. */
class PlayEditionRuntime(private val context: Context) : EditionRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val manager = SubscriptionManager(
        context,
        SubscriptionConfig(
            packageName = context.packageName,
            productId = BuildConfig.PLAY_PRODUCT_ID,
            backendUrl = BuildConfig.PLAY_BACKEND_URL.ifBlank { null },
            playPublicKeyBase64 = BuildConfig.PLAY_LICENSE_KEY.ifBlank { null },
            entitlementKeys = loadEntitlementKeys(context),
        ),
    )

    override val writesAllowed: StateFlow<Boolean> = manager.state.map { it.access.granted }.stateIn(scope, SharingStarted.Eagerly, false)
    override val writeGuard = WriteGuard { if (!writesAllowed.value) throw LedgerException(LedgerError.LICENSE_READ_ONLY) }

    override fun onResume() { scope.launch { manager.refresh() } }

    @Composable override fun settingsTitle(): String = stringResource(R.string.ps_settings_title)

    @Composable override fun SettingsSection() = SubscriptionSettings(manager, ::openManage)

    @Composable override fun Gate(shell: @Composable () -> Unit) {
        val s by manager.state.collectAsStateWithLifecycle()
        var readOnlyChosen by rememberSaveable { mutableStateOf(false) }
        val activity = LocalContext.current.findActivity()
        LaunchedEffect(Unit) { manager.refresh(); manager.loadOffers() } // refresh on launch (resume is handled by onResume)
        val actions = SubscriptionActions(
            onSubscribe = { activity?.let(manager::purchase) },
            onRestore = { scope.launch { manager.restore() } },
            onManage = ::openManage,
            onRetry = { scope.launch { manager.refresh(); manager.loadOffers() } },
            onReadOnly = { readOnlyChosen = true },
            onDismissMessage = manager::consumeMessage,
        )
        when {
            !s.ready -> Box(Modifier.fillMaxSize())
            s.access.granted || readOnlyChosen -> Column(Modifier.fillMaxSize()) {
                SubscriptionBanner(s, onSubscribe = { readOnlyChosen = false })
                Box(Modifier.weight(1f)) { shell() }
            }
            else -> LockedScreen(s, actions)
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
