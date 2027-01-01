# Localhost Portal & Simulator References Inventory (`e:\VLTD - Branch`)

> [!IMPORTANT]
> **Migration Status (Updated):** All **web portal** URLs (`http://localhost:4000/vltdmaker/vahan/...`), `UrlValidator.kt` allowlists, `network_security_config.xml` cleartext allowances, JS origin checks, cookies, messages, and unit tests have been migrated to **`https://vahan.parivahan.gov.in/vltdmaker/vahan/...`** (`*.parivahan.gov.in`, HTTPS-only). Only the configurable raw **AIS-140 TCP packet simulator** defaults (`localhost:9031` Primary / `:9032` Emergency) remain localhost-defaulted below.

Complete historical scan of every reference to `http://localhost:4000`, `localhost`, `127.0.0.1`, TCP simulator ports (`9031` Primary / `9032` Emergency), `/vltdmaker/vahan/*.xhtml`, and local portal/simulator configuration across the repository.

### Quick Port Summary
| Purpose | Default Host / URL | Port | Where Defined |
| :--- | :--- | :--- | :--- |
| **VLTD Maker Portal (HTTP)** | `http://localhost:4000/vltdmaker/vahan/...` | `4000` | `VahanConstants.kt` (`VAHAN_ORIGIN`), `UrlValidator.kt` (`VAHAN_HOST`, `VAHAN_PORT`) |
| **AIS-140 Primary TCP (`$LGN`, `$HEL`, `$PVT`)** | `localhost` | `9031` | `VahanConstants.kt` (`DEFAULT_SIM_HOST`, `DEFAULT_SIM_PRIMARY_PORT`), `VltdTcpClient.kt` (`DEFAULT_HOST`, `DEFAULT_PRIMARY_PORT`) |
| **AIS-140 Emergency TCP (`$EPB,EMR`, `$EPB,SEM`)** | `localhost` | `9032` | `VahanConstants.kt` (`DEFAULT_SIM_EMERGENCY_PORT`), `VltdTcpClient.kt` (`DEFAULT_EMERGENCY_PORT`) |

---

## 1. Production Source Code (Portal URLs, TCP Simulator Host/Ports, Origin Checks, Cookies & Automation)

### `app/src/main/java/com/vltd/automation/data/VahanConstants.kt`
- **L6–L14:** Localhost VLTD Portal URLs:
  - **L7:** `const val VAHAN_ORIGIN = "http://localhost:4000"`
  - **L8:** `const val VAHAN_BASE = "$VAHAN_ORIGIN/vltdmaker/vahan"`
  - **L9:** `const val VAHAN_HOME_URL = "$VAHAN_BASE/user/retrofitment/retrofitmenthome.xhtml"`
  - **L10:** `const val VAHAN_ADD_VLTD_URL = "$VAHAN_BASE/user/retrofitment/sldfittingDetails.xhtml"`
  - **L11:** `const val VAHAN_ACTIVATION_URL = "$VAHAN_BASE/user/retrofitment/vltdactivation.xhtml"`
  - **L12:** `const val VAHAN_RECEIPT_URL = "$VAHAN_BASE/user/report/fitmentReceipt.xhtml"`
  - **L13:** `const val VAHAN_UPLOAD_LETTER_URL = "$VAHAN_BASE/user/retrofitment/uploadretrofitmentletter.xhtml"`
  - **L14:** `const val VAHAN_LOGIN_URL = "$VAHAN_BASE/welcome.xhtml"`
- **L18–L19:** Session-expiry markers (`"welcome.xhtml"`, `"sessionExpire"`)
- **L28–L31:** Localhost AIS-140 VLTD Dual-Port TCP Simulator Defaults:
  - **L29:** `const val DEFAULT_SIM_HOST = "localhost"`
  - **L30:** `const val DEFAULT_SIM_PRIMARY_PORT = 9031`
  - **L31:** `const val DEFAULT_SIM_EMERGENCY_PORT = 9032`
- **L97:** Comment citing `sldfittingDetails.xhtml` (`#offCd_input`)

### `app/src/main/java/com/vltd/automation/data/AppPreferences.kt`
- **L197:** Comment referencing simulator defaults (`localhost:9031 / :9032`)
- **L198–L202:** `simHost` defaults to `VahanConstants.DEFAULT_SIM_HOST` (`"localhost"`) and sanitizes via `VltdTcpEndpoint.sanitizeHost()`
- **L204–L207:** `simPrimaryPort` defaults to `VahanConstants.DEFAULT_SIM_PRIMARY_PORT` (`9031`)
- **L209–L212:** `simEmergencyPort` defaults to `VahanConstants.DEFAULT_SIM_EMERGENCY_PORT` (`9032`)
- **L277–L281:** `currentSimulatorEndpoint()` builds `VltdTcpEndpoint(host = simHost, primaryPort = simPrimaryPort, emergencyPort = simEmergencyPort)`
- **L771–L773:** Preference keys `KEY_SIM_HOST = "sim_host"`, `KEY_SIM_PRIMARY_PORT = "sim_primary_port"`, `KEY_SIM_EMERGENCY_PORT = "sim_emergency_port"`

### `app/src/main/java/com/vltd/automation/simulator/VltdTcpClient.kt`
- **L17–L18:** Doc comments (`Primary port (default 9031)`, `Emergency port (default 9032)`)
- **L21–L23:** `VltdTcpEndpoint` constructor defaults (`host = DEFAULT_HOST`, `primaryPort = DEFAULT_PRIMARY_PORT`, `emergencyPort = DEFAULT_EMERGENCY_PORT`)
- **L41–L43:** Companion constants:
  - **L41:** `const val DEFAULT_HOST = "localhost"`
  - **L42:** `const val DEFAULT_PRIMARY_PORT = 9031`
  - **L43:** `const val DEFAULT_EMERGENCY_PORT = 9032`
- **L65:** `sanitizeHost()` fallback to `DEFAULT_HOST` (`"localhost"`)

### `app/src/main/java/com/vltd/automation/simulator/VltdSimulatorService.kt`
- **L114:** Default `VltdSimulatorSnapshot.lastDetail = "Simulator ready (localhost:9031 / :9032)"`
- **L243:** Doc comment (`Primary :9031, Emergency :9032`)
- **L277–L279:** Intent extra fallbacks (`VltdTcpEndpoint.DEFAULT_HOST`, `DEFAULT_PRIMARY_PORT`, `DEFAULT_EMERGENCY_PORT`)
- **L512:** Notification channel description referencing `"configured localhost/TCP server"`

### `app/src/main/java/com/vltd/automation/simulator/VltdPacketBuilder.kt`
- **L11–L12:** Doc comments (`Primary port (default 9031)`, `Emergency port (default 9032)`)

### `app/src/main/java/com/vltd/automation/security/UrlValidator.kt`
- **L8:** `private const val VAHAN_SCHEME = "http"`
- **L9:** `private const val VAHAN_HOST = "localhost"`
- **L10:** `private const val VAHAN_PORT = 4000`
- **L81–L96:** `parseSafeLocalVahanUrl()` validates exact `http://localhost:4000` origin (`VAHAN_SCHEME`, `VAHAN_HOST`, `VAHAN_PORT`)
- **L107:** `isTrustedVahanLoginUrl()` checks `cleanPath.endsWith("/welcome.xhtml")`
- **L115:** `isTrustedVahanUploadUrl()` checks `cleanPath.endsWith("/uploadretrofitmentletter.xhtml")`
- **L124–L130:** `isTrustedVahanBlobUrl()` validates `blob:http://localhost:4000/...`
- **L174, L178:** `isSafeExternalHttpsUrl()` explicitly blocks `localhost` and `*.localhost` for external HTTPS browser launches

### `app/src/main/java/com/vltd/automation/webview/AutomationScripts.kt`
- **L18–L30:** `vahanAutoFillLoginJs()` — checks `window.location.origin !== ${q(VahanConstants.VAHAN_ORIGIN)}` (`http://localhost:4000`) and `welcome.xhtml` pathname
- **L168:** Resilience hook comment (`localhost:4000 VLTD portal pages`)
- **L510–L542:** `vahanKeepAliveJs()` — fetches `/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml`, checks `welcome.xhtml` / `sessionexpire`
- **L675, L1182, L2609:** Workflow comments (`sldfittingDetails.xhtml`, `vltdactivation.xhtml`, `fitmentReceipt.xhtml`)
- **L2649:** `checkPrintableReceiptPageJs()` checks `fitmentreceipt.xhtml`
- **L2808:** `fetchReceiptPdfViaInPagePostOrBlobJs()` — `var expectedOrigin = ${q(VahanConstants.VAHAN_ORIGIN)};` (`http://localhost:4000`)

### `app/src/main/java/com/vltd/automation/MainActivity.kt`
- **L632:** Comment referencing localhost portal User-Agent
- **L705–L710, L3063:** Auto-redirect off `sessionExpire` to `welcome.xhtml`
- **L1219–L1220:** Unauthenticated check (`!checkUrl.contains("/vltdmaker/vahan/user/", ignoreCase = true)`)
- **L1229–L1230:** Clearing stale `SERVERID*` cookies on `VahanConstants.VAHAN_ORIGIN` (`http://localhost:4000`) and `${VahanConstants.VAHAN_ORIGIN}/vltdmaker`
- **L1397, L1414:** Logged-in URL check (`url.contains("/vltdmaker/vahan/user/", ignoreCase = true)`)
- **L1562:** Toast `"Localhost portal busy..."`
- **L1578–L1584:** Browser status bar labels for `sldfittingDetails.xhtml`, `vltdactivation.xhtml`, `fitmentReceipt.xhtml`, `uploadretrofitmentletter.xhtml`
- **L2427–L2429, L2582–L2584, L2662–L2664, L2704–L2705, L2727–L2749, L2927–L2929:** Simulate tab host/port UI wiring (`etSimHost`, `etSimPrimaryPort`, `etSimEmergencyPort`, `tvSimTargetBanner`) reading/persisting `prefs.simHost` / `simPrimaryPort` / `simEmergencyPort`
- **L3264–L3308:** Settings tab simulator host/port wiring (`etSettingsSimHost`, `etSettingsSimPrimaryPort`, `etSettingsSimEmergencyPort`) with fallbacks to `VahanConstants.DEFAULT_SIM_PRIMARY_PORT` (`9031`) and `VahanConstants.DEFAULT_SIM_EMERGENCY_PORT` (`9032`)

### `app/src/main/java/com/vltd/automation/webview/AutomationEngine.kt`
- **L333–L334:** Authenticated path check (`result.url.contains("/vltdmaker/vahan/user/", ignoreCase = true)`)
- **L991, L1001, L1222:** `vltdactivation.xhtml` page check & reload
- **L1380, L1498:** Comments referencing localhost portal activation status / auto-complete behavior
- **L1578, L1580:** Doc comments referencing `localhost:4000` and `localhost/TCP endpoint` in `pushAllFivePacketsAndRefresh()`
- **L2358:** `"Blocked untrusted receipt URL (non-localhost:4000 host)."`

### `app/src/main/java/com/vltd/automation/network/VahanKeepAliveClient.kt`
- **L35:** Doc comment referencing `localhost:4000 VLTD portal`
- **L321:** Redirect path check `path.contains("/vltdmaker/vahan/user/")`
- **L346–L348:** Body expiry checks (`sessionexpire`, `welcome.xhtml`)

### `app/src/main/java/com/vltd/automation/service/VahanSessionKeepAliveService.kt`
- **L119, L639:** Comments referencing `localhost:4000` / portal idle timeout
- **L553, L561:** Notification channel descriptions (`"localhost:4000 VLTD..."`, `"localhost:4000 portal..."`)

### `app/src/main/java/com/vltd/automation/util/NetworkResilience.kt`
- **L15, L67:** Comments referencing localhost portal
- **L201–L217:** Friendly transport error strings (`"Portal server temporary error..."`, etc.)

### `app/src/main/java/com/vltd/automation/storage/LocalMediaStorage.kt`
- **L292:** Doc comment referencing `localhost:4000 VLTD portal hops`

---

## 2. Manifest, Network Config, Resources & Documentation

- **`app/src/main/res/xml/network_security_config.xml` (L3, L8–L11):** `<base-config cleartextTrafficPermitted="false">` with `<domain-config cleartextTrafficPermitted="true">` strictly for `localhost` (L9) and `127.0.0.1` (L10) — all other hosts remain HTTPS-only
- **`app/src/main/AndroidManifest.xml`:**
  - **L25:** `android:usesCleartextTraffic="false"` (cleartext enabled solely for `localhost` / `127.0.0.1` via `network_security_config.xml`)
  - **L82:** `VahanSessionKeepAliveService` `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` (`"Maintain active localhost:4000 VLTD Maker login session..."`)
  - **L91:** `VltdSimulatorService` `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` (`"...configured localhost TCP simulator ports"`)
- **`app/src/main/res/layout/activity_main.xml`:**
  - **L1032:** `tvSimTargetBanner` (`@string/sim_target_default`)
  - **L1142–L1186:** Simulate tab inputs `etSimHost`, `etSimPrimaryPort`, `etSimEmergencyPort`
  - **L2200–L2244:** Settings tab inputs `etSettingsSimHost`, `etSettingsSimPrimaryPort`, `etSettingsSimEmergencyPort`
- **`app/src/main/res/values/strings.xml`:**
  - **L94:** `sim_target_default` (`"Target: localhost | Primary :9031 | Emergency :9032"`)
  - **L104–L106:** `hint_sim_host` (`"TCP Server Host (default: localhost)"`), `hint_sim_primary_port`, `hint_sim_emergency_port`
  - **L120:** `desc_sim_manual_push` (`"Primary (:9031): LGN, HEL, PVT • Emergency (:9032): SOS ON (EMR), SOS OFF (SEM)"`)
  - **L132:** `desc_sim_settings` (`"...localhost testing... adb reverse tcp:4000 tcp:4000 && adb reverse tcp:9031 tcp:9031 && adb reverse tcp:9032 tcp:9032"`)
  - **L155:** `cd_vahan_webview` (`"Localhost VLTD Maker portal browser"`)
- **`README.md` (L3, L10, L18–L20, L22, L24, L32):** Feature descriptions (`http://localhost:4000/vltdmaker/vahan`, `localhost:9031` / `:9032`, `adb reverse` for ports `4000`/`9031`/`9032`, `http://localhost:4000` allowlist)
- **`commands.md` (L74):** Heading referencing Localhost (`http://localhost:4000`) 7 Activation Checks (`vltdactivation.xhtml`)

---

## 3. Unit Tests (`app/src/test/java/com/vltd/automation/`)

- **`SecurityAndStorageTest.kt` (L20–L75, L107–L110, L116–L142, L250–L254):** Assertions testing `UrlValidator` (`http://localhost:4000`, `127.0.0.1`, `[::1]`, `localhost`) & `isVahanSessionExpiredUrl`
- **`VahanKeepAliveClientTest.kt` (L43–L144):** Tests keep-alive classification & cookies on `http://localhost:4000` URLs
- **`AutomationScriptsTest.kt` (L217–L218):** Verifies `vahanAutoFillLoginJs` checks `http://localhost:4000` and `welcome.xhtml`
- **`NetworkResilienceTest.kt` (L60, L144):** Tests `welcome.xhtml` ViewExpired alert and `UnknownHostException("localhost")`
- **`VahanConstantsTest.kt` (L23, L79–L80):** Verifies all Vahan URLs start with `http://localhost:4000/` and pass `UrlValidator.isTrustedVahanUrl`, plus `VAHAN_SESSION_EXPIRED_MARKERS`
- **`VltdSimulatorTest.kt`:**
  - **L182–L192:** Tests `VltdTcpEndpoint` host sanitization (`http://localhost:4000/vltdmaker` → `localhost`) and port routing (`9031` primary vs `9032` emergency)
  - **L197–L198, L224, L358–L359, L386, L524, L543:** Loopback `ServerSocket` tests on `127.0.0.1`
  - **L476–L482:** Tests `VltdTcpEndpoint.sanitizeHost()` against `HTTP://LOCALHOST:9031/path`, `user:pass@localhost:9031`, and fallback to `localhost`
