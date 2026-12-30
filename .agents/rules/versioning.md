---
trigger: always_on
description: Mandatory Semantic Versioning (X.Y.Z), monotonic Android versionCode, changelog, and indie release hygiene rules for EarthLink Reseller.
---

# Versioning & Release Hygiene Rule (SemVer `X.Y.Z` + Android `versionCode`)

Every AI agent and maintainer working in this repository MUST follow this rule whenever preparing a releaseable change or building a new APK.

---

## 1. Single Source of Truth

- **`app/build.gradle.kts`** owns both `versionCode` and `versionName`.
- UI and runtime code **MUST** read version information through `AppBuildConfig` (`AppBuildConfig.VERSION_NAME`, `AppBuildConfig.VERSION_CODE`, `AppBuildConfig.VERSION_DISPLAY`) — **never** reference raw `com.alamiry.earthlinkreseller.BuildConfig` directly in UI screens and **never** hardcode version strings such as `"V1.0"`.
- The app displays the live version in:
  - **Settings → General → App Version** (`SettingsScreen.kt`, tap to copy `vX.Y.Z (N)`).
  - **Login footer** (`LoginScreen.kt`).

---

## 2. Semantic Versioning (`X.Y.Z`) Decision Matrix

| Tier | Format Change | When to Use | Examples |
|:---|:---|:---|:---|
| **MAJOR (`X`)** | `(X+1).0.0` | **Requires explicit user approval.** Multiple major features, major overhaul, full redesign, or breaking architectural/data milestone | Complete UI overhaul, new billing architecture, major v2 transition |
| **MINOR (`Y`)** | `X.(Y+1).0` | One or more new user-facing features or meaningful new capabilities (backward-compatible) | Adding in-app version display, new screen/filter, new provider capability, new report/export option |
| **PATCH (`Z`)** | `X.Y.(Z+1)` | Bug fix, crash fix, hotfix, dependency/security patch, performance fix, or small text/layout tweak | Fixing a null crash, SQLCipher/library patch, fixing label alignment or Arabic wording |
| **NO BUMP** | Unchanged | Docs-only, tests-only, comments, CI/scripts, or intermediate WIP commits that do not ship a new build | Updating `AGENTS.md`, adding unit tests, refactoring test harness |

- **Tie-breaker:** When a single release contains mixed changes, always pick the **highest** applicable tier (`MAJOR > MINOR > PATCH`).
- **Explicit Approval Gate for `MAJOR (X)`:** Agents may bump `PATCH (Z)` and `MINOR (Y)` autonomously, but **MUST NEVER** increment `MAJOR (X)` without first asking the user and receiving explicit approval. If a change set looks worthy of a `MAJOR` bump, stop and ask the user for approval (or keep it at `MINOR` until approved).

---

## 3. Android `versionCode` Rule

- **`versionCode` is strictly monotonic:** On every version bump (whether `MAJOR`, `MINOR`, or `PATCH`), increment `versionCode` by **`+1`**.
- **NEVER** reset, reuse, or decrement `versionCode` (Android OS and Google Play reject in-place upgrades with an equal or lower `versionCode`).

---

## 4. One Bump Per Release (Anti-Inflation)

- Bump **once** per finalized, releaseable change set — **not** on every intermediate WIP commit.
- Before bumping, check whether the current `versionName` in `app/build.gradle.kts` has already been tagged/released:
  ```powershell
  git tag -l "v<versionName>"
  ```
  - **Tag exists** (already released): you **must** bump `versionName` (per §2) and increment `versionCode` by **`+1`**, and create a new `## [X.Y.Z] (code N) - YYYY-MM-DD` section in `CHANGELOG.md`.
  - **Tag does NOT exist** (current batch is still unreleased and was already bumped above the last released build): **reuse** the current `versionCode` and append changes under its `## [X.Y.Z]` section in `CHANGELOG.md` — **do not** double-increment `versionCode`. If scope grew before cutting the APK (for example, a `PATCH` fix turns into a `MINOR` feature), upgrade the `versionName` tier (`X.Y.(Z+1)` → `X.(Y+1).0`) without double-incrementing `versionCode`. Once the Release APK is built, create the annotated local tag `vX.Y.Z` (§5.5).

---

## 5. Indie Android Release Checklist

1. **Classify the change:** Pick `MAJOR` / `MINOR` / `PATCH` / `NO BUMP` and state the chosen tier + a 1-line reason in the commit message or summary. If `MAJOR (X)` is proposed, stop and obtain explicit user approval before modifying `app/build.gradle.kts`.
2. **Update `app/build.gradle.kts`:** Increment `versionCode` by `+1` and update `versionName` (`X.Y.Z`).
3. **Update `CHANGELOG.md`:** Add a dated section directly under `## [Unreleased]` using [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) categories (`Added`, `Changed`, `Fixed`, `Security`):
   ```markdown
   ## [X.Y.Z] (code N) - YYYY-MM-DD

   ### Added / Changed / Fixed / Security
   - Short user-meaningful bullet
   ```
   Do **not** rewrite or delete historical archived entries.
4. **Verify & Commit:** Run the relevant verification tests/builds, then commit cleanly (e.g., `chore(release): bump version to X.Y.Z (code N)` or include it in the finalized release commit).
5. **Tag on Distributable Release APK:** Whenever building a distributable Release APK, create an annotated **local** Git tag (push only when the user explicitly asks):
   ```powershell
   git tag -a vX.Y.Z -m "Release vX.Y.Z (code N)"
   ```
   Report the APK path, `versionName`, `versionCode`, file size, and `SHA-256`.
