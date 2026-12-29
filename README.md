# VLTD Automation (Android APK)

Android companion app for authorized VLTD Fitment Centers (RFCs) to streamline **Vahan Parivahan VLTD Maker** and **GPSBull OTA** workflows with persistent dual WebViews, local error screenshot capture, renamed Fitment Receipt downloads, and in-app GitHub update checking.

## Features

1. **Dual Persistent Sessions (`Vahan` + `GPSBull OTA`):**
   - Separate live WebViews keep both sessions active simultaneously without losing state while switching tabs.
   - Foreground Vahan keep-alive heartbeat (every 4 minutes) + automatic local draft saving so typed inputs survive session expiry.
   - Encrypted local storage (`EncryptedSharedPreferences`) for optional GPSBull auto-login credentials and optional private-repo update token.

2. **Add New VLTD (`sldfittingDetails.xhtml`):**
   - Paste WhatsApp device details block to automatically extract the `Vahan:` serial (`GPSB4GA...`), `IMEI`, and `ICCID`.
   - Auto-selects `ADD NEW VLTD` -> `TRIPPLE7BULL INNOVATIONS PVT LTD` -> `GPSBULL-4G` -> fills Serial & verifies IMEI/ICCID auto-fill.
   - Captures and saves an error screenshot locally (`Pictures/VLTD_Errors/`) if IMEI/ICCID fails to auto-populate or an error appears.
   - Auto-selects `Growspace`, fills **Old Vehicle** (`Reg No`) or **New Vehicle** (`Chassis No`, `Engine Last 5`, default `Gujarat` + 38 Gujarat RTOs), clicks `Get Details`, and pauses for manual **Save / Close / OTP**.

3. **VLTD Activation & Official GPSBull OTA (`vltdactivation.xhtml` + `iotportal.gpsbull.com:8443/ota/send`):**
   - Live 7-check status dashboard (`Login`, `PVT`, `Health`, `EMR ON`, `EMR OFF`, `E-SIM`, `ACTV SMS`).
   - Polls for `E-SIM Details` to turn green, extracts IMEI and the 6-digit `ACTV` code, sends the official `VLTD Activation` OTA command on GPSBull (`State: Gujrat`), and waits for `completed` + `OK` in Recent Commands.
   - Monitors real device packets until all 7 checks turn green, then pre-fills the final checkboxes + Customer Name & Mobile and pauses for manual **OTP**.

4. **Fitment Receipt Download, Rename & Upload (`fitmentReceipt.xhtml` + `uploadretrofitmentletter.xhtml`):**
   - Downloads the Fitment Receipt PDF using active WebView cookies and saves it as `Downloads/VLTD_Receipts/Fitment_Receipt_<VEHICLE_NO>.pdf`.
   - Automates selecting the matching vehicle on `Upload Fitment Letter`, attaching the renamed PDF, and submitting the upload.

5. **In-App Update Checker:**
   - Dedicated **Check for Updates** button in the top bar and Settings dialog, plus silent check on launch.
   - Displays an **Update Available** dialog with changelog, live download progress, and 1-tap APK install.

## Publishing a New Update

Whenever you release a newer APK (e.g., `v1.0.1`):
1. Bump `versionCode` and `versionName` in `app/build.gradle.kts` and rebuild `./gradlew assembleDebug`.
2. Update `version.json` with the new `versionCode`, `versionName`, `changelog`, and `apkUrl`.
3. Push to `main` and create a GitHub Release (`v1.0.1`) with the built `.apk` attached.
   - *Note:* If this repository is **Private**, either make it **Public** for zero-config updates across devices, or enter a read-only GitHub token in the app's **Settings** dialog.
