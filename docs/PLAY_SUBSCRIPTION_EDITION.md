# SmartManager Google Play edition - subscription first

The Play edition is a **separate build** of the same app (`-Pedition=play`): free download, a 7-day free trial offered by **Google Play**, then an
auto-renewing subscription bought and managed in Google Play. No activation codes, no License Hub, no offline license. The existing lifetime-license
edition is untouched.

## 1. Audit of the existing project (before any change)
| Area | Finding | Consequence |
|---|---|---|
| Access control | `LicenseManager` (offline, device-bound ES256 licenses) feeds `WriteGuard` (repositories), `AppRoot` (activation screen, read-only mode), `LicenseBanner`, Settings > License, `MainActivity.onResume`. | These are the only places where "is the app unlocked?" is decided: a single seam (`EditionRuntime`) was enough. |
| Licenses issued to customers | Verified only by the license public key (`license_public_key.pem`) and the device id. | **Not modified**: no license code, key, format or issued license changed; the direct build contains none of the Play code. |
| Network | The direct app has no `INTERNET` permission. | Direct edition keeps it that way (CI checks). The Play edition gets `INTERNET` only through the `:billing` module (for the verification backend). |
| Package names | Direct APK `com.smartmanager.installments`; Play bundle `com.smartmanager.installments.app` (separate Play Console entry). | Separate product configuration per app; the subscription product id and backend are build settings. |
| Data | Room database, no cloud. | Unchanged. Purchases are tied to the customer's Google account, not to the local database. |

## 2. How the editions are separated
* `app/build.gradle.kts`: `-Pedition=play` adds source set `src/play` (+ `src/play/res`), dependency `:billing`; default adds `src/direct` (an empty `EditionFactory`).
* `Edition.kt` (shared): interface `EditionRuntime` (`Gate`, `writesAllowed`, `writeGuard`, settings screen, `onResume`). `AppContainer.edition` is `null` in the direct edition, so every existing code path behaves exactly as before.
* `:billing` (Android library, reusable): Play Billing Library 8 wrapper, secure cache, backend client, `SubscriptionManager`. `:core.subscription` (pure Kotlin, JVM-tested): states, access policy, signed-entitlement verifier, purchase planner/resolver.
* `play-backend/` (Cloudflare Worker): verifies purchase tokens with the Google Play Developer API and signs the answer.

## 3. What the app does
| Requirement | Implementation |
|---|---|
| Products and offers from Google Play | `PlayBilling.queryOffers` -> `ProductDetails.subscriptionOfferDetails`; `OfferSelector` prefers an offer with a free-trial phase (Google lists it only for **eligible** new customers). |
| 7-day free trial via Play, not a local timer | A free-trial **offer** on the base plan in Play Console (section 5). The app has no timer; it only displays what Play returns. |
| Native purchase flow | `BillingClient.launchBillingFlow` with the chosen `offerToken` and an **obfuscated account id** (random, pseudonymous). |
| PURCHASED / PENDING / cancelled / expired / grace / hold | `PurchasePlanner` + `EntitlementPolicy` (tests in `SubscriptionTests.kt`): PENDING, ON_HOLD, PAUSED, EXPIRED, REVOKED never unlock; ACTIVE, CANCELED (until period end) and IN_GRACE_PERIOD do. |
| Never grant access for PENDING | Planner: PENDING -> `WAIT_FOR_PAYMENT`, never verified for access, never acknowledged. Backend: never acknowledges a non-entitled state. |
| Verify tokens securely | Backend calls `purchases.subscriptionsv2.get`; the app trusts only an **ES256-signed entitlement** (public key compiled in). Without a backend: Google's purchase signature (RSA, Play public key) + the Play Store app's report (weaker, see limits). |
| Acknowledge | Backend acknowledges after verifying (default), and the app acknowledges any still-unacknowledged verified purchase on the next refresh (Google refunds unacknowledged purchases after 3 days). |
| Renewals, cancellations, refunds, revocations | Every launch/resume asks Google Play and the backend again. A refunded/revoked/expired subscription disappears from `queryPurchasesAsync` or comes back as EXPIRED/REVOKED -> locked. |
| Idempotent | `PurchasePlanner` de-duplicates tokens; acknowledgement only for unacknowledged purchases; refresh is serialized by a mutex. |
| Restore purchases | Button on the locked screen and in Settings: forced refresh against the signed-in Google account (works after reinstall or a new phone). |
| Refresh on launch and resume | `Gate` (launch) and `MainActivity.onResume` -> `SubscriptionManager.refresh()`; also re-evaluated every 15 min while the app is open. |
| Never block legitimate users on network errors | Cached, Keystore-encrypted entitlement; only a definite answer (Google/backend says expired/hold/refunded) locks. Paid period + 6 h renewal lag; grace period; clock rollback cannot extend access. A brand-new purchase while the backend is down is accepted only if Google's signature checks (short trust window, 3 days). |
| Customer identity | Primary evidence = Google Play ownership. **Optional Google Sign-In and SmartManager e-mail accounts are built** (see `docs/PLAY_ACCOUNTS.md`): the purchase is linked to the account, restoring works on any phone, and `obfuscatedAccountId` is derived from the account id when signed in. |
| Device limit | None for plain Play purchases (a Play subscription belongs to a Google account). **With a SmartManager account: max 5 signed-in devices** (random per-install id, no fingerprinting), because a shared password could otherwise serve unlimited devices. |
| Clear locked screen | `LockedScreen`: price, trial length, renewal and cancellation terms **before** the button; Subscribe/Start free trial, Restore purchases, Manage subscription, and "View my data (read-only)" (data is never deleted or hidden). |
| Status in Settings + Manage link | Settings > Subscription: trial / active / cancelled-until / grace / hold / pending / expired, renewal or end date, last check, **Manage subscription** (`play.google.com/store/account/subscriptions?sku=...&package=...`), **Restore purchases**. |

## 4. Build
```bash
# Play edition bundle (what you sign and upload to Google Play):
./gradlew :app:bundleRelease -Pedition=play -PappId=com.smartmanager.installments.app \
          -PplayProductId=smartmanager_pro -PplayBackendUrl=https://<your-worker>.workers.dev \
          -PplayLicenseKey=<Base64 RSA public key from Play Console>
# (or environment variables SMI_PLAY_PRODUCT_ID / SMI_PLAY_BACKEND_URL / SMI_PLAY_LICENSE_KEY)
```
CI builds `SmartManagerInstallments-play-subscription-UNSIGNED.aab` from the latest commit (ci-artifacts branch); the three settings above are then empty
(= no backend, product id `smartmanager_pro`). Set them as GitHub repository variables, or build locally, once you have the backend.
Sign the bundle with the License Manager tab 5 (Google Play section) as before.

## 5. Play Console setup (only you can do this)
1. Create the app entry (package `com.smartmanager.installments.app`), upload the signed bundle to **Internal testing** first (subscriptions can only be created once a bundle with the billing permission is uploaded).
2. **Monetize > Products > Subscriptions > Create subscription**: id `smartmanager_pro`; add TWO **base plans**, both auto-renewing: `monthly` (billing period 1 month, $9.99) and `annual` (billing period 1 year, $99.99); set the price per country. The app lists every active base plan as a chip (monthly / annual) on the subscribe screen. Without an active subscription product the screen says "Subscription details could not be loaded from Google Play".
3. Add an **offer** to EACH base plan: eligibility **"New customer acquisition"**, phase **Free trial = 7 days**, offer id e.g. `freetrial7d`. Activate base plan and offer.
4. Configure **grace period** and **account hold** (Subscriptions > Base plan > Settings; Play recommends grace 7 days, hold 30).
5. **Setup > License testing**: add the Gmail accounts of your testers (test purchases are free, renew every few minutes, and are marked `test`).
6. (Backend) Google Cloud: service account + Google Play Android Developer API; Play Console > Users and permissions: invite the service-account email with *View financial data* and *Manage orders and subscriptions*. Then deploy the worker (`play-backend/README.md`).
7. Store listing: privacy policy URL, Data safety (below), content rating, and the subscription disclosure text (Play requires the price, billing period, trial and cancellation terms to be clear before purchase - the paywall shows them).

## 6. Data safety / privacy notes
* With the backend: the app sends the **purchase token** (and package name) to your worker over HTTPS; the worker stores nothing. Declare "Purchase history" / "Device or other IDs" as collected for app functionality, not shared, encrypted in transit.
* Without the backend: nothing leaves the phone except what Google Play Billing itself does.
* The obfuscated account id is a random value generated on the device; it contains no personal data.

## 7. Verified and not verified
| Verified (automated) | Not verified (needs Play Console + a phone) |
|---|---|
| 87+ JVM tests of every entitlement rule, resolver, signed-entitlement verifier, Play signature, offer selection, cache codec | The real purchase sheet, trial eligibility, PENDING payments, renewals, grace/hold on a real Google account |
| Backend: 11 tests against mocked Google responses; Kotlin verifies entitlements signed by the real worker code | The worker against the real Google Play Developer API (service-account permissions can take hours to apply) |
| Play edition builds (debug, release bundle), UI tests in en/ar/fr, bundle installs and launches on emulators | Behaviour of `queryPurchasesAsync` for accounts in hold/paused (the app also relies on the backend for that) |

## 8. Known limits and decisions
* **Without the backend** the Play Store app on the phone is the only authority (signature-checked, but a rooted phone with a fake Play Store can fake it). Deploy the backend before selling.
* The free trial label in the UI comes from the offer returned by Play; the backend's trial flag is informational.
* `queryPurchasesAsync` does not give an expiry date; with a backend the signed entitlement carries it, without one the local trust window is 3 days (refreshed on every launch/resume, offline included because the Play Store caches).
* The direct edition's "demo/test license key" mechanics are not part of the Play edition.

## Restoring a SmartManager license (website / direct version) in the Play edition
A customer who already owns a paid SmartManager license (lifetime, fixed term or subscription bought through the activation backend) taps
**"I already own a SmartManager license (restore)"** on the subscribe screen, enters the e-mail they used and the one-time code, and the paid license
unlocks the Play edition. Details:
* Built with `RESTORE_URL` (the activation backend, Play release builds only). The Play edition never contacts the backend before the customer chooses to restore: no registration, no trial.
* Only a PAID entitlement unlocks the app (`LinkedLicense.grantsPaidAccess`): the direct edition's server trial, expired, suspended or revoked licenses do not. Play subscriptions are unaffected and still work next to it.
* The signed entitlement is verified on the phone with the same public key as the direct edition; refunds / revocations take effect at the next online refresh.
