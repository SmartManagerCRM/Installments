package com.smartmanager.installments.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.People
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.smartmanager.installments.AppContainer
import com.smartmanager.installments.data.demo.DemoSession
import com.smartmanager.installments.data.demo.EntryMode
import com.smartmanager.installments.ui.welcome.DemoActions
import com.smartmanager.installments.ui.welcome.DemoBar
import com.smartmanager.installments.ui.welcome.LocalDemoActions
import com.smartmanager.installments.ui.welcome.WelcomeScreen
import kotlinx.coroutines.launch
import com.smartmanager.installments.R
import com.smartmanager.installments.core.licensing.LicenseStatus
import com.smartmanager.installments.data.repo.AppSettings
import com.smartmanager.installments.ui.components.LocalContainer
import com.smartmanager.installments.ui.components.LocalSnack
import com.smartmanager.installments.ui.components.ProvideAppLocals
import com.smartmanager.installments.ui.access.AccessGate
import com.smartmanager.installments.ui.license.ActivationScreen
import com.smartmanager.installments.ui.navigation.AppNavHost
import com.smartmanager.installments.ui.navigation.Routes
import com.smartmanager.installments.ui.theme.Brand
import com.smartmanager.installments.ui.theme.SmartManagerTheme
import com.smartmanager.installments.util.Formatters

private val NOT_USABLE = setOf(
    LicenseStatus.NOT_ACTIVATED, LicenseStatus.MALFORMED, LicenseStatus.INVALID_SIGNATURE, LicenseStatus.WRONG_DEVICE,
    LicenseStatus.UNKNOWN_KEY, LicenseStatus.WRONG_PRODUCT, LicenseStatus.UNSUPPORTED_VERSION,
)

/** Entry point: first-launch welcome (Explore demo / Sign in), the demo shop, or the owner's real business. */
@Composable
fun AppRoot(container: AppContainer, windowSize: WindowSizeClass) {
    val session = container.session
    if (session == null) { RealRoot(container, windowSize); return }
    val mode by session.mode.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { session.resolveInitial() }
    SmartManagerTheme {
        container.updates?.let { com.smartmanager.installments.ui.update.UpdateDialog(it) }
        when (mode) {
            EntryMode.LOADING -> Box(Modifier.fillMaxSize().background(Brand.Background), contentAlignment = androidx.compose.ui.Alignment.Center) { androidx.compose.material3.CircularProgressIndicator() }
            EntryMode.WELCOME -> WelcomeScreen(onDemo = session::startDemo, onSignIn = session::startReal)
            EntryMode.VERIFY -> container.emailGate?.let { com.smartmanager.installments.ui.welcome.EmailGateScreen(it, onVerified = session::emailVerified, onBack = session::backToWelcome) }
            EntryMode.CHOOSE -> com.smartmanager.installments.ui.welcome.ChooseScreen(onDemo = session::chooseDemo, onBusiness = session::chooseReal)
            EntryMode.DEMO -> DemoRoot(session, windowSize)
            EntryMode.REAL -> RealRoot(container, windowSize, themed = false)
        }
    }
}

@Composable
private fun RealRoot(container: AppContainer, windowSize: WindowSizeClass, themed: Boolean = true) {
    if (themed) SmartManagerTheme { container.updates?.let { com.smartmanager.installments.ui.update.UpdateDialog(it) }; RealContent(container, windowSize) }
    else RealContent(container, windowSize)
}

@Composable
private fun RealContent(container: AppContainer, windowSize: WindowSizeClass) {
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val lic by container.license.state.collectAsStateWithLifecycle()
    val ready by container.license.ready.collectAsStateWithLifecycle()
    val lang = LocalConfiguration.current.locales[0].language
    val rates by com.smartmanager.installments.data.fx.RatesStore.get(androidx.compose.ui.platform.LocalContext.current).rates.collectAsStateWithLifecycle()
    val fmt = remember(lang, settings.dateFormat, settings.currency, settings.ledgerCurrency, rates) { Formatters(lang, settings.dateFormat, settings.ledgerCurrency, settings.currency, rates) }
    val snack = remember { SnackbarHostState() }
    var readOnlyChosen by rememberSaveable { mutableStateOf(false) }
    val edition = container.edition
    val editionWrites by (edition?.writesAllowed ?: remember { MutableStateFlow(true) }).collectAsStateWithLifecycle()
    val access = container.access
    val accessGranted by (access?.granted ?: remember { MutableStateFlow(false) }).collectAsStateWithLifecycle()
    var showLegacy by rememberSaveable { mutableStateOf(false) }
    // Coming from the welcome / verification screens (or back from signing out): pick up the account session the gate just stored.
    LaunchedEffect(Unit) { if (container.accessStarted) container.access?.onResume() }

    ProvideAppLocals(container, fmt, settings, readOnly = if (edition != null) !editionWrites else !(lic.allowsWrites || accessGranted)) {
        CompositionLocalProvider(LocalSnack provides snack) {
            when {
                edition != null -> edition.Gate { MainShell(windowSize, snack, licenseBanner = false) }
                !ready -> Box(Modifier.fillMaxSize().background(Brand.Background), contentAlignment = androidx.compose.ui.Alignment.Center) { androidx.compose.material3.CircularProgressIndicator() }
                // Accounts/trial are optional and only exist when a backend is configured. The legacy offline license always wins and is never bypassed.
                lic.status in NOT_USABLE && access != null && !showLegacy ->
                    AccessGate(access, onLegacyActivation = { showLegacy = true }) { MainShell(windowSize, snack, licenseBanner = false) }
                lic.status in NOT_USABLE && access != null -> ActivationScreen(onContinueReadOnly = { showLegacy = false })
                lic.status in NOT_USABLE && !readOnlyChosen -> ActivationScreen(onContinueReadOnly = { readOnlyChosen = true })
                else -> MainShell(windowSize, snack)
            }
        }
    }
}

/** The demo shop: the SAME screens, repositories and calculators as a real business, on its own database and its own container. */
@Composable
private fun DemoRoot(session: DemoSession, windowSize: WindowSizeClass) {
    val demo by session.demo.collectAsStateWithLifecycle()
    val failed by session.error.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { session.prepareDemo() }
    val container = demo
    if (container == null) {
        Box(Modifier.fillMaxSize().background(Brand.Background), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                if (failed) {
                    Text(stringResource(R.string.demo_failed), color = Brand.Red)
                    com.smartmanager.installments.ui.components.SecondaryButton(stringResource(R.string.demo_retry), { session.chooseDemo() }, Modifier.padding(top = 16.dp))
                    com.smartmanager.installments.ui.components.SecondaryButton(stringResource(R.string.demo_exit), { session.exitToWelcome() }, Modifier.padding(top = 8.dp))
                } else {
                    androidx.compose.material3.CircularProgressIndicator()
                    Text(stringResource(R.string.demo_preparing), color = Brand.Navy, modifier = Modifier.padding(top = 16.dp))
                }
            }
        }
        // retry re-enters composition with the same mode: relaunch the preparation
        LaunchedEffect(failed) { if (!failed) session.prepareDemo() }
        return
    }
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val lang = LocalConfiguration.current.locales[0].language
    val rates by com.smartmanager.installments.data.fx.RatesStore.get(androidx.compose.ui.platform.LocalContext.current).rates.collectAsStateWithLifecycle()
    val fmt = remember(lang, settings.dateFormat, settings.currency, settings.ledgerCurrency, rates) { Formatters(lang, settings.dateFormat, settings.ledgerCurrency, settings.currency, rates) }
    val snack = remember { SnackbarHostState() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val actions = remember(session) {
        DemoActions(exit = session::exitToWelcome, startTrial = session::chooseReal, reset = { scope.launch { session.resetDemo() } })
    }
    ProvideAppLocals(container, fmt, settings, readOnly = false) {
        CompositionLocalProvider(LocalSnack provides snack, LocalDemoActions provides actions) {
            MainShell(windowSize, snack, licenseBanner = false)
        }
    }
}

private data class NavItem(val route: String, val label: Int, val icon: ImageVector)

private val items = listOf(
    NavItem(Routes.HOME, R.string.nav_home, Icons.Filled.Home),
    NavItem(Routes.CUSTOMERS, R.string.nav_customers, Icons.Filled.People),
    NavItem(Routes.PAYMENTS, R.string.nav_payments, Icons.Filled.AccountBalanceWallet),
    NavItem(Routes.CONTRACTS, R.string.nav_contracts, Icons.Filled.Description),
    NavItem(Routes.REPORTS, R.string.nav_reports, Icons.Filled.Assessment),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MainShell(windowSize: WindowSizeClass, snack: SnackbarHostState, licenseBanner: Boolean = true) {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val current = backStack?.destination?.route
    val showBars = current != null && current in Routes.topLevel
    val wide = windowSize.widthSizeClass != WindowWidthSizeClass.Compact

    Scaffold(
        containerColor = Brand.Background,
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (!wide && showBars) NavigationBar(containerColor = Brand.Surface) {
                items.forEach { i ->
                    NavigationBarItem(
                        selected = current == i.route, onClick = { go(nav, i.route) }, colors = NavigationBarItemDefaults.colors(selectedIconColor = Brand.Blue, selectedTextColor = Brand.Blue, indicatorColor = Brand.BlueSoft, unselectedIconColor = Brand.Muted, unselectedTextColor = Brand.Muted),
                        icon = { Icon(i.icon, null) }, label = { Text(stringResource(i.label), maxLines = 1) },
                    )
                }
            }
        },
    ) { padding ->
      Box(Modifier.padding(padding).fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            if (wide && showBars) NavigationRail(containerColor = Brand.Surface) {
                items.forEach { i ->
                    NavigationRailItem(
                        selected = current == i.route, onClick = { go(nav, i.route) }, colors = androidx.compose.material3.NavigationRailItemDefaults.colors(selectedIconColor = Brand.Blue, selectedTextColor = Brand.Blue, indicatorColor = Brand.BlueSoft, unselectedIconColor = Brand.Muted, unselectedTextColor = Brand.Muted),
                        icon = { Icon(i.icon, null) }, label = { Text(stringResource(i.label)) },
                    )
                }
            }
            Column(Modifier.weight(1f).fillMaxSize()) {
                if (LocalContainer.current.demoMode) DemoBar()
                LocalContainer.current.updates?.let { com.smartmanager.installments.ui.update.UpdateBanner(it) }
                if (licenseBanner) LicenseBanner { nav.navigate(Routes.settingsSection("license")) }
                AppNavHost(nav, wide)
            }
        }
        LocalContainer.current.access?.let { com.smartmanager.installments.ui.promo.PromoWelcomeDialog(it) }
        // Floating AI assistant bubble: bottom corner, on the main screens only (never over forms).
        val assistant = LocalContainer.current.assistant
        // Always the PHYSICAL bottom-right corner (also in Arabic/RTL). In left-to-right languages the "+" buttons sit there too, so the bubble rides just above them.
        val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        if (assistant != null && showBars) com.smartmanager.installments.ui.assistant.AssistantBubble(
            assistant,
            if (rtl) Modifier.align(androidx.compose.ui.Alignment.BottomStart).padding(start = 16.dp, bottom = 16.dp)
            else Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(end = 16.dp, bottom = 88.dp),
        )
      }
    }
}

private fun go(nav: NavHostController, route: String) {
    nav.navigate(route) {
        popUpTo(Routes.HOME) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}


/** Warns before a duration license expires and explains read-only mode after expiry (data is never hidden or deleted). */
@Composable
private fun LicenseBanner(onClick: () -> Unit) {
    val lic by LocalContainer.current.license.state.collectAsStateWithLifecycle()
    val readOnly = !lic.allowsWrites
    val soon = lic.status == LicenseStatus.VALID && lic.expiringSoon
    if (!readOnly && !soon) return
    val text = if (soon) stringResource(R.string.lic_expiring_soon, (lic.daysRemaining ?: 0L).toInt())
    else com.smartmanager.installments.ui.license.statusMessage(lic.status)
    Box(
        Modifier.fillMaxWidth().background(if (soon) Brand.OrangeSoft else Brand.RedSoft).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
    ) { Text(text, color = if (soon) Color(0xFF7A4300) else Brand.Red, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
}
