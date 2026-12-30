package com.smartmanager.installments.play

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import com.smartmanager.billing.SubscriptionMessage
import com.smartmanager.billing.SubscriptionUiState
import com.smartmanager.installments.R
import com.smartmanager.installments.core.subscription.Access
import com.smartmanager.installments.core.subscription.AccessReason
import com.smartmanager.installments.core.subscription.IsoPeriod
import com.smartmanager.installments.core.subscription.OfferPhase
import com.smartmanager.installments.core.subscription.SubscriptionOffer
import com.smartmanager.installments.ui.components.LocalFmt
import com.smartmanager.installments.ui.theme.SmartManagerTheme
import com.smartmanager.installments.util.Formatters
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private fun phase(price: String, micros: Long, period: String, cycles: Int, rec: Boolean) = OfferPhase(price, micros, "TND", IsoPeriod.parse(period)!!, cycles, rec)
private val trialOffer = SubscriptionOffer("pro", "monthly", "freetrial7d", "tok", listOf(phase("TND 29.900", 0, "P7D", 1, false).copy(formattedPrice = "Free"), phase("TND 29.900", 29_900_000, "P1M", 0, true)))
private val plainOffer = SubscriptionOffer("pro", "monthly", null, "tok", listOf(phase("TND 29.900", 29_900_000, "P1M", 0, true)))
private val noAccess = Access(false, AccessReason.NO_SUBSCRIPTION)
private fun noopActions(onRestore: () -> Unit = {}, onSubscribe: () -> Unit = {}, onManage: () -> Unit = {}, onRetry: () -> Unit = {}, onReadOnly: () -> Unit = {}) =
    SubscriptionActions(onSubscribe, onRestore, onManage, onRetry, onReadOnly, onDismissMessage = {})

/** Stateless Play-edition screens, rendered on the JVM (no Google Play needed). Run with: ./gradlew :app:testDebugUnitTest -Pedition=play */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class PlayUiBase {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    protected fun show(lang: String = "en", content: @Composable () -> Unit) {
        rule.setContent { SmartManagerTheme { CompositionLocalProvider(LocalFmt provides Formatters(lang, "dd/MM/yyyy", "TND")) { content() } } }
        rule.waitForIdle()
    }
    protected fun str(id: Int, vararg a: Any) = rule.activity.getString(id, *a)
    /** Best-effort screenshot for visual review (never fails a test). */
    protected fun shot(name: String) { runCatching { rule.onRoot().captureRoboImage("build/screenshots/$name.png") } }
}

@Config(sdk = [34], qualifiers = "en-rUS-w411dp-h891dp-xxhdpi")
class PlayLockedScreenEnglishTests : PlayUiBase() {
    @Test fun trialOfferShowsTrialLengthPriceRenewalAndCancellationBeforeAnyPurchase() {
        show { LockedScreen(SubscriptionUiState(ready = true, access = noAccess, offer = trialOffer, offersLoaded = true), noopActions()) }
        rule.onNodeWithText(str(R.string.ps_trial_headline, 7)).assertExists()
        rule.onNodeWithText(str(R.string.ps_then_price, "TND 29.900", "month")).assertExists()
        rule.onNodeWithText(str(R.string.ps_terms_trial, 7, "TND 29.900", "month")).assertExists()
        rule.onNodeWithText(str(R.string.ps_terms_cancel)).assertExists()
        rule.onNodeWithText(str(R.string.ps_start_trial)).performScrollTo().assertIsEnabled()
        rule.onNodeWithText(str(R.string.ps_restore)).performScrollTo().assertExists()
        rule.onNodeWithText(str(R.string.ps_manage)).performScrollTo().assertExists()
        rule.onNodeWithText(str(R.string.ps_readonly)).performScrollTo().assertExists()
        shot("play-locked-trial-en")
    }

    @Test fun returningCustomerSeesPlainPriceWithoutTrial() {
        show { LockedScreen(SubscriptionUiState(ready = true, access = noAccess, offer = plainOffer, offersLoaded = true), noopActions()) }
        rule.onNodeWithText(str(R.string.ps_price_line, "TND 29.900", "month")).assertExists()
        rule.onNodeWithText(str(R.string.ps_terms_plain, "month", "TND 29.900")).assertExists()
        rule.onNodeWithText(str(R.string.ps_subscribe)).performScrollTo().assertIsEnabled()
    }

    @Test fun buttonsCallTheirActions() {
        var restore = 0; var manage = 0; var sub = 0; var ro = 0
        show { LockedScreen(SubscriptionUiState(ready = true, access = noAccess, offer = trialOffer, offersLoaded = true), noopActions({ restore++ }, { sub++ }, { manage++ }, onReadOnly = { ro++ })) }
        rule.onNodeWithText(str(R.string.ps_start_trial)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.ps_restore)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.ps_manage)).performScrollTo().performClick()
        rule.onNodeWithText(str(R.string.ps_readonly)).performScrollTo().performClick()
        assertEquals(listOf(1, 1, 1, 1), listOf(sub, restore, manage, ro))
    }

    @Test fun cannotBuyWhileOffersAreUnavailableAndRetryIsOffered() {
        var retry = 0
        show { LockedScreen(SubscriptionUiState(ready = true, access = noAccess, offer = null, offersLoaded = true), noopActions(onRetry = { retry++ })) }
        rule.onNodeWithText(str(R.string.ps_offers_unavailable)).assertExists()
        rule.onNodeWithText(str(R.string.ps_subscribe)).performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText(str(R.string.ps_retry)).performScrollTo().performClick()
        assertEquals(1, retry)
    }

    private fun locked(reason: AccessReason) = show { LockedScreen(SubscriptionUiState(ready = true, access = Access(false, reason), offer = plainOffer, offersLoaded = true), noopActions()) }
    @Test fun holdExplainsWhyTheAppIsLocked() { locked(AccessReason.ACCOUNT_HOLD); rule.onNodeWithText(str(R.string.ps_status_hold)).assertExists() }
    @Test fun pendingPaymentExplainsWhyTheAppIsLocked() { locked(AccessReason.PENDING_PAYMENT); rule.onNodeWithText(str(R.string.ps_status_pending)).assertExists() }
    @Test fun expiredExplainsWhyTheAppIsLocked() { locked(AccessReason.EXPIRED); rule.onNodeWithText(str(R.string.ps_status_expired)).assertExists() }

    @Test fun pendingPurchaseMessageIsShown() {
        show { LockedScreen(SubscriptionUiState(ready = true, access = Access(false, AccessReason.PENDING_PAYMENT), offer = plainOffer, offersLoaded = true, message = SubscriptionMessage.PURCHASE_PENDING), noopActions()) }
        rule.onNodeWithText(str(R.string.ps_msg_pending)).assertExists()
    }

    @Test fun graceBannerTellsToFixThePaymentMethod() {
        val exp = System.currentTimeMillis() + 5L * 86_400_000
        show { SubscriptionBanner(SubscriptionUiState(ready = true, access = Access(true, AccessReason.GRACE_PERIOD, exp, expiryMs = exp)), {}) }
        rule.onNodeWithText(str(R.string.ps_banner_grace)).assertExists()
    }

    @Test fun readOnlyBannerOffersToSubscribe() {
        var clicked = 0
        show { SubscriptionBanner(SubscriptionUiState(ready = true, access = Access(false, AccessReason.EXPIRED)), { clicked++ }) }
        rule.onNodeWithText(str(R.string.ps_banner_readonly)).assertExists()
        rule.onNodeWithText(str(R.string.ps_subscribe)).performClick()
        assertEquals(1, clicked)
    }
}

@Config(sdk = [34], qualifiers = "ar-rTN-w411dp-h891dp-xxhdpi")
class PlayLockedScreenArabicTests : PlayUiBase() {
    @Test fun arabicLockedScreenRendersWithTrialAndPrice() {
        show("ar") { LockedScreen(SubscriptionUiState(ready = true, access = noAccess, offer = trialOffer, offersLoaded = true), noopActions()) }
        rule.onNodeWithText(str(R.string.ps_locked_title)).assertExists()
        rule.onNodeWithText(str(R.string.ps_start_trial)).performScrollTo().assertIsEnabled()
        rule.onNodeWithText(str(R.string.ps_restore)).performScrollTo().assertExists()
        shot("play-locked-trial-ar")
    }
}

@Config(sdk = [34], qualifiers = "fr-rFR-w411dp-h891dp-xxhdpi")
class PlayLockedScreenFrenchTests : PlayUiBase() {
    @Test fun frenchLockedScreenShowsTermsBeforePurchase() {
        show("fr") { LockedScreen(SubscriptionUiState(ready = true, access = noAccess, offer = trialOffer, offersLoaded = true), noopActions()) }
        rule.onNodeWithText(str(R.string.ps_trial_headline, 7)).assertExists()
        rule.onNodeWithText(str(R.string.ps_terms_cancel)).assertExists()
        shot("play-locked-trial-fr")
    }
}
