# Publishing on Google Play (Android App Bundle)

> **The Google Play bundle is now the SUBSCRIPTION edition** (free trial + Google Play Billing, no activation codes): see `docs/PLAY_SUBSCRIPTION_EDITION.md`. The older bundle that contained the offline license system is no longer built; do not upload it to Play.

## State of the project (checked in CI, commit with this file)
| Item | Value |
|---|---|
| Build system | Gradle 8.11.1 (Kotlin DSL), Android Gradle Plugin 8.9.3, Kotlin 2.0.21, JDK 17 |
| Package name (`applicationId`) | **Google Play bundle: `com.smartmanager.installments.app`** (built with `-PappId=com.smartmanager.installments.app`). The directly distributed APK keeps `com.smartmanager.installments`; debug builds add `.debug`. (The original name was taken by a mistaken Play Console entry, and a deleted app's name can never be reused.) **A Play package name can never change - it must be exactly the name you register in Play Console.** |
| `versionName` / `versionCode` | `1.0.0` / `100 + CI run number` by default; override with `-PversionCode=N` or env `VERSION_CODE=N`. **Every upload needs a higher versionCode.** |
| `minSdk` / `targetSdk` / `compileSdk` | 26 / **36** / 36. Google Play requires new apps and updates to target Android 16 (API 36) from 31 Aug 2026 ([policy page](https://support.google.com/googleplay/android-developer/answer/11926878)). |
| Permissions | **None.** No INTERNET permission (the app is offline). Only `queries` for WhatsApp / https links. |
| Backup | `allowBackup=false` + data-extraction rules (customer data is never auto-uploaded to Google). |
| Icon / name | Adaptive launcher icon + round + monochrome; name `SmartManager Installments` (ar/fr/en). |
| Languages | ar, fr, en. **Language splits are disabled in the bundle** (`bundle.language.enableSplit=false`): the app has its own language switcher, so all three languages must always be installed. |
| Shrinking | R8 + resource shrinking on; native debug symbols included; 16 KB page-size aligned native libraries. |
| Release signing | Not committed. Taken from `keystore.properties` (git-ignored) or env `SMI_STORE_FILE`, `SMI_STORE_PASSWORD`, `SMI_KEY_ALIAS`, `SMI_KEY_PASSWORD`. With neither, the bundle is produced **unsigned**. |

## 1. The upload key (simple way, no command line)
Google Play re-signs your app with its own **app signing key** (Play App Signing). You only need an **upload key** to prove that
a bundle comes from you. Create it **once**, in the License Manager (`license-manager/index.html`), **tab 5 -> "Google Play (.aab)"**:
1. Type a passphrase (10+ characters) -> **Create my upload key (once)**. A `smartmanager-play-upload-key.smiupl` file downloads.
2. Keep **two copies offline** (USB stick + another place) and remember the passphrase. Never email it, never put it on GitHub.
   If you lose it, Google can reset the upload key through a support request (takes days) - the app itself is not lost.
3. Each release: choose the **unsigned `.aab`** (from CI: `SmartManagerInstallments-play-subscription-UNSIGNED.aab` on the `ci-artifacts` branch) -> **Sign the bundle** -> upload the signed file.

This signer was verified against the JDK's own `jarsigner` and `bundletool validate` (see `license-manager/tests`). The page works offline; nothing is uploaded.

### Alternative for developers (keytool + Gradle)
```bash
keytool -genkeypair -v -storetype PKCS12 -keystore ~/smartmanager-upload.p12 -alias upload \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=SmartManager Installments Upload, O=SmartManager, C=TN"
# repo root, NEVER committed (git-ignored): keystore.properties
#   storeFile=/home/you/smartmanager-upload.p12
#   storePassword=...   keyAlias=upload   keyPassword=...
./gradlew :app:bundleRelease        # -> app/build/outputs/bundle/release/app-release.aab (signed)
```
On a build machine use the `SMI_*` environment variables instead of the file. Back the keystore up in two offline places.

## 2. Getting the bundle
* **From CI (no tools needed):** `https://github.com/SmartManagerCRM/Installments/raw/ci-artifacts/SmartManagerInstallments-play-subscription-UNSIGNED.aab` (built from the latest commit with package name `com.smartmanager.installments.app`; uses the production license key in `app/src/main/res/raw/license_public_key.pem`). Sign it as in step 1.
* **Locally:** `./gradlew :app:bundleRelease -PappId=com.smartmanager.installments.app` (needs JDK 17 + Android SDK 36). Path: `app/build/outputs/bundle/release/app-release.aab`.

## 3. Play Console checklist (things only you can do)
1. Create the app with the **package name above** (Play Console -> Create app: enter `com.smartmanager.installments.app` in the Package name field). Turn on **Play App Signing** at the first upload.
2. **Store listing:** app icon 512x512 PNG, feature graphic 1024x500, at least 2 phone screenshots (1080 px wide or more; use real ones), short + full description.
3. **Privacy policy URL** (mandatory even for an offline app: say that all data stays on the device and nothing is collected or sent).
4. **Data safety form:** "no data collected, no data shared" is accurate: the app has no INTERNET permission and `allowBackup=false`.
5. **Content rating** questionnaire, **target audience** (business users, not children), **ads: none**, **financial features** declaration (read the options carefully: the app keeps sales/installment records but does not lend, pay or move money).
6. **App access:** the app is unusable without a license, so reviewers cannot test it unless you explain how (see risks).
7. Start with an **internal testing** release, install it from the Play link on a real phone, then promote to production.
   New personal developer accounts must also run a **closed test with 12+ testers for 14 days** before production access.

## 4. Risks to settle before submitting (not code problems)
* **Reviewer access.** Licenses are bound to a device, so Google's reviewers cannot activate the app and may reject it ("app access"). Options: add a time-limited trial / demo mode (a small code change - ask), or give Google a documented demo path in the *App access* section.
* **Payments policy.** The app is unlocked by a license sold outside Google Play. Read Google Play's Payments policy for apps that unlock functionality bought elsewhere and decide whether your sales model fits (or whether the Play version needs a free trial + Play Billing).
* **Two channels = two separate apps.** The Play version (`...installments.app`) and the directly distributed APK (`...installments`) can be installed side by side but share no data or activation: a customer moving from one to the other needs a backup/restore and a new license (the Device ID differs). Pick one channel per customer.
* The first upload fixes the package name and the upload-key identity: double-check both.

## 5. Every later release
1. Raise `versionName` in `app/build.gradle.kts` if the version number changes (versionCode rises automatically with each CI run, or pass `-PversionCode=`).
2. Push; wait for CI to be green; download the new unsigned `.aab`; sign it (step 1); upload to Play Console.

## Checking Google Play Developer API access (read-only)

`node tools/play-api-check.mjs "<path to service-account.json>" [packageName]` (Node 18+, no packages) signs in with the service account, opens a temporary edit for the package, reads the app details and tracks, then deletes the edit. Nothing is uploaded, changed or published. On failure it says whether the problem is authentication, API activation, the package name, or Play Console permissions. Keep the JSON key outside the repository and never commit it.
