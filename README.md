# VLTD Automation (Android APK)

Android companion app for authorized VLTD Fitment Centers (RFCs) to streamline **Vahan Parivahan VLTD Maker** and **GPSBull OTA** workflows with a clean **CGM Automation-inspired UX** (`Automate` / `Browser` / `Settings` bottom navigation, dark slate toolbar, Material Cards, persistent alert banner, live Activity Log, and verified in-app GitHub updates).

## Features (`v1.1.0`)

1. **Clean 3-Tab Navigation (`Automate` / `Browser` / `Settings`):**
   - **Automate:** Mode toggle (`Add VLTD` | `Activation` | `Receipt`), live **Portal Sessions** status card, clean Material Cards with monospace previews, and full-width primary action CTAs.
   - **Browser:** Full-screen built-in dual-session portal browser (`Vahan Session` + `GPSBull OTA`) kept alive in parallel (`INVISIBLE` tab mode so sessions never reload or drop, and error screenshots stay measurable).
   - **Settings:** **App Updates** card, **GPSBull OTA Login** (encrypted on-device), **Workflow & Session Settings**, **Saved Files**, and persistent timestamped **Activity Log**.

2. **Add New VLTD (`sldfittingDetails.xhtml`):**
   - **GPSBull AI `Ask Bot` shortcut (`+91 8796164767`):** Launches WhatsApp Business / WhatsApp directly with your IMEI to fetch `*Details*` quickly, then `Paste` auto-extracts `Vahan:`, `IMEI`, and `ICCID`.
   - Live monospace **Parsed Mapping Preview** card (`TRIPPLE7BULL INNOVATIONS PVT LTD` | `GPSBULL-4G` | `Growspace` | Vehicle details).
   - Auto-selects `ADD NEW VLTD` -> `TRIPPLE7BULL` -> `GPSBULL-4G` -> fills Serial & verifies IMEI/ICCID auto-fill.
   - If IMEI/ICCID fails to auto-populate or an error appears, shows a **Persistent Alert Banner** and saves an error screenshot locally (`Pictures/VLTD_Errors/`).
   - Auto-selects `Growspace`, fills **Old Vehicle** (`Reg No`) or **New Vehicle** (`Chassis No`, `Engine Last 5`, default `Gujarat` + 38 Gujarat RTOs), clicks `Get Details`, and auto-opens the **Browser** tab for manual **Save / Close / OTP**.

3. **VLTD Activation & Official GPSBull OTA (`vltdactivation.xhtml` + `iotportal.gpsbull.com:8443/ota/send`):**
   - Live 7-check status dashboard (`Login`, `PVT`, `Health`, `EMR ON`, `EMR OFF`, `E-SIM`, `ACTV SMS`).
   - Polls for `E-SIM Details` to turn green, extracts IMEI and the 6-digit `ACTV` code, sends the official `VLTD Activation` OTA command on GPSBull (`State: Gujrat`), and waits for `completed` + `OK` in Recent Commands.
   - Monitors real device packets until all 7 checks turn green, then pre-fills the final checkboxes + Customer Name & Mobile and pauses for manual **OTP**.

4. **Fitment Receipt Download, Rename & Upload (`fitmentReceipt.xhtml` + `uploadretrofitmentletter.xhtml`):**
   - Downloads the Fitment Receipt PDF using active WebView cookies and saves it as `Downloads/VLTD_Receipts/Fitment_Receipt_<VEHICLE_NO>.pdf`.
   - Automates selecting the matching vehicle on `Upload Fitment Letter`, attaching the renamed PDF, and submitting the upload.

5. **Hardened In-App Update Checker:**
   - Top-right toolbar menu (`Check for Updates`) + **Settings → App Updates** card + silent launch check.
   - Custom **Update Available** dialog showing version badge, release notes, live download progress, and 1-tap APK install.
   - Security checks matching CGM's `UpdateManager`: trusted GitHub HTTPS host allowlist, no `Authorization` header forwarded to CDN redirects, 80 MB limit, ZIP + `AndroidManifest.xml` check, and SHA-256 **signing-certificate verification** against the installed APK.

## Latest Release
- **APK:** [VLTD-Automation-v1.1.0.apk](VLTD-Automation-v1.1.0.apk) (also attached to GitHub Releases).

## Publishing a New Update
1. Bump `versionCode` and `versionName` in `app/build.gradle.kts` and rebuild `assembleDebug`.
2. Update `version.json` with the new `versionCode`, `versionName`, `changelog`, and `apkUrl`.
3. Push to `main` and create a GitHub Release (e.g., `v1.2.0`) with the signed `.apk` attached.
   - *Note:* If this repository is **Private**, either make it **Public** for zero-config updates across phones, or enter a read-only GitHub token in **Settings → App Updates**.
