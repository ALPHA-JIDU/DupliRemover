# Duplicate Finder (Android)

A privacy-first native Android app that finds and safely removes duplicate files on your phone. Everything runs 100% offline — no internet permission, no ads, no accounts.

---

## Simple Guide (No Coding Required)

You do **not** need to install Android Studio or write any code to get an installable `.apk` file.

### How to get the APK from GitHub
1. Push this project to your GitHub repository (using the **GitHub** button in AI Studio).
2. On GitHub, open the **Actions** tab at the top of your repository.
3. Click the latest **Android Build & Release** run (wait until it shows a green checkmark).
4. Scroll to the bottom under **Artifacts** and download **`duplicate-finder-debug-apk`**.
5. Unzip it on your phone or computer and install `app-debug.apk`.

### What is inside this repository?
Everything is already arranged in the standard Android folder layout:

- `app/` — The Android app itself (Kotlin host code, HTML/CSS/JS screens, icons, permissions, unit tests).
- `.github/workflows/build.yml` — Automatically builds your APK on GitHub every time you push.
- `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/` — Standard Android build setup files.
- `src/`, `index.html`, `package.json`, `vite.config.ts` — The browser preview workspace for AI Studio (ignored by the Android build).

---

## App Features

- **4 scan mode buttons:**
  1. **1. Size only** — Fastest scan, groups files with the exact same byte size.
  2. **2. Head & tail 64 KB** — Compares SHA-256 of the first and last 64 KB of each file.
  3. **3. Full SHA-256** — Checks every file byte-for-byte directly.
  4. **All 3 stages (Mixed)** — Recommended pipeline: Size → Head & tail 64 KB → Full SHA-256.
- **Scan another button:** Always unlocked once a scan completes, is stopped, or results exist — switch folders or scan modes immediately.
- **Bookmarks & Favorites:**
  - Star any file in Results or Preview to save it to the **Saved** tab.
  - Bookmarked files are automatically protected during **Keep oldest** / **Keep newest** auto-select.
  - Star picked folders on the **Scan** tab for quick one-tap scanning later.
- **Safety rules (enforced in Kotlin):**
  - Nothing is selected until you choose.
  - At least one copy in every duplicate group always stays.
  - Even if you scan with Size only or Head & tail, Kotlin re-checks full SHA-256 equality between each removed file and its kept copy before moving anything.
  - Delete moves files into a same-volume recycle bin (`.DuplicateFinderBin`).
  - Restoring never overwrites an existing file (`file (restored 1).ext`).
- **Privacy & Controls:**
  - Zero `INTERNET` permission; all external URLs blocked in `WebView`.
  - Background scanning notification with Pause, Resume, and Cancel.
  - SQLite hash cache (by path, size, and modified time).
  - Category filters (`All`, `Bookmarks`, `Photos`, `Videos`, `Audio`, `Documents`, `APKs`, `Others`), sorting, preview, open-with, excluded folders, and System/Light/Dark mode.

---

## Technical Overview

- **Host:** Kotlin (`minSdk 30` / Android 11, `targetSdk 35`), no Jetpack Compose.
- **UI:** Plain HTML, CSS, and JavaScript in `app/src/main/assets/`, loaded via `WebViewAssetLoader`.
- **Bridge:** Minimal `@JavascriptInterface` (`AndroidBridge`).
- **Tests:** JUnit 4 unit tests in `app/src/test/java/com/duplicatefinder/`:
  - `DuplicateScannerTest.kt` (all 4 scan modes, skip rules, symlinks, hash cache)
  - `SafetyPolicyTest.kt` (keep-one-copy rule, modified file check, missing kept copy, size-only safety block)
  - `RecycleBinManagerTest.kt` (same-volume storage, never-overwrite restore, delete forever, empty bin)

Run locally (optional, if Android SDK / Gradle are installed):
```bash
gradle testDebugUnitTest
gradle assembleDebug
```

---

## Optional: Signed Release APKs on GitHub

Whenever you push a version tag like `v1.0.0`, GitHub Actions builds a **signed release APK** and attaches it to a GitHub Release automatically.

1. Create a release keystore (one time, on your computer):
   ```bash
   keytool -genkeypair -v -keystore release.keystore -alias duplicate-finder -keyalg RSA -keysize 2048 -validity 10000
   ```
   Never commit `release.keystore` to GitHub (`.gitignore` already blocks it).

2. Base64-encode the keystore:
   - **macOS:** `base64 -i release.keystore | tr -d '\n' | pbcopy`
   - **Linux:** `base64 -w 0 release.keystore`
   - **Windows (PowerShell):** `[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.keystore")) | Set-Clipboard`

3. In GitHub, open **Settings → Secrets and variables → Actions → New repository secret** and add:
   - `KEYSTORE_BASE64` — the Base64 text from step 2
   - `KEYSTORE_PASSWORD` — your keystore password
   - `KEY_ALIAS` — e.g. `duplicate-finder`
   - `KEY_PASSWORD` — your key password

4. Tag and push a release:
   ```bash
   git tag v1.0.0
   git push origin v1.0.0
   ```
