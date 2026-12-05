# SmartManager Play edition - purchase verification backend

One Cloudflare Worker file (`worker.js`), no dependencies, no database. It is **optional but recommended**: without it the app falls
back to the weaker on-device check (see `docs/PLAY_SUBSCRIPTION_EDITION.md`).

## What you need (one time)
1. **Google Cloud service account** with a JSON key, linked in Play Console (Users and permissions -> Invite new users -> the service-account email) with the permissions *View financial data* and *Manage orders and subscriptions*. Also enable the **Google Play Android Developer API** in that Google Cloud project. (Permissions can take up to a few hours to apply.)
2. **Entitlement key pair**: open `keygen.html`, press *Generate*. The PRIVATE key becomes the Worker secret `ENTITLEMENT_SIGNING_KEY`; the PUBLIC key goes into the app (`app/src/play/res/raw/entitlement_public_key.pem`).
3. A **Cloudflare account** (the free plan is enough).

## Deploy (no command line needed)
Cloudflare dashboard -> Workers & Pages -> Create -> *Hello World* -> Deploy -> *Edit code* -> replace everything with the content of `worker.js` -> Deploy.
Then Settings -> Variables and Secrets:

| Name | Type | Value |
|---|---|---|
| `GOOGLE_SA_JSON` | Secret | the whole service-account JSON file |
| `ENTITLEMENT_SIGNING_KEY` | Secret | private key from `keygen.html` |
| `ALLOWED_PACKAGE` | Text | `com.smartmanager.installments.app` |
| `ALLOWED_PRODUCTS` | Text | `smartmanager_pro` (your subscription id) |
| `GRACE_DAYS` | Text | grace period you set in Play Console (default 7) |
| `TRIAL_OFFER_IDS` | Text | id of your free-trial offer, e.g. `freetrial7d` (label only) |

The worker URL (`https://<name>.<account>.workers.dev`) goes into the app build as `PLAY_BACKEND_URL`.
Health check: open `<url>/health` -> `{"ok":true}`. Add a Cloudflare rate-limiting rule on `/v1/entitlement` (for example 60 requests / minute / IP).

## API
`POST /v1/entitlement` `{"packageName": "...", "purchaseToken": "..."}` -> a signed entitlement (`{alg, fmt:"SMI-ENT", kid, payload, sig, v}`).
Errors: 400 invalid input, 403 wrong product, 404 unknown token, 502 Google unavailable / service-account problem. The app treats errors as
"could not verify" and keeps the last confirmed entitlement until it runs out by itself; it never locks a customer because of a network error.

## Tests
`npm test` (Node 18+): Google responses are mocked; checks every subscription state, acknowledgement rules (never acknowledges PENDING), signature
verification, input validation and Google outages. `core` also has an interop test (`BackendInteropTests`) that verifies entitlements signed by this
worker with the Kotlin verifier used by the app.

## Accounts (optional): Google sign-in and e-mail accounts
Adds `/v1/auth/*`, `/v1/account*` and the web page `/account-deletion`. Needs a D1 database (`schema.sql`), `GOOGLE_WEB_CLIENT_ID`, `RESEND_API_KEY`, `MAIL_FROM`.
Full setup, security design and policy notes: `docs/PLAY_ACCOUNTS.md`. Tests: `npm test` needs Node 22+ (the D1 SQL is tested on `node:sqlite`).
