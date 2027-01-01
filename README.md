# VLTD Automation (Android APK)

Android companion app (Android 7–15 / API 24–35) for authorized VLTD Fitment Centers (RFCs) to streamline **Vahan Parivahan VLTD Maker** and **GPSBull OTA** workflows with a **CGM-matched Slate (`#161E27`) & Warm Bronze (`#8A6834`) theme**, CGM typography/font sizing, crisp adaptive + monochrome + full-density (`mdpi`–`xxxhdpi`) launcher icons, edge-to-edge Android 15 layout support, 3-tab Bottom Navigation (`Automate` / `Browser` / `Settings`), Doze-resilient **All-Day Background Vahan Keep-Alive**, live Activity Log, and hardened GitHub updates.

## Features (`v1.3.4`)

1. **CGM Theme, Font Sizing & 3-Tab Navigation (`Automate` / `Browser` / `Settings`):**
   - **Automate:** Mode toggle (`Add VLTD` | `Activation` | `Receipt`), live **Portal Sessions** card with all-day keep-alive status, clean 12dp CGM Material Cards, monospace parsed preview, substring-searchable State & Gujarat RTO dropdowns, and always-visible live status strip.
   - **Browser:** Opens the Vahan Login panel directly by default (automatically bypassing `sessionExpire.xhtml`), features a clean CGM bar (`Login` | `Reload` | `Shot` | `Go Automate`), auto-fills encrypted Vahan User ID & Password safely on `welcome.xhtml` (focusing CAPTCHA for manual entry), keeps GPSBull OTA 100% automated in the background, and auto-recovers from Parivahan HTTP 502/503/504/AJAX glitches.
   - **Settings:** **App Updates** card, **Vahan Portal Login (Auto-Fill)** & **GPSBull OTA Login** (encrypted on-device, never hardcoded or echoed back in cleartext), **Workflow & All-Day Session Settings** (with live keep-alive ping counter, 1-tap Battery Unrestricted shortcut, and clear-secrets / clear-drafts controls), **Saved Files** manager, and sanitized timestamped **Activity Log**.

2. **Add New VLTD (`sldfittingDetails.xhtml`):**
   - **Direct Vahan Serial or Optional `*Details*` Paste:** Enter or paste a Vahan Serial Number directly at the top, or paste a full `*Details*` message block to auto-extract `Vahan:`, `IMEI`, and `ICCID` (handling WhatsApp bold formatting & invisible characters).
   - Auto-selects `ADD NEW VLTD` -> `TRIPPLE7BULL` -> `GPSBULL-4G` -> fills Serial & verifies IMEI/ICCID auto-fill with PrimeFaces AJAX/BlockUI idle detection.
   - Captures crisp error screenshots locally (`Pictures/VLTD_Errors/`) and alerts immediately on IMEI/ICCID or validation errors.
   - Auto-selects `Growspace` (`SelectCheckboxMenu`), fills **Old Vehicle** (`Reg No`) or **New Vehicle** (`Chassis No`, `Engine Last 5`, default `Gujarat` + 38 Gujarat RTOs), clicks `Get Details`, and opens the **Browser** tab for manual **Save / Close / OTP**.

3. **VLTD Activation & Official GPSBull OTA (`vltdactivation.xhtml` + `iotportal.gpsbull.com:8443/ota/send`):**
   - Live 7-check status dashboard (`Login`, `PVT`, `Health`, `EMR ON`, `EMR OFF`, `E-SIM`, `ACTV SMS`).
   - Polls for `E-SIM Details` to turn green, extracts IMEI and the 6-digit `ACTV` code, sends the official `VLTD Activation` OTA command on GPSBull (`State: Gujrat`), and verifies the **new** command row (`completed` + strict `OK` ACK via pre-send snapshot diffing).
   - Monitors real device packets until all 7 checks turn green, then ticks consent checkboxes, pre-fills Customer Name & Mobile, and pauses for manual **OTP**.

4. **Fitment Receipt Download, Rename & Upload (`fitmentReceipt.xhtml` + `uploadretrofitmentletter.xhtml`):**
   - Captures the Fitment Receipt PDF (direct download, popup window, embedded PDF, or in-page POST/blob chunked transfer) with `%PDF-` magic-header & 15 MB cap validation, saving cleanly as `Downloads/VLTD_Receipts/Fitment_Receipt_<VEHICLE_NO>.pdf` (overwriting prior app-owned duplicates).
   - Automates selecting the matching vehicle on `Upload Fitment Letter`, attaching the renamed PDF via one-shot `onShowFileChooser` / chunked DataTransfer fallback, and submitting the upload.

5. **Security & Hardening:**
   - **Strict WebView Isolation:** `allowFileAccess=false`, `allowContentAccess=false`, no third-party cookies, strict HTTPS origin allowlists (`*.parivahan.gov.in` and `iotportal.gpsbull.com:8443` / `bullaws.gpsbull.com:63443`), and `@JavascriptInterface` bound exclusively to Vahan with per-call origin verification.
   - **Encrypted Secrets & Backup Rules:** Vahan & GPSBull credentials, optional GitHub token, and sensitive vehicle/PII drafts are encrypted via a direct Android Keystore AES-256-GCM vault with AAD binding (with one-time migration from legacy `EncryptedSharedPreferences`, never written to plaintext disk fallback), excluded from cloud/D2D backup (`data_extraction_rules.xml` & `backup_rules.xml`), and masked in logs.
   - **Hardened Networking & FileProvider:** Production `network_security_config.xml` trusts system CAs only (user CAs restricted to `<debug-overrides>`); `file_paths.xml` is scoped strictly to `vltd_errors/`, `vltd_receipts/`, and `updates/`.
   - **Fail-Closed In-App Updater:** Repo-scoped GitHub HTTPS host allowlist, no `Authorization` header forwarded to CDN redirects, 80 MB cap, ZIP + `AndroidManifest.xml` validation, anti-downgrade versionCode check, and fail-closed SHA-256 signing-certificate verification.

## Building & Verification
Uses the bundled Gradle 8.13 wrapper (`JDK 17`, Android SDK `35`):
```bash
./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug
./gradlew --no-daemon assembleRelease
```
- **Release Signing (Optional):** Provide `VLTD_KEYSTORE_PATH`, `VLTD_KEYSTORE_PASS`, `VLTD_KEY_ALIAS`, and `VLTD_KEY_PASS` via environment variables or a local (gitignored) `keystore.properties` file (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Release builds enable R8 minification, resource shrinking, and v2+v3 APK signing.

## Latest Release
- **APK:** [VLTD-Automation-v1.3.4.apk](https://github.com/ddrchromebook-tech/VLTD/releases/latest) (attached to GitHub Releases).

## Publishing a New Update
1. Bump `versionCode` and `versionName` in `app/build.gradle.kts` and build with the **same signing keystore** (`assembleRelease` with release keystore configured, or `assembleDebug` only for internal testing).
   - *Important:* Because the in-app updater enforces SHA-256 signing-certificate verification, migrating devices from a debug-signed APK to a release-signed keystore requires a one-time manual reinstall.
2. Update `version.json` with the new `versionCode`, `versionName`, `changelog`, and GitHub Release `apkUrl`.
3. Push to `main` and create a GitHub Release (e.g., `v1.2.0`) with the signed `.apk` attached.
   - *Note:* If this repository is **Private**, either make it **Public** for zero-config updates across phones, or enter a read-only GitHub token in **Settings → App Updates**.
