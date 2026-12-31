# Changelog

All notable changes to the EarthLink Reseller V1 project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

> ℹ️ **Historical Archive:** For granular, workstream-by-workstream forensic changelogs covering pre-release development and the complete remediation era (v1.0.0 – v1.109.0), see [`docs/historical/CHANGELOG_V1_REMEDIATION_ARCHIVE.md`](docs/historical/CHANGELOG_V1_REMEDIATION_ARCHIVE.md).

---

## [Unreleased]

### Maintenance
- Consolidated root tracking documentation (`ISSUE_LOG.md`, `FUTURE_WORK.md`, `PROJECT_ROADMAP.md`, `CHANGELOG.md`) aligning repository topology with `AGENTS.md` and active post-V1 maintenance rules.

### Fixed & Hardened (Safety Workstreams WS1–WS9)
- **WS1 (XC-01, API-02)**: Statement correlation timezone aligned to `Asia/Baghdad` and deserialization mapped to API v0.7.0 keys (`deposit`, `withdrawal`, `balance`, `date`).
- **WS2 (API-03)**: Gateway activation HTTP 200 responses with missing `userIndex` mapped to `EarthlinkInconclusiveException` (`INCONCLUSIVE`) to preserve recovery path.
- **WS3 (FIN-02)**: Successive compound corrections compute delta against effective position (root + prior corrections) with idempotency return on zero-delta.
- **WS4 (OUT-01, OUT-05, FIN-03)**: Per-account active pending operation deduplication, strict caller abort on claim failure, and 250 IQD multiple boundary validation.
- **WS5 (CONC-04, CONC-05)**: Immediate `INCONCLUSIVE` exit for operations already in `RESOLVING` state; serialized cold-start recovery lock.
- **WS6 (ID-01)**: Local account provenance guard preventing live ISP gateway requests for unlinked/local-only accounts.
- **WS7 (ID-02, ID-03, ID-07)**: Conflicting username guard in phone matching (Stage 3) and collision quarantine for ambiguous names/phones during uTower imports.
- **WS8 (CONC-01)**: Downward pull sync wrapped in `DataOperationCoordinator.withOperation(DataOperationMode.REMOTE_APPLY)` for mutual exclusion.
- **WS9 (API-06)**: Double-checked token refresh locking on `tokenLock` with deterministic coroutine gate verification.

### Added
- 25 permanent regression tests across 9 workstream suites, elevating the verified test baseline to 607/607 passing (100% green).

---

## [1.77.0] (code 79) - 2026-12-31

### Added
- Added SAMM 6.x subscriber quick actions on `UserDetailScreenV2`: **Reset MAC** (`POST /api/v1/customers/{id}/reset-mac`), **Disconnect Session (CoA)** (`POST /api/v1/customers/{id}/disconnect`), and **Reconnect / Push Speed (CoA)** (`POST /api/v1/sessions/reconnect`), with confirmation dialogs for Reset MAC and Disconnect.
- Added live **Today & Lifetime Data Usage** (`GET /api/v1/customers/{id}/usage`) and **Wireless / Nano Signal** telemetry (`GET /api/v1/routers/wireless/by-user/{id}`) inside the SAMM subscriber detail card, plus pure byte/dBm formatting helpers in `SubscriberDisplayRules`.

### Changed
- Upgraded SAMM `extendSubscriberByDays` to use the official `POST /api/v1/customers/{id}/extend` endpoint (`invoice = "none"`, `payment = "unpaid"`), with automatic backward-compatible fallback to `PATCH /api/v1/customers/{id}` on HTTP 404/405 for older SAMM 5.x servers.

---

## [1.76.1] (code 78) - 2026-12-30

### Added
- Integrated SAMM `GET /api/v1/branches` and `GET /api/v1/price-lists?branch_id=<id>` to fetch per-plan wholesale `card_price` automatically and calculate subscription card costs (`activations × card_price`) inside the Financial Report and Smart Summary Card.
- Added per-plan cost formula display (`count × card_price = total`) in the SAMM live breakdown on `FinancialReportScreen`.

---

## [1.76.0] (code 77) - 2026-12-30

### Added
- Added Smart Financial Summary Card below the 6 status cards on `DashboardStatusScreen` showing current-month coverage range, elapsed/remaining days progress bar, dual profit indicators (Cash Net Profit and Accrual Profit), and Payments / Costs / Debts summary at a glance.
- Added full `FinancialReportScreen` with provider filter (`All` / `EarthLink` / `SAMM`), flexible period selectors (`Current Month`, `Previous Month`, `Last 2 Months`, `Last 3 Months`, `Pick Month` from last 12 months, and `Custom Date Range`), per-period manual extra cost editor, and Top 5 open debtors list.
- Added read-only SAMM 6.11.1 `GET /api/v1/reports/financial` and `GET /api/v1/reports/activations` integration alongside EarthLink account statement date-window aggregation and local Room range queries (zero database schema changes).
- Added `FinancialReportCalculatorTest` covering Baghdad timezone period resolution, contra-entry adjustments, dual profit math, history-only payment retention, statement date filtering, and SAMM report DTO deserialization.

---

## [1.75.1] (code 76) - 2026-12-30

### Changed
- Debounced local account search input (`200 ms`, immediate on clear) in `LocalAccountsViewModel` to avoid running two SQLite queries on every keystroke.
- Added `setRequiresBatteryNotLow(true)` and `setRequiresStorageNotLow(true)` constraints with `ExistingPeriodicWorkPolicy.UPDATE` to `LocalAutoBackupWorker`.
- Capped Sync Status audit log display query to the most recent 500 entries (`AuditRepository.getRecentAuditLogs(500)`) while preserving full stored audit history in SQLite.

---

## [1.75.0] (code 75) - 2026-12-30

### Added
- Added auto-loaded workspace SemVer & release hygiene rule in `.agents/rules/versioning.md` (linked from `AGENTS.md` §3).
- Added live app version display with tap-to-copy in `Settings → General → App Version` (`SettingsScreen.kt`).
- Replaced hardcoded `V1.0` footer in `LoginScreen.kt` with dynamic `AppBuildConfig.VERSION_DISPLAY` (`vX.Y.Z (N)`).
- Added R8-safe `VERSION_NAME`, `VERSION_CODE`, `formatVersionDisplay`, and `VERSION_DISPLAY` accessors to `AppBuildConfig`.
- Added a compact clear (`X`) button inside the SAMM API Token input (`SammSettingsSection.kt`) so the token can be cleared and replaced without wiping the Server URL.

### Changed
- **Performance & Battery Optimization:**
  - Paused Firestore realtime snapshot listeners when the app moves to background and resumed on foreground via `ActivityLifecycleCallbacks` in `EarthlinkApp.kt` and `SyncRepositoryImpl.kt`.
  - Updated periodic background `SyncWorker` schedule from 15 minutes to 30 minutes with `setRequiresBatteryNotLow(true)` and `ExistingPeriodicWorkPolicy.UPDATE`.
  - Replaced whole-file `readBytes()`/`writeBytes()` AES-GCM backup encryption and decryption in `BackupManager.kt` with 8 KB streaming cipher I/O (`streamCipherFile`) and cleaned up partial plaintext temp files on decryption failure.
  - Added `ThreadLocal<HashMap<String, SimpleDateFormat>>` caches in `SubscriberDisplayRules.kt`, `DashboardScreen.kt`, and `SharedComponents.kt` to avoid repeated formatter allocations.
  - Refactored `DashboardScreen` subscriber filtering/sorting into a 3-stage `remember` pipeline with precomputed match/date/sort fields and stable `LazyColumn` keys; added occurrence-suffixed duplicate-safe composite keys on `SearchScreen` and `StatusSubscribersScreen`.
  - Eliminated leaked `OkHttpClient` instances by reusing a lazy `refreshOkHttpClient` in `EarthlinkNetwork.kt`, adding `SammNetworkClient.close()`, closing temporary test clients in `SammSettingsSection.kt`, and closing replaced/invalidated clients in `SasGatewayRouter.kt`.

### Fixed
- Dashboard now automatically reloads live subscribers when SAMM API token or server URL changes (`sammConfigVersionFlow`), even when `ProviderAccessState` remains unchanged, without requiring an app restart.

---

## [1.74.0] (code 74) - 2026-12-10

### Security
- Upgraded SQLCipher from deprecated `net.zetetic:android-database-sqlcipher:4.5.4` to `net.zetetic:sqlcipher-android:4.13.0` for full 16 KB ELF/ZIP page-size compatibility on Android 15/16 devices while keeping SQLCipher v4 database compatibility and Room 2.7.0 (`androidx.sqlite:2.5.0`).

### Fixed
- Completed 5-phase code review remediation and 6 post-remediation audit gap fixes covering financial recovery, multi-provider isolation, auth/sync isolation, coroutine lifecycle races, and fabricated price defaults.

---

## [1.110.0] - 2026-10-07 — Multi-Provider Architecture & SAMM Integration

**Certified Baseline: `d95ea2c` | Test Corpus: 1034/1034 Green across 130 Test Suites**

### Added & Certified
- **Multi-Provider SAS Layer (`SasGateway` & `SasGatewayRouter`)**:
  - Unified SAS interface abstracting ISP operational commands (`create`, `activate`, `suspend`, `renew`, `changePlan`, `changePassword`).
  - Strict zero cross-provider fallback: failure on one provider fails closed without cascading.
  - Dynamically cached provider clients invalidating upon credential update.
- **Room Database Migration 18 ➔ 19 (`MIGRATION_18_19`)**:
  - Added `operationProvider TEXT NOT NULL DEFAULT 'EARTHLINK'` to `local_accounts` and `pending_external_operations`.
  - Guaranteed seamless backward-compatibility and zero data loss for production upgrades originating from schema v16 or v17.
- **Provider-Independent Authentication & Session Isolation**:
  - Support for 4 provider access states: `NONE`, `EARTHLINK_ONLY`, `SAMM_ONLY`, and `BOTH`.
  - Independent credential management in `EncryptedSharedPreferences` with secure token masking.
  - Feature gating disabling EarthLink-specific views (balance, deposit refill) when operating on SAMM.
- **Batch Provider Assignment with TOCTOU Protection**:
  - Room transaction-guarded batch assignment (`batchSetProvider`) preventing provider migration during in-flight operations.
- **SAMM 5.2.0 API & Live Data-Plane Verification**:
  - Validated OpenAPI 3.1.0 wire contract against live SAMM 5.2.0 server (`http://172.16.0.190`).
  - Certified live PPPoE data-plane session lifecycle, disconnect CoA (`ui_disconnect`), and dynamic rate-limiting (`plan_change_pool`) on MikroTik CHR routers (`CHR-SERVER` and `CHR-CLI`) and FreeRADIUS.

---

## [1.109.0] - 2026-08-22 — V1 Production Certified Baseline

**Final Independently Certified Baseline: `6d91dbd` | Test Corpus: 535/535 Green**

### Added & Certified
- **Zero-Trust Release Gating & Machine Certification (G8 / Phase 03)**:
  - Validated all 79 adversarial probe handlers against production invariant contracts.
  - Certified fail-closed execution, cryptographic release APK signing integrity (`earthlink_reseller_release.jks`), and ProGuard/R8 minification rules (`AppBuildConfig`).
- **G1 Crash & Process-Restart Durability**:
  - Single-writer hardware claim (`claimDispatch`) preventing duplicate external mutation dispatch.
  - 4-tuple correlation `(userID, operation, amount, timestamp ±90s)` against gateway statement upon app restart.
  - Automatic startup recovery sweep wired into `EarthlinkApp.onCreate` and background sync.
- **Financial History Immutability & Preservation**:
  - Direct physical row deletions from `local_ledger_entries` eliminated; `ON DELETE CASCADE` removed in Room migration 14.
  - Additive correction-by-difference (`correctsEntryId`) for ledger adjustments and reversals.
  - ISP subscriber deactivations/disappearances decouple into monotonic `isHistoryOnlySubscriber = true`, permanently preserving debt and payment histories.
- **G4 Lineage Linearization & Sync Safety**:
  - Generation advancement (`g4_local_generation`) on full dataset replacement/clear.
  - Same-transaction generation validation rejecting stale remote sync results.
  - Per-item SQLite outbox processing with poison-pill isolation and zero terminal dead-letter drops.
- **Deterministic Import & Identity (G5)**:
  - Deterministic fallback coordinate derivation for uTower archive imports (`import_${batchId}_${transactionsRead}`).
  - Proven two-device offline transaction convergence and idempotency under arrival-order variations.

---

## [1.0.0] - Initial Release Baseline
- Core reseller subscriber management, PPPoE credentials tool, and multi-package pricing.
- Offline-first Room database with SQLCipher AES-256 encryption at rest.
- Localized Arabic & English Material 3 interface.
