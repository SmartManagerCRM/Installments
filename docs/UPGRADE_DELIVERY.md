# Upgrade delivery: accounts, trial, payments, activation admin, encrypted backups

Everything below is in the repository. **Read "What is NOT done / needs you" first.**

## What was built (and tested)
| Area | Where | Tests |
|---|---|---|
| Backup format v2 (AES-256-GCM, random data key, recovery key, tamper detection) | `core/.../backup/BackupV2.kt` | `BackupV2Tests` (7) |
| Local automatic backups (daily WorkManager + 10-min debounce after changes), history, rotation (keep 7), verification by read-back | `app/.../data/backup/*` | `BackupManagerTests` (7, Robolectric) |
| Owner-chosen folder (Drive/Dropbox/OneDrive/USB… via the system folder picker, persisted URI permission, no passwords/tokens) | `SafFolderDestination` | file-based double only – **providers not tested** |
| Safe restore: validate → consistency checks → **encrypted safety copy** → single transaction → all-or-nothing; v1 backups still restore | `BackupService` | `BackupManagerTests`, `BackupAndPersistenceTests` |
| Signed entitlements (`SMI-ENT2`, ES256, bound to installation), offline policy, trial reminders, clock-rollback defence | `core/.../access/Access.kt` | `AccessPolicyTests`, `AccessEnvelopeTests` |
| Backend: OTP accounts, server trial, entitlements, Dodo adapter, webhooks, admin API + page, audit log | `sm-backend/` | 21 backend tests (real SQL on SQLite) + Kotlin↔backend interop test |
| App: Account & plan screen, upgrade, restore purchase, trial banners (ar/fr/en) | `app/.../data/access`, `ui/access` | `AccessRuntimeTests` |

## Compatibility guarantees (verified by design + tests)
* Legacy offline licenses are untouched: same files, same verifier, same activation screen. When a legacy license is valid the new system is never consulted; the new gate only appears when the legacy status is "not usable", and it offers "I have a license key".
* With no backend configured (the default build) the new account/trial code is **off**, the manifest has **no INTERNET permission**, behaviour is identical to before (plus the new backup features).
* No DB schema change (Room stays at v1; backup history is a separate JSON file).

## What is NOT done / needs you (honest list)
1. **Nothing is deployed.** No Worker, D1 database, Resend sender, Dodo account/webhook or DNS has been created. Follow `sm-backend/README.md`. The default APK therefore runs in "legacy + new backup" mode until you build with `activationUrl` and the real public key.
2. **Existing smartmanager.me admin was not modified.** Its source is not available to me (Next.js app on Hostinger; only env var *names* were visible, no repository). The "Application Activations" screen ships as a standalone page at `/admin` of the new Worker (responsive, same functions: search, devices, entitlements, payments, trial, grant/extend/lifetime/30/90/custom/until, suspend/revoke/reactivate, notes, audit history). To embed it in the existing admin, call the `/admin/api/*` endpoints from that app (server-side, with an admin token) or link to `/admin`.
3. **Dodo Payments was implemented from its public docs and tested only against fakes** (signature scheme, verification calls, event mapping). Run a test-mode purchase end-to-end before going live; confirm field names of the `payments`/`subscriptions` responses.
4. **Cloud folders:** Drive/Dropbox/OneDrive behaviour of the Storage Access Framework differs per provider and app version; I could not test any of them. If a provider refuses writes the app reports "folder unavailable" and the local backup and manual export keep working.
5. **No device testing.** All Android tests are JVM/Robolectric; nothing was run on a phone/emulator in this environment (CI install-test matrix covers installation only).
6. **Trial abuse protection is best-effort:** keyed by an app-scoped random device key (hashed on the server). Reinstalling the app or changing the phone date does not restart it, but a factory reset, a different phone, or clearing app storage can obtain a new trial (signing in with an e-mail that already used one removes the extra days). A provisional 7-day *local* trial applies only while the phone has never reached the server.
7. **Not implemented:** legacy-license claim/migration into accounts (legacy licenses keep working untouched; an admin can grant an account entitlement by e-mail manually), backup before schema migrations (there are no migrations yet; Room is v1), WhatsApp/e-mail notifications of backup failures (failures are shown in-app and in the history), account deletion endpoint for the new backend.
8. Play edition (Google Play build) is unchanged and keeps Google Play Billing: external web checkout inside a Play-distributed app would violate Play policy.

## Backup details
* Backup = encrypted file `smartmanager-backup-YYYYMMDD-HHMMSS.smib`; header (format/app/schema version, product id, timestamp, table counts, checksum) readable, payload encrypted.
* Local folder: `Documents/SmartManager Installments/Backups/` (Android 10+: MediaStore, no permission; Android 8–9: the app's own external folder). After an **uninstall** Android 10+ hides these files from the new install: restore through "Choose backup file".
* **Recovery key** is generated on the phone, stored only sealed by the Android Keystore, shown once for the owner to save, never sent to any server. Lost key + lost phone = backups unreadable (by design).
* Signing in never connects cloud backup and vice-versa; entitlements and backups are independent.

## Environment variables / build inputs
Backend: see `sm-backend/README.md`. App build: `activationUrl` / `SMI_ACTIVATION_URL`, `activationProductId`, public key file `app/src/main/res/raw/activation_public_key.pem`.

## Android permission / SDK changes
`INTERNET` declared only when `activationUrl` is set (or Play edition). New libs: WorkManager 2.9.1, DocumentFile 1.0.1. SDK levels unchanged (min 26, target 36).

## Admin instructions
Open `https://<worker>/admin`, sign in with your admin token. Search by e-mail / customer id / installation id → open customer → entitlements, devices, trial, payments, history. Manual activation: enter the customer's e-mail, choose Lifetime / 30 / 90 / custom days / until date / extend; the customer gets it as soon as they sign in with that e-mail (identity must be verified by e-mail code first). Every action asks for / stores a note and is written to the audit log with admin id, previous and new state.

## Cloudflare state (done during this session)
* D1 database `smartmanager-activation` (id `c17cb90a-7661-4da6-b0bc-674ab4071a39`) created and `schema.sql` applied. No existing database or Worker was touched.
* The Worker itself is **not deployed** and no secrets are set (the available tools cannot upload Workers or set secrets). From `sm-backend/`: copy `wrangler.toml.example` to `wrangler.toml`, run `wrangler deploy`, then `wrangler secret put` for ENTITLEMENT_SIGNING_KEY, APP_SECRET, RESEND_API_KEY, DODO_API_KEY, DODO_WEBHOOK_SECRET, ADMIN_TOKENS.

## Worker deployed
`https://smartmanager-activation.smartmanagers.workers.dev` (Worker `smartmanager-activation`, D1 bound). Secrets set: ENTITLEMENT_SIGNING_KEY, APP_SECRET, ADMIN_TOKENS. **Still missing: RESEND_API_KEY (+ verified MAIL_FROM domain), DODO_API_KEY, DODO_WEBHOOK_SECRET, and plan rows.** Until then sign-in e-mails and checkout answer 503; trial registration and admin work. The matching public key is committed in `app/src/main/res/raw/activation_public_key.pem`. The app build does NOT use the backend yet: set `activationUrl` (app/play.properties or SMI_ACTIVATION_URL) to switch it on.

## CI signing
If the GitHub secrets `SMI_APP_KEY_FILE` (contents of your `.smiapp`) and `SMI_APP_KEY_PASSPHRASE` exist, CI publishes `SmartManagerInstallments-customer-SIGNED.apk` on the `ci-artifacts` branch (signed with your own app key, verified with apksigner). Without them the customer APK stays unsigned.

## Cloud backup (Drive / Dropbox / OneDrive)
"Connect a cloud file" uses Android's Save-as picker (works with any installed storage app, including Google Drive, which does not support folder picking). Each backup overwrites that file. "Send a copy to…" shares an encrypted backup to any app. Direct in-app sign-in to a cloud provider is not built (needs a provider app registration/client ID).

## In-app updates (direct APK)
* The app checks `https://github.com/SmartManagerCRM/Installments/raw/ci-release/latest.json` when opened (at most every 12 h) and shows "New version X is available — Update now / Later". Update now downloads the APK, verifies its SHA-256, and opens Android's installer (the customer confirms; the first time Android asks to allow installs from SmartManager). Android only accepts the update if it is signed with the same key as the installed app.
* To release to customers: push a version tag (`v1.1.0`) or a commit whose message contains `[release]` (the lines after the first become the release notes). CI builds, signs, verifies and publishes the feed to branch `ci-release`. Normal commits never reach customers.
* Customers must install this first update-capable version manually once; later versions arrive in-app.

## Permanent download link (do not change)
`https://github.com/SmartManagerCRM/Installments/raw/ci-release/SmartManager-Installments.apk` always serves the latest released, signed APK. Never rename the repository, the `ci-release` branch or the file name `SmartManager-Installments.apk`, and keep the repository public, or the link on the website stops working. For extra safety, point a short link on your own domain (for example smartmanager.me/download) to it with a redirect and put that short link on the product page.

## Demo mode and display currency (summary)

- **Demo mode:** the first screen offers *Explore demo* or *Sign in*. The demo is the same app on its own database file (`smartmanager_demo_store.db`) with a fictional shop; the real business, backups, license and trial are never touched. The account/trial machinery starts only when the owner chooses Sign in. The demo AI assistant uses a throw-away `demo-…` identity that is never registered (limit 30 questions/day).
- **Display currency:** the currency chosen in Settings is the currency amounts are *shown* in; they are converted with the latest exchange rate (downloaded at most twice a day, built-in approximate rates offline). Contracts, payments, receipts, reminders and entry forms stay in the currency the records were made in (`ledger.currency`), so what customers owe never changes.
