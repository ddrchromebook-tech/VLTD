# Government Portal References Inventory (`e:\VLTD`)

Complete scan of every reference to `vahan.parivahan.gov.in`, `parivahan.gov.in`, `/vltdmaker/vahan/*.xhtml`, and `Parivahan` across the `e:\VLTD` repository.

---

## 1. Production Source Code (URLs, Origin Checks, Cookies & Automation)

### `app/src/main/java/com/vltd/automation/data/VahanConstants.kt`
- **L7:** `const val VAHAN_BASE = "https://vahan.parivahan.gov.in/vltdmaker/vahan"`
- **L8:** `const val VAHAN_HOME_URL = "$VAHAN_BASE/user/retrofitment/retrofitmenthome.xhtml"`
- **L9:** `const val VAHAN_ADD_VLTD_URL = "$VAHAN_BASE/user/retrofitment/sldfittingDetails.xhtml"`
- **L10:** `const val VAHAN_ACTIVATION_URL = "$VAHAN_BASE/user/retrofitment/vltdactivation.xhtml"`
- **L11:** `const val VAHAN_RECEIPT_URL = "$VAHAN_BASE/user/report/fitmentReceipt.xhtml"`
- **L12:** `const val VAHAN_UPLOAD_LETTER_URL = "$VAHAN_BASE/user/retrofitment/uploadretrofitmentletter.xhtml"`
- **L13:** `const val VAHAN_LOGIN_URL = "$VAHAN_BASE/welcome.xhtml"`
- **L17–L18:** Session-expiry markers (`"welcome.xhtml"`, `"sessionExpire"`)
- **L85:** Comment citing `sldfittingDetails.xhtml` (`#offCd_input`)

### `app/src/main/java/com/vltd/automation/security/UrlValidator.kt`
- **L8:** `private const val VAHAN_HOST = "vahan.parivahan.gov.in"`
- **L9:** `private const val PARIVAHAN_ROOT_DOMAIN = "parivahan.gov.in"`
- **L80, L84, L159:** `isParivahanHost()` check (`*.parivahan.gov.in`)
- **L105:** `isTrustedVahanLoginUrl()` checks `cleanPath.endsWith("/welcome.xhtml")`
- **L116:** `isTrustedVahanUploadUrl()` checks `cleanPath.endsWith("/uploadretrofitmentletter.xhtml")`

### `app/src/main/java/com/vltd/automation/webview/AutomationScripts.kt`
- **L18–L30:** `vahanAutoFillLoginJs()` — checks `window.location.origin !== 'https://vahan.parivahan.gov.in'` and `welcome.xhtml` pathname
- **L168:** Resilience hook comment (Parivahan AJAX errors)
- **L510–L542:** `vahanKeepAliveJs()` — fetches `/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml`, checks `welcome.xhtml` / `sessionexpire`
- **L675, L1182, L2609:** Workflow comments (`sldfittingDetails.xhtml`, `vltdactivation.xhtml`, `fitmentReceipt.xhtml`)
- **L2649:** `checkPrintableReceiptPageJs()` checks `fitmentreceipt.xhtml`
- **L2808:** `fetchReceiptPdfViaInPagePostOrBlobJs()` — `var expectedOrigin = 'https://vahan.parivahan.gov.in';`

### `app/src/main/java/com/vltd/automation/MainActivity.kt`
- **L591:** Comment referencing Parivahan WAF User-Agent
- **L663–L664, L2315:** Auto-redirect off `sessionExpire` to `welcome.xhtml`
- **L1178–L1179:** Unauthenticated check (`!checkUrl.contains("/vltdmaker/vahan/user/", ignoreCase = true)`)
- **L1188–L1189:** Clearing stale `SERVERID*` cookies on `https://vahan.parivahan.gov.in` and `https://vahan.parivahan.gov.in/vltdmaker`
- **L1356, L1373:** Logged-in URL check (`url.contains("/vltdmaker/vahan/user/", ignoreCase = true)`)
- **L1521:** Toast `"Parivahan busy..."`
- **L1537–L1543:** Browser status bar labels for `sldfittingDetails.xhtml`, `vltdactivation.xhtml`, `fitmentReceipt.xhtml`, `uploadretrofitmentletter.xhtml`

### `app/src/main/java/com/vltd/automation/webview/AutomationEngine.kt`
- **L316, L685, L717, L765, L791, L1073, L1152, L1187, L1265, L2028, L2210:** `"Parivahan..."` status/error messages
- **L326:** Authenticated path check (`result.url.contains("/vltdmaker/vahan/user/", ignoreCase = true)`)
- **L984, L994, L1214:** `vltdactivation.xhtml` page check & reload

### `app/src/main/java/com/vltd/automation/network/VahanKeepAliveClient.kt`
- **L35:** Doc comment referencing Vahan Parivahan
- **L321:** Redirect path check `path.contains("/vltdmaker/vahan/user/")`
- **L346–L348:** Body expiry checks (`sessionexpire`, `welcome.xhtml`)

### `app/src/main/java/com/vltd/automation/service/VahanSessionKeepAliveService.kt`
- **L119, L639:** Comments referencing Vahan Parivahan
- **L553, L561:** Notification channel descriptions (`"Vahan Parivahan..."`, `"Parivahan..."`)

### `app/src/main/java/com/vltd/automation/util/NetworkResilience.kt`
- **L15, L67:** Comments referencing Parivahan
- **L201–L217:** Friendly transport error strings (`"Parivahan server temporary error..."`, etc.)

### `app/src/main/java/com/vltd/automation/storage/LocalMediaStorage.kt`
- **L292:** Doc comment referencing Vahan/Parivahan receipt download hops

---

## 2. Manifest, Resources & Documentation

- **`app/src/main/AndroidManifest.xml` (L45):** `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` value (`"Maintain active Vahan Parivahan VLTD Maker login session across background app switches during field fitment work"`)
- **`app/src/main/res/values/strings.xml` (L103):** `cd_vahan_webview` (`"Vahan Parivahan VLTD Maker portal browser"`)
- **`README.md` (L3, L9, L12, L18, L23, L28):** Feature descriptions (`sessionExpire.xhtml`, `welcome.xhtml`, `sldfittingDetails.xhtml`, `vltdactivation.xhtml`, `fitmentReceipt.xhtml`, `uploadretrofitmentletter.xhtml`, `*.parivahan.gov.in`)
- **`commands.md` (L74):** Heading referencing Vahan Parivahan 7 Activation Checks (`vltdactivation.xhtml`)

---

## 3. Unit Tests (`app/src/test/java/com/vltd/automation/`)

- **`SecurityAndStorageTest.kt` (L20–L74, L115–L141, L249–L253):** 56 assertions testing `UrlValidator` & `isVahanSessionExpiredUrl` against `vahan.parivahan.gov.in` / `*.parivahan.gov.in` URLs
- **`VahanKeepAliveClientTest.kt` (L37–L155):** 11 lines testing keep-alive classification on `vahan.parivahan.gov.in` URLs & cookies
- **`AutomationScriptsTest.kt` (L217–L218):** Verifies `vahanAutoFillLoginJs` checks `https://vahan.parivahan.gov.in` and `welcome.xhtml`
- **`NetworkResilienceTest.kt` (L60, L144):** Tests `welcome.xhtml` ViewExpired alert and `UnknownHostException("vahan.parivahan.gov.in")`
- **`VahanConstantsTest.kt` (L79–L80):** Verifies `VAHAN_SESSION_EXPIRED_MARKERS` contains `sessionExpire` and `welcome.xhtml`
