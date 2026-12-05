# Accounts for the Play edition: Google sign-in and SmartManager (e-mail) accounts

Accounts are **optional**. The app and the subscription work without them (Google Play already ties the subscription to the customer's Google
account). An account adds three things:
1. **Restore on another phone or Google account.** The purchase is linked to the account on the server; signing in on a new phone finds the
   subscription again, even if that phone's Google account never bought anything. Google Play is asked again every time, so a refund, expiry or
   hold is honoured immediately.
2. **Stable identity** for the purchase (`obfuscatedAccountId` = hash of the random account id, no personal data).
3. **Foundation for cloud backup/sync** (not built yet).

## How it works
```
phone                                backend (play-backend/worker.js)                 Google
Continue with Google  --ID token-->  verifies signature (Google keys), audience, expiry
e-mail + password     --code------>  PBKDF2 password hash, e-mail codes (Resend)
                      <-- session token (random, stored hashed, 90 days, revocable)
purchase / launch     --link------>  asks Google Play Developer API ---------------->  subscriptionsv2
                      <-- signed entitlement (ES256) for the account's linked subscription(s)
```
* **Sessions:** random opaque token per device, stored only as a SHA-256 hash; sliding 90-day expiry; revoked by sign-out, password reset and account deletion.
* **Device policy (justified by accounts):** a shared password could otherwise serve unlimited devices, so at most **5 signed-in devices** per account; the oldest sign-in is signed out when a sixth signs in. The device id is a random per-install value, never a hardware identifier. Restoring on a new phone just means signing in.
* **One subscription = one account:** a purchase token can be linked to a single account (409 otherwise); deleting the account frees it.
* **E-mail accounts:** password >= 10 characters; e-mail verified by a 6-digit code (10 min, 5 attempts, one e-mail per minute); password reset by code (signs out every device); 5 wrong passwords lock that address for 15 min; no account enumeration (same answers for known and unknown addresses); constant-time comparisons.
* **Google accounts:** the ID token is verified server-side (RS256 against Google's published keys, issuer, **audience = your web client id**, expiry, `email_verified`, optional nonce). A Google sign-in with an address that already has an e-mail account attaches to it, **after dropping the password of an unverified account** (blocks pre-registration takeover).
* **Account deletion** (Google Play requirement for apps with accounts): in the app (Settings > Subscription > Delete my account) and on the web at `<worker URL>/account-deletion`. It deletes the account, sign-in methods, linked subscription references and sessions on the server. It does **not** cancel the Google Play subscription (do that in Google Play) and does not touch data on the phone.

## What you must set up (only you can)
### 1. Google Cloud: OAuth clients (Google sign-in)
1. Google Cloud Console > APIs & Services > **OAuth consent screen**: app name, support e-mail, privacy policy URL; scopes: `email`, `profile`, `openid` only. Publish it (a testing-status consent screen only works for listed test users).
2. Credentials > **Create OAuth client ID > Web application** -> copy the **client id**. This is `GOOGLE_WEB_CLIENT_ID` (backend variable) and `-PgoogleWebClientId` (app build).
3. Credentials > **Create OAuth client ID > Android**, package `com.smartmanager.installments.app`, with the **SHA-1** of the certificate that signs the app people run:
   * for builds installed from Google Play: the **App signing key certificate** SHA-1 shown in Play Console > Test and release > App integrity > App signing;
   * (optional) your upload key SHA-1 for local testing: the License Manager shows it in tab 5.
   Without this Android client the Google button reports an error.

### 2. Cloudflare: database and e-mail
1. Workers & Pages > D1 > **Create database** (e.g. `smartmanager-accounts`); open its Console and run the SQL in `play-backend/schema.sql`.
2. Worker > Settings > Bindings > add **D1 database binding** named `DB`.
3. E-mail: create a free [Resend](https://resend.com) account, verify your sending domain, create an API key. Worker variables: `RESEND_API_KEY` (secret), `MAIL_FROM` (e.g. `SmartManager <no-reply@your-domain>`), `GOOGLE_WEB_CLIENT_ID`. Optional: `MAX_DEVICES` (5), `SESSION_DAYS` (90), `PBKDF2_ITERATIONS` (210000 - needs the Workers *paid* plan, whose CPU limit allows it; on the free plan lower it, e.g. 50000, knowing it is weaker).
4. Add Cloudflare **rate limiting** rules on `/v1/auth/*` (e.g. 20 requests/minute/IP) - the worker limits per address, the rule limits per IP.

### 3. App build
Put the public values in `app/play.properties` (copy `app/play.properties.example`; they are identifiers, not secrets, so they may be committed - send them to your developer/Claude to commit), or pass `-PgoogleWebClientId=...` / `-PplayBackendUrl=https://<worker>` / env `SMI_*`. Without the web client id the Google button is hidden; without the backend URL the whole account block is hidden.

### 4. Play Console / policy
* **Data safety:** add *Email address* and *User IDs* (Google account id) as collected, for app functionality and account management, encrypted in transit; *Purchase history* (purchase token). Provide the **account deletion URL**: `https://<worker>/account-deletion` and describe the in-app path.
* Privacy policy: mention account data, what is stored (e-mail, password hash, Google user id, linked purchase token, signed-in device ids and dates), why, and how to delete it.
* If you use Resend, list it as a service provider receiving the e-mail address for message delivery.

## Verified and not verified
| Verified (automated) | Not verified (needs your Google Cloud / Cloudflare / Resend / a phone) |
|---|---|
| 45 backend tests, each run against the in-memory store **and** the D1 SQL on SQLite: registration, codes, lockout, reset, device limit, sessions, Google tokens (valid, forged, wrong audience, expired, unverified, nonce, alg=none), linking, account entitlement, deletion | Real Google ID tokens through Credential Manager (needs your OAuth clients and SHA-1) |
| Kotlin client against the real backend code in a local server (register, verify, login, link, entitlement verified by the app's verifier, expiry, conflict, Google, logout, delete) | Real D1 (SQL is tested on SQLite; D1 is SQLite-compatible), real Resend delivery |
| Resolver rules for account evidence (Play down, offline, expired, hold) and 19 UI tests (en/ar) of the account screens | Purchase flow with a signed-in account on a real Play account |

## Known limits
* Locking by address means a stranger can lock **your** address for 15 minutes by guessing wrong passwords; the lock never blocks Google sign-in or a reset.
* Account deletion needs only a valid session (no extra password prompt in v1).
* No cloud sync yet: accounts are the identity layer for it.
