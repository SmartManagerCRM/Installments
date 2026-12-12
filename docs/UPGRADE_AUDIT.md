# Phase 1 – Audit (before any change)

Scope: SmartManager Installments upgrade (accounts, activation, trial, payments, backup). Written before code changes.

## 1. Architecture
- Native Android, Kotlin 2.0, Compose/Material3, Room 2.6.1 (DB schema **v1**), minSdk 26, compile/targetSdk 36, AGP 8.9.3. Fully offline, no `INTERNET` permission in the direct edition today.
- Modules: `:core` (pure Kotlin, JVM tests – money, schedules, licensing verifier, backup codec, subscription policy), `:app`, `:billing`, `:accounts` (Play edition only).
- Edition seam `EditionRuntime`: direct edition returns `null` (legacy license path); Play edition (`-Pedition=play`) uses Play Billing + backend.

## 2. Database / storage
- Room DB with customers, products, contracts, items, installments, payments, allocations, promises, reminders, settings, audit, license, sync meta. License + sync meta are device-bound and excluded from backups.
- Secrets: install secret wrapped by Android Keystore. No passwords/keys in the DB.

## 3. Activation / licensing (MUST be preserved)
- Offline ES256 device-bound licenses (`SMI-LIC`), verified by `LicenseVerifier` against the bundled public key ring (`license_public_key.pem`, kid `e360689d`). `LicenseManager`, `WriteGuard`, `ActivationScreen`, `LicenseBanner`, Settings → License.
- Generator is the offline JavaScript License Manager (private keys never in repo/app).
- Lifetime licenses are valid forever offline. **Nothing in this upgrade modifies, migrates or invalidates them.**

## 4. Existing backup
- `BackupService` + core `BackupCodec` (`smi-backup` format v1): gzip(header + JSON tables), optional passphrase AES-256-GCM (PBKDF2 210k). Manual only, via SAF file picker. Restore: validation, consistency checks, safety copy in app-private folder, single Room transaction (all-or-nothing). Newer-schema backups refused.
- Gaps vs. requirements: no recovery key, no automatic/scheduled backup, no history, no rotation, no folder destination, no Keystore protection, safety copy unencrypted.
- Decision: keep v1 readable forever; add format **v2** (always encrypted, AES-256-GCM, random data key wrapped twice: by a recovery key (shown once, never sent anywhere) and — on-device — by an Android-Keystore key). Snapshot comes from the existing single-transaction logical export (consistent), not a live file copy. History kept in a separate JSON file (no Room migration).

## 5. Website (smartmanager.me) – read-only inspection
- Hostinger Node.js site (Next.js App Router, `/admin/login` exists). Source code is **not available** to this session (no git link, `public_html` holds only `.htaccess`). Env var names only were seen (values masked).
- Therefore the "Application Activations" admin section **cannot be safely merged into that admin**. No production change was or will be made. A standalone admin page + API ships in the new backend, with integration instructions.

## 6. Files to modify / new modules
- Modify: `core/backup/*` (new V2 codec), `data/repo/BackupService.kt` (v1 kept), `ui/settings/BackupSection.kt`, `App.kt`, manifest, strings (AR/FR/EN), CI.
- New: `core/backup/BackupV2.kt`, `data/backup/*` (manager, destinations, history, worker), `sm-backend/` (Cloudflare Worker + D1), access/account client + screens (later phases).

## 7. Compatibility risks
| Risk | Mitigation |
|---|---|
| Backup format change | v1 files still restore; v2 has `formatVersion`; unknown versions refused |
| Restore corrupts data | validate → consistency check → encrypted safety backup → single transaction → rollback |
| Adding INTERNET to direct edition | only when a backend URL is configured; blank ⇒ legacy behaviour |
| Account linking vs legacy licenses | legacy license always wins; claims need admin approval, never from an unverified string |
| Trial abuse on reinstall | server-side device hash + verified identity; documented as imperfect |
| Cloud-provider SAF behaviour | cannot be tested here; manual fallback; flagged unverified |

## 8. Out of reach from this environment (must be stated at delivery)
Backend deployment, D1 creation, Resend/Dodo secrets, DNS, real-device and real cloud-provider tests, integration into the production site.
