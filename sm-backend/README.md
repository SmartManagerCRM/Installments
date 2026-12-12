# SmartManager activation backend

Cloudflare Worker + D1 (no dependencies). Provides: passwordless e-mail accounts, server-authoritative free trial, signed entitlements, hosted-checkout payments (Dodo Payments adapter behind a provider interface), webhook processing, and the **Application Activations** admin API/page.

**It never receives business data** (the retailer's customers, contracts, payments). Only: e-mail, installation id, a random per-app device key (stored hashed), app version, plan/payment records.

## Deploy (you do this – nothing is deployed yet)
1. `npm i -g wrangler`, `wrangler d1 create smartmanager-activation`, copy `wrangler.toml.example` → `wrangler.toml` and fill the database id.
2. `wrangler d1 execute smartmanager-activation --file=schema.sql --remote`
3. Generate the entitlement key pair offline with `../play-backend/keygen.html`. Private → `wrangler secret put ENTITLEMENT_SIGNING_KEY`. Public → replace `app/src/main/res/raw/activation_public_key.pem` and rebuild the app.
4. Secrets: `APP_SECRET` (long random), `RESEND_API_KEY` (+ `MAIL_FROM` var, verified sender domain), `DODO_API_KEY`, `DODO_WEBHOOK_SECRET`, `ADMIN_TOKENS`.
   `ADMIN_TOKENS` = JSON `{"alice":"<sha256 hex of alice's token>"}` – generate a long random token per admin, store only its SHA-256 in the secret (`printf %s TOKEN | sha256sum`). Put `/admin*` behind Cloudflare Access as an extra layer (recommended).
5. Plans: insert rows into `plans` (`provider_product_id` = the product id you created in Dodo). Example in `test/helpers.js` (`seedPlans`).
6. In Dodo: webhook endpoint `https://<worker>/v1/webhooks/dodo`, events: `payment.succeeded`, `payment.failed`, `subscription.active|renewed|expired|failed`, `refund.succeeded`. Start with `DODO_ENV=test`.
7. Build the app with `activationUrl=https://<worker>` (`app/play.properties` or env `SMI_ACTIVATION_URL`).

## API
| Endpoint | Auth | Purpose |
|---|---|---|
| `POST /v1/installations/register` | – | start trial (first call) / get signed entitlement |
| `POST /v1/entitlement/refresh` | device key | refresh signed entitlement |
| `POST /v1/auth/otp/request`, `/verify` | – | passwordless sign-in (verify links the installation) |
| `POST /v1/auth/signout`, `GET /v1/account` | session | |
| `GET /v1/plans`, `POST /v1/checkout`, `GET /v1/payments/:ref` | session (plans: none) | hosted checkout |
| `POST /v1/purchases/restore` | session | restore PLAN on a new phone |
| `POST /v1/webhooks/dodo` | signature | payment events |
| `GET /admin`, `/admin/api/*` | admin token | Application Activations |

Security: OTP 6 digits, hashed, 10 min, 5 attempts, 1/min and 5/h per e-mail, per-IP limits; webhook = Standard Webhooks HMAC + 5 min timestamp window + **server-side verification with the provider** + idempotency (`webhook_events`, unique `payment_id`); entitlements signed ES256 and bound to one installation id; admin tokens compared by hash in constant time; every admin write is audited **in the same DB transaction** as the change.

Tests: `npm test` (Node 22; the real SQL runs on SQLite via `node:sqlite`).
