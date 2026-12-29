package com.vltd.automation.webview

import android.webkit.WebView
import com.vltd.automation.data.AppPreferences
import com.vltd.automation.data.VahanConstants
import com.vltd.automation.model.ActivationCheckItem
import com.vltd.automation.model.ActivationStatusResult
import com.vltd.automation.model.AddVltdInput
import com.vltd.automation.model.BannerSeverity
import com.vltd.automation.model.PortalTab
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.model.SavedFileEntry
import com.vltd.automation.parser.WhatsAppDetailsParser
import com.vltd.automation.storage.LocalMediaStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class AutomationEngine(
    private val vahanWebView: WebView,
    private val gpsBullWebView: WebView,
    private val prefs: AppPreferences,
    private val storage: LocalMediaStorage,
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(message: String, severity: BannerSeverity, isRunning: Boolean)
        fun onSwitchPortal(tab: PortalTab)
        fun onCollapsePanel(collapse: Boolean)
        fun onImeiIccidCaptured(imei: String, iccid: String)
        fun onActivationStatusUpdated(result: ActivationStatusResult)
        fun onErrorScreenshotSaved(entry: SavedFileEntry, reason: String)
        fun onReceiptPdfSaved(entry: SavedFileEntry)
        fun onSessionExpired(portal: PortalTab, url: String)
    }

    @Volatile
    private var pendingVahanLoad: CompletableDeferred<String>? = null

    @Volatile
    private var pendingGpsBullLoad: CompletableDeferred<String>? = null

    @Volatile
    private var pendingReceiptUrlDeferred: CompletableDeferred<String>? = null

    fun notifyPageFinished(portal: PortalTab, url: String) {
        when (portal) {
            PortalTab.VAHAN -> pendingVahanLoad?.complete(url)
            PortalTab.GPSBULL -> pendingGpsBullLoad?.complete(url)
        }
    }

    fun notifyReceiptDownloadDetected(url: String) {
        pendingReceiptUrlDeferred?.complete(url)
    }

    private suspend fun evalJs(webView: WebView, script: String): String =
        withContext(Dispatchers.Main) {
            suspendCoroutine { cont ->
                webView.evaluateJavascript(script) { raw ->
                    cont.resume(unquoteEvalResult(raw))
                }
            }
        }

    private fun unquoteEvalResult(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return runCatching {
            if (raw.startsWith("\"") && raw.endsWith("\"")) {
                JSONObject("{\"v\":$raw}").getString("v")
            } else {
                raw
            }
        }.getOrElse { raw }
    }

    private suspend fun currentUrl(webView: WebView): String =
        withContext(Dispatchers.Main) { webView.url.orEmpty() }

    private fun isVahanSessionExpiredUrl(url: String): Boolean =
        VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any { url.contains(it, ignoreCase = true) }

    private suspend fun navigateAndWait(
        webView: WebView,
        portal: PortalTab,
        targetUrl: String,
        timeoutMs: Long = 20_000
    ): String {
        val deferred = CompletableDeferred<String>()
        if (portal == PortalTab.VAHAN) pendingVahanLoad = deferred else pendingGpsBullLoad = deferred
        withContext(Dispatchers.Main) {
            webView.loadUrl(targetUrl)
        }
        val landed = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: currentUrl(webView)
        delay(350)
        return landed
    }

    private suspend fun ensureVahanLoggedIn(): Boolean {
        val url = currentUrl(vahanWebView)
        if (url.isBlank() || isVahanSessionExpiredUrl(url)) {
            listener.onSwitchPortal(PortalTab.VAHAN)
            listener.onSessionExpired(PortalTab.VAHAN, url)
            listener.onStatus(
                "Vahan login required — please sign in & solve CAPTCHA, then retry.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            return false
        }
        return true
    }

    private suspend fun waitForVahanIdle(maxWaitMs: Long = 12_000): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var consecutiveIdle = 0
        while (System.currentTimeMillis() < deadline) {
            val raw = evalJs(vahanWebView, AutomationScripts.isVahanIdleJs())
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val url = obj?.optString("url").orEmpty()
            if (isVahanSessionExpiredUrl(url)) {
                listener.onSessionExpired(PortalTab.VAHAN, url)
                return false
            }
            if (obj?.optBoolean("idle") == true) {
                consecutiveIdle++
                if (consecutiveIdle >= 2) return true
            } else {
                consecutiveIdle = 0
            }
            delay(250)
        }
        return true
    }

    private suspend fun waitForElement(elementId: String, maxWaitMs: Long = 10_000): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (evalJs(vahanWebView, AutomationScripts.checkElementExistsJs(elementId)) == "YES") {
                return true
            }
            delay(250)
        }
        return false
    }

    private suspend fun waitForSelectOption(
        selectInputId: String,
        optionValue: String,
        maxWaitMs: Long = 10_000
    ): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (evalJs(
                    vahanWebView,
                    AutomationScripts.checkSelectHasOptionJs(selectInputId, optionValue)
                ) == "YES"
            ) {
                return true
            }
            delay(250)
        }
        return false
    }

    suspend fun triggerVahanKeepAlive() {
        val url = currentUrl(vahanWebView)
        if (url.contains("/vltdmaker/vahan/user/") && !isVahanSessionExpiredUrl(url)) {
            evalJs(vahanWebView, AutomationScripts.vahanKeepAliveJs())
        }
    }

    // ==================== WORKFLOW 1: ADD NEW VLTD ====================

    suspend fun runAddNewVltd(input: AddVltdInput) {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return

        listener.onStatus("1/7 Opening Add/Remove VLTD page...", BannerSeverity.RUNNING, true)
        val landed = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_ADD_VLTD_URL)
        if (isVahanSessionExpiredUrl(landed)) {
            ensureVahanLoggedIn()
            return
        }

        // Step 1: Select ADD NEW VLTD radio (#rb:0)
        listener.onStatus("2/7 Selecting ADD NEW VLTD...", BannerSeverity.RUNNING, true)
        val radioRes = evalJs(vahanWebView, AutomationScripts.selectAddNewVltdRadioJs())
        if (radioRes == "NOT_FOUND") {
            failWithScreenshot(input.vahanSerial, "ADD NEW VLTD radio button not found on page.")
            return
        }
        if (!waitForElement("kit_maker") || !waitForVahanIdle()) {
            failWithScreenshot(input.vahanSerial, "VLTD Maker form did not load after selecting ADD NEW VLTD.")
            return
        }

        // Step 2: Select VLTD Maker = TRIPPLE7BULL INNOVATIONS PVT LTD (150)
        listener.onStatus("3/7 Selecting Maker: TRIPPLE7BULL...", BannerSeverity.RUNNING, true)
        val makerRes = evalJs(
            vahanWebView,
            AutomationScripts.selectPfOneMenuJs(
                "widget_kit_maker",
                "kit_maker_input",
                VahanConstants.MAKER_TRIPPLE7BULL_CODE
            )
        )
        if (!makerRes.startsWith("OK")) {
            failWithScreenshot(input.vahanSerial, "Could not select Maker TRIPPLE7BULL ($makerRes).")
            return
        }
        if (!waitForSelectOption("kit_alloted_model_input", VahanConstants.MODEL_GPSBULL_4G_CODE) || !waitForVahanIdle()) {
            failWithScreenshot(input.vahanSerial, "Model GPSBULL-4G did not load after selecting Maker.")
            return
        }

        // Step 3: Select VLTD Model = GPSBULL-4G (GPSB4GA)
        listener.onStatus("4/7 Selecting Model: GPSBULL-4G...", BannerSeverity.RUNNING, true)
        val modelRes = evalJs(
            vahanWebView,
            AutomationScripts.selectPfOneMenuJs(
                "widget_kit_alloted_model",
                "kit_alloted_model_input",
                VahanConstants.MODEL_GPSBULL_4G_CODE
            )
        )
        if (!modelRes.startsWith("OK")) {
            failWithScreenshot(input.vahanSerial, "Could not select Model GPSBULL-4G ($modelRes).")
            return
        }
        // Selecting GPSBULL-4G swaps #serialNo dropdown -> #txt_SrNo text input
        if (!waitForElement("txt_SrNo") || !waitForVahanIdle()) {
            failWithScreenshot(input.vahanSerial, "VLTD Serial text input (#txt_SrNo) did not render.")
            return
        }

        // Step 4: Fill VLTD Serial Number & verify IMEI + ICC ID auto-population
        listener.onStatus("5/7 Filling Serial & verifying IMEI / ICC ID...", BannerSeverity.RUNNING, true)
        val srRes = evalJs(vahanWebView, AutomationScripts.fillVltdSerialAndTriggerJs(input.vahanSerial))
        if (srRes != "TRIGGERED") {
            failWithScreenshot(input.vahanSerial, "Could not type serial into #txt_SrNo.")
            return
        }

        delay(600)
        waitForVahanIdle(12_000)

        var imei = ""
        var iccid = ""
        var errList = emptyList<String>()
        val verifyDeadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < verifyDeadline) {
            val checkRaw = evalJs(vahanWebView, AutomationScripts.readImeiIccidAndErrorsJs())
            val obj = runCatching { JSONObject(checkRaw) }.getOrNull()
            imei = obj?.optString("imei").orEmpty()
            iccid = obj?.optString("iccid").orEmpty()
            errList = jsonArrayToList(obj?.optJSONArray("errors"))
            if (imei.isNotBlank() && iccid.isNotBlank() && errList.isEmpty()) {
                break
            }
            if (errList.isNotEmpty()) break
            delay(400)
        }

        if (errList.isNotEmpty() || imei.isBlank() || iccid.isBlank()) {
            val reason = when {
                errList.isNotEmpty() -> errList.joinToString(" | ")
                else -> "IMEI / ICC ID did not auto-fill for serial ${input.vahanSerial}"
            }
            failWithScreenshot(input.vahanSerial, reason)
            return
        }

        listener.onImeiIccidCaptured(imei, iccid)

        // Step 5: Select Service Provider = Growspace (value="27")
        listener.onStatus("6/7 Selecting Service Provider: Growspace...", BannerSeverity.RUNNING, true)
        val spRes = evalJs(
            vahanWebView,
            AutomationScripts.selectGrowspaceServiceProviderJs(VahanConstants.PROVIDER_GROWSPACE_CODE)
        )
        if (!spRes.startsWith("OK")) {
            failWithScreenshot(input.vahanSerial, "Could not select Growspace service provider ($spRes).")
            return
        }

        // Step 6: Fill Vehicle Details
        listener.onStatus("7/7 Filling Vehicle Details...", BannerSeverity.RUNNING, true)
        val regTypeRes = evalJs(
            vahanWebView,
            AutomationScripts.selectPfOneMenuJs(
                "widget_reg_type",
                "reg_type_input",
                input.regType.vahanCode
            )
        )
        if (!regTypeRes.startsWith("OK")) {
            failWithScreenshot(input.vahanSerial, "Could not select Registration Type ($regTypeRes).")
            return
        }
        waitForVahanIdle()

        var readyForGetDetails = true
        when (input.regType) {
            RegistrationType.OLD_VEHICLE -> {
                if (!waitForElement("reg_no")) {
                    failWithScreenshot(input.vahanSerial, "Vehicle Registration No field (#reg_no) did not appear.")
                    return
                }
                if (input.oldRegNo.isNotBlank()) {
                    evalJs(vahanWebView, AutomationScripts.fillTextInputJs("reg_no", input.oldRegNo, false))
                } else {
                    readyForGetDetails = false
                }
            }

            RegistrationType.NEW_VEHICLE -> {
                if (!waitForElement("temp_reg_no") || !waitForElement("stateCd")) {
                    failWithScreenshot(input.vahanSerial, "New Vehicle fields did not render.")
                    return
                }
                if (input.chassisNo.isNotBlank()) {
                    evalJs(vahanWebView, AutomationScripts.fillTextInputJs("temp_reg_no", input.chassisNo, true))
                    delay(350)
                    waitForVahanIdle()
                } else {
                    readyForGetDetails = false
                }

                if (input.engineLast5.isNotBlank()) {
                    evalJs(vahanWebView, AutomationScripts.fillTextInputJs("temp_eng_no", input.engineLast5, true))
                    delay(350)
                    waitForVahanIdle()
                } else {
                    readyForGetDetails = false
                }

                // Always auto-select State (default Gujarat "GJ")
                val stateCode = input.stateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
                evalJs(
                    vahanWebView,
                    AutomationScripts.selectPfOneMenuJs("widget_stateCd", "stateCd_input", stateCode)
                )
                delay(400)
                waitForVahanIdle()

                if (input.rtoCode.isNotBlank()) {
                    if (waitForSelectOption("offCd_input", input.rtoCode, 6_000)) {
                        evalJs(
                            vahanWebView,
                            AutomationScripts.selectPfOneMenuJs("widget_offCd", "offCd_input", input.rtoCode)
                        )
                        delay(200)
                    } else {
                        readyForGetDetails = false
                    }
                } else {
                    readyForGetDetails = false
                }
            }
        }

        if (!readyForGetDetails) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "IMEI & Growspace done! Fill remaining Vehicle/RTO field & tap Get Details.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return
        }

        // Step 7: Click Get Details -> Pause cleanly for manual Save / Close / OTP
        listener.onStatus("Clicking Get Details...", BannerSeverity.RUNNING, true)
        val clickRes = evalJs(vahanWebView, AutomationScripts.clickGetDetailsButtonJs())
        if (clickRes != "CLICKED") {
            failWithScreenshot(input.vahanSerial, "Get Details button not found ($clickRes).")
            return
        }
        delay(600)
        waitForVahanIdle(15_000)

        val postRaw = evalJs(vahanWebView, AutomationScripts.checkPostGetDetailsStateJs())
        val postObj = runCatching { JSONObject(postRaw) }.getOrNull()
        val postErrors = jsonArrayToList(postObj?.optJSONArray("errors"))
        if (postErrors.isNotEmpty()) {
            failWithScreenshot(input.primaryVehicleKey().ifBlank { input.vahanSerial }, postErrors.joinToString(" | "))
            return
        }

        if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
        val msg = when {
            postObj?.optBoolean("otpDlgOpen") == true ->
                "OTP dialog opened — enter OTP & click Save/Close manually."
            postObj?.optBoolean("saveDlgOpen") == true ->
                "Details fetched! Review & click Save / Close manually."
            else ->
                "Get Details submitted! Review screen & click Save / Close manually."
        }
        listener.onStatus(msg, BannerSeverity.SUCCESS, isRunning = false)
    }

    private suspend fun failWithScreenshot(tag: String, reason: String) {
        evalJs(vahanWebView, AutomationScripts.scrollToErrorBannerJs())
        delay(350)
        val entry = storage.captureWebViewErrorScreenshot(vahanWebView, tag)
        listener.onErrorScreenshotSaved(entry, reason)
        listener.onStatus(
            "Error saved (${entry.displayName}): $reason",
            BannerSeverity.ERROR,
            isRunning = false
        )
    }

    // ==================== WORKFLOW 2: VLTD ACTIVATION & GPSBULL OTA ====================

    suspend fun checkActivationStatus(vehicleNo: String, keepRunning: Boolean = false): ActivationStatusResult? {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return null

        val targetVeh = vehicleNo.trim().uppercase()
        val curUrl = currentUrl(vahanWebView)
        var fastRefresh = false

        if (curUrl.contains("vltdactivation.xhtml", ignoreCase = true)) {
            val existing = scrapeCurrentActivation()
            if (existing != null && existing.vehicleKey.equals(targetVeh, ignoreCase = true)) {
                fastRefresh = true
            }
        }

        if (!fastRefresh) {
            if (!curUrl.contains("vltdactivation.xhtml", ignoreCase = true)) {
                listener.onStatus("Opening VLTD Activation page...", BannerSeverity.RUNNING, true)
                val landed = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_ACTIVATION_URL)
                if (isVahanSessionExpiredUrl(landed)) {
                    ensureVahanLoggedIn()
                    return null
                }
            }

            listener.onStatus("Selecting Pending vehicles...", BannerSeverity.RUNNING, true)
            val statusRes = evalJs(vahanWebView, AutomationScripts.selectPendingStatusAndCheckReg1Js())
            if (statusRes == "NO_REG") {
                listener.onStatus("Status dropdown not found on VLTD Activation page.", BannerSeverity.ERROR, false)
                return null
            }
            if (statusRes == "TRIGGERED") {
                delay(400)
                waitForVahanIdle(15_000)
            }

            listener.onStatus("Selecting vehicle $targetVeh...", BannerSeverity.RUNNING, true)
            val selRaw = evalJs(
                vahanWebView,
                AutomationScripts.selectVehicleInDropdownByPrefixJs("widget_reg1", "reg1_input", targetVeh)
            )
            val selObj = runCatching { JSONObject(selRaw) }.getOrNull()
            when (selObj?.optString("status")) {
                "SELECTED" -> {
                    delay(400)
                    waitForVahanIdle(12_000)
                }
                "ALREADY_SELECTED" -> { /* already selected */ }
                "VEHICLE_NOT_FOUND" -> {
                    listener.onStatus(
                        "Vehicle $targetVeh not found in Pending list (${selObj.optInt("count")} pending).",
                        BannerSeverity.WARNING,
                        isRunning = false
                    )
                    return null
                }
                else -> {
                    listener.onStatus("Could not select vehicle $targetVeh ($selRaw).", BannerSeverity.ERROR, false)
                    return null
                }
            }
        }

        listener.onStatus("Refreshing Activation Status for $targetVeh...", BannerSeverity.RUNNING, true)
        val clickRes = evalJs(vahanWebView, AutomationScripts.clickViewActivationStatusJs())
        if (clickRes == "NO_BUTTON") {
            listener.onStatus("View Activation Status button not found yet.", BannerSeverity.WARNING, false)
            return null
        }
        delay(500)
        waitForVahanIdle(15_000)

        val result = scrapeCurrentActivation()
        if (result != null) {
            listener.onActivationStatusUpdated(result)
            if (!keepRunning) {
                val summary = if (result.allSevenPassed) {
                    "All 7/7 checks GREEN! Ready for final checkboxes & OTP."
                } else {
                    "Status: ${result.passedCount}/7 green | E-SIM: ${if (result.esimPassed) "OK" else "WAIT"} | ACTV SMS: ${if (result.actvSmsPassed) "OK" else "PENDING"}"
                }
                listener.onStatus(
                    summary,
                    if (result.allSevenPassed) BannerSeverity.SUCCESS else BannerSeverity.INFO,
                    isRunning = false
                )
            }
        } else if (!keepRunning) {
            listener.onStatus("Activation Status panel did not render.", BannerSeverity.WARNING, false)
        }
        return result
    }

    private suspend fun scrapeCurrentActivation(): ActivationStatusResult? {
        val raw = evalJs(vahanWebView, AutomationScripts.scrapeActivationStatusJs())
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (!obj.optBoolean("hasPanel")) return null

        val checksArr = obj.optJSONArray("checks") ?: JSONArray()
        val checks = mutableListOf<ActivationCheckItem>()
        for (i in 0 until checksArr.length()) {
            val item = checksArr.getJSONObject(i)
            checks.add(
                ActivationCheckItem(
                    name = item.optString("name"),
                    passed = item.optBoolean("passed"),
                    rawPacket = item.optString("rawPacket"),
                    message = item.optString("message"),
                    timeOrValidity = item.optString("timeOrValidity")
                )
            )
        }

        val actvRow = checks.firstOrNull { it.name.contains("Activation Sms", ignoreCase = true) }
        val esimRow = checks.firstOrNull { it.name.contains("E-SIM", ignoreCase = true) }
        val actvCode = WhatsAppDetailsParser.extractActvCode(actvRow?.message.orEmpty())

        return ActivationStatusResult(
            vehicleKey = obj.optString("vehicleKey"),
            deviceSrNo = obj.optString("deviceSrNo"),
            imei = obj.optString("imei"),
            iccid = obj.optString("iccid"),
            serviceProvider = obj.optString("serviceProvider"),
            checks = checks,
            actvCode = actvCode,
            esimValidity = esimRow?.timeOrValidity.orEmpty(),
            hasFinalFormInputs = obj.optBoolean("hasFinalForm")
        )
    }

    /**
     * Legitimate E-SIM -> Official GPSBull OTA ACTV -> Real Hardware 7/7 Monitoring flow.
     */
    suspend fun runEsimAndOtaFlow(
        vehicleNo: String,
        overrideImei: String,
        overrideActvCode: String,
        customerName: String,
        customerMobile: String,
        autoPollForSevenGreen: Boolean
    ) {
        val pollMs = prefs.pollIntervalSeconds * 1000L

        // Step 1: Check Vahan Status & wait for E-SIM Details to be green
        var status = checkActivationStatus(vehicleNo, keepRunning = true) ?: return

        var waitCycle = 0
        while (!status.esimPassed) {
            waitCycle++
            listener.onStatus(
                "Waiting for E-SIM Details to turn GREEN (poll #$waitCycle, every ${prefs.pollIntervalSeconds}s)...",
                BannerSeverity.RUNNING,
                isRunning = true
            )
            delay(pollMs)
            status = checkActivationStatus(vehicleNo, keepRunning = true) ?: return
        }

        // Step 2: If Activation SMS Response is NOT green yet, send official ACTV via GPSBull OTA
        if (!status.actvSmsPassed) {
            val imei = status.imei.ifBlank { overrideImei }.trim()
            val actvCode = status.actvCode.ifBlank { overrideActvCode }.trim()

            if (imei.length != 15) {
                listener.onStatus(
                    "Valid 15-digit IMEI required for OTA (got: '$imei').",
                    BannerSeverity.ERROR,
                    isRunning = false
                )
                return
            }
            if (actvCode.length != 6) {
                listener.onStatus(
                    "6-digit ACTV code not found in Activation SMS message yet. Retry after refresh.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return
            }

            val otaOk = sendOtaVltdActivation(imei, actvCode, keepRunning = true)
            if (!otaOk) return

            // Switch back to Vahan and confirm Activation SMS Response turned green
            listener.onSwitchPortal(PortalTab.VAHAN)
            listener.onStatus("OTA OK! Refreshing Vahan Activation Status...", BannerSeverity.RUNNING, true)
            delay(2_000)
            status = checkActivationStatus(vehicleNo, keepRunning = true) ?: return
        }

        // Step 3: Optionally keep polling Vahan until real physical device packets turn all 7 green
        if (autoPollForSevenGreen && !status.allSevenPassed) {
            var pollCount = 0
            while (!status.allSevenPassed) {
                pollCount++
                listener.onStatus(
                    "E-SIM & ACTV done (${status.passedCount}/7 green). Waiting for live device packets (poll #$pollCount)...",
                    BannerSeverity.RUNNING,
                    isRunning = true
                )
                delay(pollMs)
                status = checkActivationStatus(vehicleNo, keepRunning = true) ?: return
            }
        }

        // Step 4: If all 7 checks are green, auto-fill checkboxes + Name & Mobile, pause for OTP
        if (status.allSevenPassed) {
            fillFinalActivationDetails(customerName, customerMobile)
        } else {
            listener.onStatus(
                "E-SIM & OTA ACTV complete! Current status: ${status.passedCount}/7 green.",
                BannerSeverity.SUCCESS,
                isRunning = false
            )
        }
    }

    /**
     * Sends official VLTD Activation OTA command via https://iotportal.gpsbull.com:8443/ota/send
     * and polls Recent Commands until status=completed & Ack=OK.
     */
    suspend fun sendOtaVltdActivation(
        imei: String,
        actvCode: String,
        keepRunning: Boolean = false
    ): Boolean {
        val cleanImei = imei.trim()
        val cleanCode = actvCode.trim()
        if (cleanImei.length != 15 || cleanCode.length != 6) {
            listener.onStatus(
                "Need 15-digit IMEI and 6-digit ACTV code for GPSBull OTA.",
                BannerSeverity.ERROR,
                isRunning = false
            )
            return false
        }

        listener.onSwitchPortal(PortalTab.GPSBULL)
        val otaState = prefs.otaState // Default: "Gujrat" (exact spelling on GPSBull!)

        val curUrl = currentUrl(gpsBullWebView)
        if (!curUrl.contains("/ota/send", ignoreCase = true)) {
            listener.onStatus("Opening GPSBull OTA Send Command...", BannerSeverity.RUNNING, true)
            navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, VahanConstants.GPSBULL_OTA_SEND_URL)
        }

        // Wait up to 8s for React mount (either Send Command panel or Login form)
        var hasSendPanel = false
        var hasLoginForm = false
        val mountDeadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < mountDeadline) {
            val stRaw = evalJs(gpsBullWebView, AutomationScripts.checkGpsBullStateJs())
            val st = runCatching { JSONObject(stRaw) }.getOrNull()
            hasSendPanel = st?.optBoolean("hasSendPanel") == true
            hasLoginForm = st?.optBoolean("hasLoginForm") == true
            if (hasSendPanel || hasLoginForm) break
            delay(350)
        }

        if (!hasSendPanel && hasLoginForm) {
            val savedUser = prefs.gpsBullUsername
            val savedPass = prefs.gpsBullPassword
            if (savedUser.isNotBlank() && savedPass.isNotBlank()) {
                listener.onStatus("Signing in to GPSBull OTA using saved Settings...", BannerSeverity.RUNNING, true)
                evalJs(gpsBullWebView, AutomationScripts.gpsBullAutoLoginJs(savedUser, savedPass))
                delay(2_500)
                navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, VahanConstants.GPSBULL_OTA_SEND_URL)
                delay(1_000)
                val recheck = runCatching {
                    JSONObject(evalJs(gpsBullWebView, AutomationScripts.checkGpsBullStateJs()))
                }.getOrNull()
                hasSendPanel = recheck?.optBoolean("hasSendPanel") == true
            }
            if (!hasSendPanel) {
                if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
                listener.onStatus(
                    "Please login to GPSBull OTA once (or save credentials in Settings), then tap Send OTA.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return false
            }
        }

        // Step 1: Fill IMEI & open Command Set dropdown
        listener.onStatus("OTA 1/4 Setting IMEI & VLTD Activation...", BannerSeverity.RUNNING, true)
        val step1 = evalJs(gpsBullWebView, AutomationScripts.gpsBullFillImeiAndOpenCommandSetJs(cleanImei))
        if (step1 == "NO_IMEI_BOX" || step1 == "NO_CMD_SET") {
            listener.onStatus("GPSBull Send Command panel not ready ($step1).", BannerSeverity.ERROR, false)
            return false
        }
        if (step1 == "OPENED_CMD_SET") {
            delay(300)
            val pickCmd = evalJs(
                gpsBullWebView,
                AutomationScripts.gpsBullClickListboxOptionJs(
                    VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_VALUE,
                    VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_LABEL
                )
            )
            if (pickCmd != "SELECTED") {
                listener.onStatus("Could not select 'VLTD Activation' in Command Set.", BannerSeverity.ERROR, false)
                return false
            }
            delay(350)
        }

        // Step 2: Select State = Gujrat (exact GPSBull spelling)
        listener.onStatus("OTA 2/4 Selecting State: $otaState...", BannerSeverity.RUNNING, true)
        val openState = evalJs(gpsBullWebView, AutomationScripts.gpsBullOpenStateSelectJs(otaState))
        if (openState == "NO_STATE_INPUT") {
            listener.onStatus("GPSBull State dropdown did not appear.", BannerSeverity.ERROR, false)
            return false
        }
        if (openState == "OPENED_STATE") {
            delay(300)
            val pickState = evalJs(
                gpsBullWebView,
                AutomationScripts.gpsBullClickListboxOptionJs(otaState, otaState)
            )
            if (pickState != "SELECTED") {
                listener.onStatus("Could not select state '$otaState' in GPSBull.", BannerSeverity.ERROR, false)
                return false
            }
            delay(300)
        }

        // Step 3: Fill 6-digit Unique Code & click Send to Device
        listener.onStatus("OTA 3/4 Entering ACTV code $cleanCode & sending...", BannerSeverity.RUNNING, true)
        val fillRaw = evalJs(gpsBullWebView, AutomationScripts.gpsBullFillUniqueCodeAndVerifyJs(cleanCode))
        val fillObj = runCatching { JSONObject(fillRaw) }.getOrNull()
        if (fillObj?.optString("status") != "FILLED" || fillObj.optBoolean("buttonDisabled", true)) {
            listener.onStatus(
                "Send to Device button is disabled (check IMEI/State/Code). Detail: $fillRaw",
                BannerSeverity.ERROR,
                isRunning = false
            )
            return false
        }

        val sendRes = evalJs(gpsBullWebView, AutomationScripts.gpsBullClickSendToDeviceJs())
        if (sendRes != "CLICKED") {
            listener.onStatus("Could not click Send to Device ($sendRes).", BannerSeverity.ERROR, false)
            return false
        }

        // Step 4: Poll Recent Commands until completed & OK (up to 90s)
        val pollMs = prefs.pollIntervalSeconds.coerceAtLeast(3) * 1000L
        val deadline = System.currentTimeMillis() + 90_000L
        var attempt = 0
        while (System.currentTimeMillis() < deadline) {
            attempt++
            listener.onStatus(
                "OTA 4/4 Waiting for device ACK 'OK' in Recent Commands (check #$attempt)...",
                BannerSeverity.RUNNING,
                isRunning = true
            )
            delay(pollMs)
            evalJs(gpsBullWebView, AutomationScripts.gpsBullClickRefreshRecentJs())
            delay(800)

            val recentRaw = evalJs(
                gpsBullWebView,
                AutomationScripts.gpsBullReadRecentCommandStatusJs(cleanImei, cleanCode)
            )
            val recent = runCatching { JSONObject(recentRaw) }.getOrNull()
            if (recent?.optBoolean("found") == true) {
                val st = recent.optString("status")
                val ack = recent.optString("ackText")
                if (recent.optBoolean("isOk")) {
                    if (!keepRunning) {
                        listener.onStatus(
                            "GPSBull OTA completed with OK! Activation SMS sent.",
                            BannerSeverity.SUCCESS,
                            isRunning = false
                        )
                    }
                    return true
                }
                if (st.contains("fail", ignoreCase = true) || st.contains("error", ignoreCase = true)) {
                    listener.onStatus(
                        "GPSBull OTA command failed: status=$st, ack=$ack",
                        BannerSeverity.ERROR,
                        isRunning = false
                    )
                    return false
                }
            }
        }

        listener.onStatus(
            "OTA sent, still waiting for OK after 90s. Check Recent Commands manually.",
            BannerSeverity.WARNING,
            isRunning = false
        )
        return false
    }

    suspend fun fillFinalActivationDetails(customerName: String, customerMobile: String) {
        listener.onSwitchPortal(PortalTab.VAHAN)
        val raw = evalJs(
            vahanWebView,
            AutomationScripts.fillPostSevenGreenFinalFormJs(customerName.trim(), customerMobile.trim())
        )
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        val ticked = obj?.optInt("checkboxesTicked", 0) ?: 0
        val nameOk = obj?.optBoolean("nameFilled", false) == true
        val mobileOk = obj?.optBoolean("mobileFilled", false) == true

        if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
        listener.onStatus(
            "7/7 Green! Ticked $ticked checkbox(es), Name=${if (nameOk) "OK" else "manual"}, Mobile=${if (mobileOk) "OK" else "manual"}. Enter OTP manually!",
            BannerSeverity.SUCCESS,
            isRunning = false
        )
    }

    // ==================== WORKFLOW 3: FITMENT RECEIPT & UPLOAD LETTER ====================

    suspend fun downloadAndRenameFitmentReceipt(
        vehicleNo: String,
        keepRunning: Boolean = false
    ): SavedFileEntry? {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return null

        val targetVeh = vehicleNo.trim().uppercase()
        if (targetVeh.isBlank()) {
            listener.onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
            return null
        }

        listener.onStatus("1/3 Opening Fitment Receipts page...", BannerSeverity.RUNNING, true)
        val landed = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_RECEIPT_URL)
        if (isVahanSessionExpiredUrl(landed)) {
            ensureVahanLoggedIn()
            return null
        }

        evalJs(vahanWebView, AutomationScripts.installReceiptInterceptorJs())

        // Select Criteria = Registration No./Chassis No. ("R")
        listener.onStatus("2/3 Selecting Registration/Chassis criteria...", BannerSeverity.RUNNING, true)
        val critRes = evalJs(
            vahanWebView,
            AutomationScripts.selectPfOneMenuJs("widget_cbType", "cbType_input", "R")
        )
        if (!critRes.startsWith("OK")) {
            listener.onStatus("Could not select criteria 'R' ($critRes).", BannerSeverity.ERROR, false)
            return null
        }
        delay(350)
        waitForVahanIdle()

        // Arm download/popup waiter BEFORE clicking Print
        val receiptUrlDeferred = CompletableDeferred<String>()
        pendingReceiptUrlDeferred = receiptUrlDeferred

        listener.onStatus("3/3 Requesting Fitment Receipt for $targetVeh...", BannerSeverity.RUNNING, true)
        val printRes = evalJs(vahanWebView, AutomationScripts.fillReceiptAndClickPrintJs(targetVeh))
        if (printRes != "CLICKED_PRINT") {
            listener.onStatus("Print button not found ($printRes).", BannerSeverity.ERROR, false)
            return null
        }

        // Wait up to 12s for download listener, popup window, or embedded PDF iframe
        var capturedUrl = withTimeoutOrNull(8_000) { receiptUrlDeferred.await() }.orEmpty()
        if (capturedUrl.isBlank()) {
            waitForVahanIdle(6_000)
            capturedUrl = evalJs(vahanWebView, AutomationScripts.findEmbeddedPdfUrlJs())
        }
        pendingReceiptUrlDeferred = null

        // Check for Vahan validation error (e.g. invalid number / receipt not available)
        val errRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
        val errList = jsonArrayToList(runCatching { JSONObject(errRaw).optJSONArray("errors") }.getOrNull())
        if (capturedUrl.isBlank() && errList.isNotEmpty()) {
            failWithScreenshot(targetVeh, errList.joinToString(" | "))
            return null
        }

        if (capturedUrl.isBlank()) {
            listener.onStatus(
                "Print triggered — if PDF opened inside browser, tap download or pick PDF manually.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return null
        }

        listener.onStatus("Downloading & renaming PDF for $targetVeh...", BannerSeverity.RUNNING, true)
        val ua = withContext(Dispatchers.Main) { vahanWebView.settings.userAgentString }
        val downloadResult = storage.downloadAndRenameReceiptPdf(capturedUrl, ua, targetVeh)

        return downloadResult.fold(
            onSuccess = { entry ->
                listener.onReceiptPdfSaved(entry)
                if (!keepRunning) {
                    listener.onStatus(
                        "Saved: ${entry.publicLocation}",
                        BannerSeverity.SUCCESS,
                        isRunning = false
                    )
                }
                entry
            },
            onFailure = { ex ->
                listener.onStatus(
                    "PDF download failed: ${ex.message}",
                    BannerSeverity.ERROR,
                    isRunning = false
                )
                null
            }
        )
    }

    suspend fun uploadFitmentLetter(vehicleNo: String, pdfFile: File): Boolean {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return false

        val targetVeh = vehicleNo.trim().uppercase()
        if (!pdfFile.exists() || pdfFile.length() == 0L) {
            listener.onStatus("No valid Fitment Receipt PDF selected to upload.", BannerSeverity.ERROR, false)
            return false
        }

        listener.onStatus("1/4 Opening Upload Fitment Letter...", BannerSeverity.RUNNING, true)
        val landed = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_UPLOAD_LETTER_URL)
        if (isVahanSessionExpiredUrl(landed)) {
            ensureVahanLoggedIn()
            return false
        }

        listener.onStatus("2/4 Selecting vehicle $targetVeh...", BannerSeverity.RUNNING, true)
        val selRaw = evalJs(
            vahanWebView,
            AutomationScripts.selectVehicleInDropdownByPrefixJs("widget_reg", "reg_input", targetVeh)
        )
        val selObj = runCatching { JSONObject(selRaw) }.getOrNull()
        val selStatus = selObj?.optString("status")
        if (selStatus != "SELECTED" && selStatus != "ALREADY_SELECTED") {
            listener.onStatus(
                "Vehicle $targetVeh not found in Upload Fitment Letter list ($selStatus).",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        delay(500)
        waitForVahanIdle(12_000)

        // Attach renamed PDF via DataTransfer into PrimeFaces <p:fileUpload>
        listener.onStatus("3/4 Attaching ${pdfFile.name}...", BannerSeverity.RUNNING, true)
        val b64 = storage.readFileAsBase64(pdfFile)
        val attachRaw = evalJs(
            vahanWebView,
            AutomationScripts.attachBase64PdfToUploadWidgetJs(b64, pdfFile.name)
        )
        val attachObj = runCatching { JSONObject(attachRaw) }.getOrNull()
        when (attachObj?.optString("status")) {
            "BLOCKED_DIALOG" -> {
                failWithScreenshot(targetVeh, attachObj.optString("message"))
                return false
            }
            "ATTACHED" -> { /* success */ }
            else -> {
                failWithScreenshot(
                    targetVeh,
                    "Could not attach PDF to upload widget: ${attachObj?.optString("message").orEmpty().ifBlank { attachRaw }}"
                )
                return false
            }
        }

        delay(700)
        listener.onStatus("4/4 Clicking Upload button...", BannerSeverity.RUNNING, true)
        val clickRes = evalJs(vahanWebView, AutomationScripts.clickUploadFitmentButtonJs())
        if (clickRes != "CLICKED_UPLOAD") {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "PDF attached! Please review & tap Upload button on page.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        delay(1_000)
        waitForVahanIdle(15_000)
        val feedbackRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
        val feedback = runCatching { JSONObject(feedbackRaw) }.getOrNull()
        val errs = jsonArrayToList(feedback?.optJSONArray("errors"))
        val infos = jsonArrayToList(feedback?.optJSONArray("infos"))

        if (errs.isNotEmpty()) {
            failWithScreenshot(targetVeh, errs.joinToString(" | "))
            return false
        }

        val doneMsg = infos.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: "Fitment Letter (${pdfFile.name}) upload submitted!"
        listener.onStatus(doneMsg, BannerSeverity.SUCCESS, isRunning = false)
        return true
    }

    suspend fun runFullReceiptAndUpload(vehicleNo: String) {
        val entry = downloadAndRenameFitmentReceipt(vehicleNo, keepRunning = true) ?: return
        delay(600)
        uploadFitmentLetter(vehicleNo, entry.file)
    }

    private fun jsonArrayToList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) list.add(s)
        }
        return list
    }
}
