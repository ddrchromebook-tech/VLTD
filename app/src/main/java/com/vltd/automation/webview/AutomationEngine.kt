package com.vltd.automation.webview

import android.view.Window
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
import com.vltd.automation.model.VahanLoginProfile
import com.vltd.automation.parser.WhatsAppDetailsParser
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.service.VahanSessionKeepAliveState
import com.vltd.automation.simulator.VltdPacketBuilder
import com.vltd.automation.simulator.VltdPacketConfig
import com.vltd.automation.simulator.VltdPacketType
import com.vltd.automation.simulator.VltdSimulatorState
import com.vltd.automation.simulator.VltdTcpClient
import com.vltd.automation.simulator.VltdTcpEndpoint
import com.vltd.automation.storage.LocalMediaStorage
import com.vltd.automation.util.NetworkResilience
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

class AutomationEngine(
    private val vahanWebViewProvider: () -> WebView,
    private val gpsBullWebViewProvider: () -> WebView,
    private val prefs: AppPreferences,
    private val storage: LocalMediaStorage,
    private val listener: Listener
) {

    private val vahanWebView: WebView
        get() = vahanWebViewProvider()

    private val gpsBullWebView: WebView
        get() = gpsBullWebViewProvider()

    interface Listener {
        fun onStatus(message: String, severity: BannerSeverity, isRunning: Boolean)
        fun onSwitchPortal(tab: PortalTab)
        fun onCollapsePanel(collapse: Boolean)
        fun onImeiIccidCaptured(imei: String, iccid: String)
        fun onActivationStatusUpdated(result: ActivationStatusResult)
        fun onErrorScreenshotSaved(entry: SavedFileEntry, reason: String)
        fun onReceiptPdfSaved(entry: SavedFileEntry)
        fun onSessionExpired(portal: PortalTab, url: String)
        fun onPrepareAutoUpload(file: File) {}
        fun onClearAutoUpload() {}
        fun onExpectReceiptTransfer(transferId: String) {}
        fun onClearReceiptTransfer(transferId: String) {}
        fun onStopBackgroundSimulator() {}
        fun onManualActvCommandReady(command: String, code6: String) {}
        fun onRequestScreenshotWindow(): Window? = null
    }

    private sealed class NavResult {
        data class Loaded(val url: String) : NavResult()
        data class Error(val reason: String) : NavResult()
    }

    private class PendingNavigation(
        val targetUrl: String,
        val deferred: CompletableDeferred<NavResult>,
        @Volatile var sawStart: Boolean = false
    )

    private data class ReceiptSignal(
        val url: String,
        val mimeType: String? = null,
        val contentDisposition: String? = null
    )

    private data class AjaxTransportError(
        val statusCode: Int,
        val message: String,
        val timestampMs: Long
    )

    @Volatile
    private var pendingVahanNav: PendingNavigation? = null

    @Volatile
    private var pendingGpsBullNav: PendingNavigation? = null

    @Volatile
    private var receiptWorkflowActive: Boolean = false

    @Volatile
    private var pendingReceiptUrlDeferred: CompletableDeferred<ReceiptSignal>? = null

    @Volatile
    private var pendingReceiptTransferId: String = ""

    @Volatile
    private var pendingReceiptBytesDeferred: CompletableDeferred<Result<ByteArray>>? = null

    @Volatile
    private var pendingReceiptPrintDeferred: CompletableDeferred<String>? = null

    @Volatile
    private var pendingAutoUploadDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var lastActivationPanelMissing: Boolean = false

    @Volatile
    private var lastTransientActivationError: Boolean = false

    @Volatile
    private var lastVahanAjaxError: AjaxTransportError? = null

    fun notifyPageStarted(portal: PortalTab, url: String) {
        if (url.isBlank() || url.equals("about:blank", ignoreCase = true)) return
        val nav = if (portal == PortalTab.VAHAN) pendingVahanNav else pendingGpsBullNav
        if (nav != null) {
            nav.sawStart = true
        }
    }

    fun notifyPageFinished(portal: PortalTab, url: String) {
        if (url.isBlank() || url.equals("about:blank", ignoreCase = true)) return
        val nav = (if (portal == PortalTab.VAHAN) pendingVahanNav else pendingGpsBullNav) ?: return
        if (nav.sawStart ||
            url.equals(nav.targetUrl, ignoreCase = true) ||
            (portal == PortalTab.VAHAN && isVahanSessionExpiredUrl(url))
        ) {
            nav.deferred.complete(NavResult.Loaded(url))
        }
    }

    fun notifyPageError(portal: PortalTab, description: String) {
        val nav = if (portal == PortalTab.VAHAN) pendingVahanNav else pendingGpsBullNav
        nav?.deferred?.complete(NavResult.Error(description.ifBlank { "Page load failed" }))
    }

    fun notifyVahanAjaxError(statusCode: Int, message: String) {
        lastVahanAjaxError = AjaxTransportError(
            statusCode = statusCode,
            message = message,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun clearVahanAjaxError() {
        lastVahanAjaxError = null
    }

    private fun hasRecentTransientAjaxError(sinceMs: Long): Boolean {
        val err = lastVahanAjaxError ?: return false
        if (err.timestampMs < sinceMs - 200L) return false
        return NetworkResilience.isTransientHttpStatus(err.statusCode) ||
            NetworkResilience.isTransientErrorMessage(err.message)
    }

    private fun consumeTransientAjaxError(sinceMs: Long): AjaxTransportError? {
        val err = lastVahanAjaxError ?: return null
        if (err.timestampMs < sinceMs - 200L) return null
        if (!NetworkResilience.isTransientHttpStatus(err.statusCode) &&
            !NetworkResilience.isTransientErrorMessage(err.message)
        ) {
            return null
        }
        lastVahanAjaxError = null
        return err
    }

    private suspend fun recoverIfTransientAjaxError(
        stepStartMs: Long,
        stepLabel: String,
        attempt: Int,
        maxAttempts: Int = MAX_AJAX_STEP_ATTEMPTS
    ): Boolean {
        val err = consumeTransientAjaxError(stepStartMs) ?: return false
        evalJs(vahanWebView, AutomationScripts.recoverFromVahanAjaxErrorJs())
        if (attempt + 1 >= maxAttempts) return false
        val friendly = NetworkResilience.friendlyTransportErrorMessage(err.statusCode, err.message)
        listener.onStatus(
            "$stepLabel: $friendly — retrying (${attempt + 2}/$maxAttempts)...",
            BannerSeverity.RUNNING,
            isRunning = true
        )
        delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_500L))
        return true
    }

    /**
     * Returns true while an active Fitment Receipt workflow owns receipt capture so duplicate
     * popup / DownloadListener signals are absorbed cleanly instead of triggering standalone downloads.
     */
    fun tryConsumeReceiptDownload(
        url: String,
        mimeType: String? = null,
        contentDisposition: String? = null
    ): Boolean {
        if (!receiptWorkflowActive && pendingReceiptUrlDeferred == null) return false
        pendingReceiptUrlDeferred?.complete(ReceiptSignal(url, mimeType, contentDisposition))
        return true
    }

    fun onReceiptBytesReceived(transferId: String, bytes: ByteArray) {
        val tid = transferId.trim()
        if (tid.isBlank() || tid != pendingReceiptTransferId) return
        pendingReceiptBytesDeferred?.complete(Result.success(bytes))
    }

    fun onReceiptTransferFailed(transferId: String, reason: String) {
        val tid = transferId.trim()
        if (tid.isBlank() || tid != pendingReceiptTransferId) return
        pendingReceiptBytesDeferred?.complete(
            Result.failure(IllegalStateException(reason.ifBlank { "PDF transfer failed" }))
        )
    }

    /**
     * Returns true when an active Fitment Receipt workflow owns window.print() so manual Browser
     * Print button clicks can be handled standalone by MainActivity.
     */
    fun tryConsumeReceiptPrint(url: String): Boolean {
        if (!receiptWorkflowActive && pendingReceiptPrintDeferred == null) return false
        pendingReceiptPrintDeferred?.complete(url)
        return true
    }

    fun notifyAutoUploadFileConsumed() {
        pendingAutoUploadDeferred?.complete(Unit)
    }

    private suspend fun evalJs(
        webView: WebView,
        script: String,
        timeoutMs: Long = EVAL_JS_TIMEOUT_MS
    ): String {
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    webView.evaluateJavascript(script) { raw ->
                        if (cont.isActive) {
                            cont.resume(unquoteEvalResult(raw))
                        }
                    }
                }
            }
        }.orEmpty()
    }

    private suspend fun currentUrl(webView: WebView): String =
        withContext(Dispatchers.Main) { webView.url.orEmpty() }

    private suspend fun navigateAndWait(
        webView: WebView,
        portal: PortalTab,
        targetUrl: String,
        timeoutMs: Long = 20_000L
    ): NavResult {
        var lastError: NavResult.Error? = null
        for (attempt in 0 until MAX_NAV_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            val nav = PendingNavigation(targetUrl, CompletableDeferred())
            withContext(Dispatchers.Main) {
                if (portal == PortalTab.VAHAN) {
                    pendingVahanNav?.deferred?.cancel()
                    pendingVahanNav = nav
                } else {
                    pendingGpsBullNav?.deferred?.cancel()
                    pendingGpsBullNav = nav
                }
                webView.loadUrl(targetUrl)
            }
            val result = try {
                val awaited = withTimeoutOrNull(timeoutMs) { nav.deferred.await() }
                val res = if (awaited != null) {
                    awaited
                } else {
                    val actualUrl = currentUrl(webView)
                    val targetMatches = nav.sawStart || actualUrl.equals(targetUrl, ignoreCase = true)
                    val readyState = if (targetMatches && actualUrl.isNotBlank()) {
                        evalJs(webView, "(function(){return document.readyState || '';})();", timeoutMs = 2_000L)
                    } else {
                        ""
                    }
                    if (targetMatches && readyState == "complete" && actualUrl.isNotBlank()) {
                        NavResult.Loaded(actualUrl)
                    } else {
                        NavResult.Error("Navigation timed out loading $targetUrl")
                    }
                }
                if (res is NavResult.Loaded) {
                    delay(120)
                }
                res
            } finally {
                if (portal == PortalTab.VAHAN) {
                    if (pendingVahanNav === nav) pendingVahanNav = null
                } else {
                    if (pendingGpsBullNav === nav) pendingGpsBullNav = null
                }
            }

            if (result is NavResult.Loaded) {
                if (portal == PortalTab.VAHAN && UrlValidator.isTrustedVahanUrl(result.url)) {
                    val proxyCheckRaw = evalJs(vahanWebView, AutomationScripts.detectProxyErrorPageJs())
                    val proxyCheck = runCatching { JSONObject(proxyCheckRaw) }.getOrNull()
                    if (proxyCheck?.optBoolean("isProxyError") == true) {
                        val code = proxyCheck.optInt("code", 502)
                        val title = proxyCheck.optNonNullString("title").ifBlank { "HTTP $code" }
                        lastError = NavResult.Error("HTTP $code ($title)")
                        if (attempt + 1 < MAX_NAV_ATTEMPTS) {
                            listener.onStatus(
                                "Parivahan returned HTTP $code — retrying (${attempt + 2}/$MAX_NAV_ATTEMPTS)...",
                                BannerSeverity.RUNNING,
                                isRunning = true
                            )
                            delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_500L))
                            continue
                        }
                        return lastError
                    }
                    evalJs(vahanWebView, AutomationScripts.installVahanResilienceHookJs())
                    if (result.url.contains("/vltdmaker/vahan/user/", ignoreCase = true) &&
                        !isVahanSessionExpiredUrl(result.url)
                    ) {
                        VahanSessionKeepAliveState.recordForegroundActivity()
                    }
                }
                return result
            }

            val err = result as NavResult.Error
            lastError = err
            if (NetworkResilience.isTransientErrorMessage(err.reason) && attempt + 1 < MAX_NAV_ATTEMPTS) {
                listener.onStatus(
                    "${portal.name} temporary error (${err.reason}) — retrying (${attempt + 2}/$MAX_NAV_ATTEMPTS)...",
                    BannerSeverity.RUNNING,
                    isRunning = true
                )
                delay(NetworkResilience.retryDelayMs(attempt, baseMs = 1_500L))
                continue
            }
            return err
        }
        return lastError ?: NavResult.Error("Page load failed after retries")
    }

    private suspend fun ensureVahanLoggedIn(): Boolean {
        var url = currentUrl(vahanWebView)
        // Avoid startup race right after launch while initial VAHAN_HOME_URL is still loading
        if (url.isBlank() || url.equals("about:blank", ignoreCase = true)) {
            val waitDeadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < waitDeadline) {
                delay(250)
                url = currentUrl(vahanWebView)
                if (url.isNotBlank() && !url.equals("about:blank", ignoreCase = true)) break
            }
            if (url.isBlank() || url.equals("about:blank", ignoreCase = true)) {
                val nav = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_HOME_URL, 15_000L)
                if (nav is NavResult.Error) {
                    listener.onStatus("Network error loading Vahan: ${nav.reason}", BannerSeverity.ERROR, false)
                    return false
                }
                url = (nav as NavResult.Loaded).url
            }
        }

        if (!UrlValidator.isTrustedVahanUrl(url) || isVahanSessionExpiredUrl(url)) {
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

    private suspend fun waitForVahanIdle(
        maxWaitMs: Long = 12_000L,
        sinceMs: Long = System.currentTimeMillis()
    ): Boolean {
        val waitStartMs = System.currentTimeMillis()
        val deadline = waitStartMs + maxWaitMs
        var consecutiveIdle = 0
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            if (hasRecentTransientAjaxError(sinceMs)) {
                evalJs(vahanWebView, AutomationScripts.recoverFromVahanAjaxErrorJs())
                return false
            }
            val raw = evalJs(vahanWebView, AutomationScripts.isVahanIdleJs())
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val url = obj?.optNonNullString("url").orEmpty()
            if (url.isNotBlank() && (!UrlValidator.isTrustedVahanUrl(url) || isVahanSessionExpiredUrl(url))) {
                listener.onSessionExpired(PortalTab.VAHAN, url)
                return false
            }
            if (obj?.optBoolean("idle") == true) {
                consecutiveIdle++
                if (consecutiveIdle >= 2) return true
            } else {
                consecutiveIdle = 0
            }
            delay(100)
        }
        return false
    }

    private suspend fun waitForElement(
        elementId: String,
        maxWaitMs: Long = 10_000L,
        visibleOnly: Boolean = true,
        abortOnTransientSinceMs: Long = 0L
    ): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        val script = if (visibleOnly) {
            AutomationScripts.checkElementVisibleJs(elementId)
        } else {
            AutomationScripts.checkElementExistsJs(elementId)
        }
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            if (abortOnTransientSinceMs > 0L && hasRecentTransientAjaxError(abortOnTransientSinceMs)) {
                return false
            }
            if (evalJs(vahanWebView, script) == "YES") {
                return true
            }
            delay(100)
        }
        return false
    }

    private suspend fun waitForSelectOption(
        selectInputId: String,
        optionValue: String,
        maxWaitMs: Long = 10_000L,
        fallbackLabel: String = "",
        abortOnTransientSinceMs: Long = 0L
    ): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            if (abortOnTransientSinceMs > 0L && hasRecentTransientAjaxError(abortOnTransientSinceMs)) {
                return false
            }
            if (evalJs(
                    vahanWebView,
                    AutomationScripts.checkSelectHasOptionJs(selectInputId, optionValue, fallbackLabel)
                ) == "YES"
            ) {
                return true
            }
            delay(100)
        }
        return false
    }

    private suspend fun handleExpiredDuringFlow(): Boolean {
        val url = currentUrl(vahanWebView)
        if (!UrlValidator.isTrustedVahanUrl(url) || isVahanSessionExpiredUrl(url)) {
            ensureVahanLoggedIn()
            return true
        }
        return false
    }

    // ==================== WORKFLOW 1: ADD NEW VLTD ====================

    suspend fun runAddNewVltd(input: AddVltdInput) {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return

        listener.onStatus("1/7 Opening Add/Remove VLTD page...", BannerSeverity.RUNNING, true)
        val nav = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_ADD_VLTD_URL)
        if (nav is NavResult.Error) {
            listener.onStatus("Failed to load Add/Remove VLTD page: ${nav.reason}", BannerSeverity.ERROR, false)
            return
        }
        val landed = (nav as NavResult.Loaded).url
        if (!UrlValidator.isTrustedVahanUrl(landed) || isVahanSessionExpiredUrl(landed)) {
            ensureVahanLoggedIn()
            return
        }
        waitForVahanIdle(8_000L)
        if (handleExpiredDuringFlow()) return

        // Step 1: Select ADD NEW VLTD radio (#rb:0) with transient 502/503/504 auto-retry
        listener.onStatus("2/7 Selecting ADD NEW VLTD...", BannerSeverity.RUNNING, true)
        if (!waitForElement("rb:0", maxWaitMs = 8_000L, visibleOnly = false) &&
            !waitForElement("kit_maker", maxWaitMs = 2_000L, visibleOnly = true)
        ) {
            failWithScreenshot(input.vahanSerial, "ADD NEW VLTD radio button (#rb:0) did not load.")
            return
        }
        var radioReady = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val radioRes = evalJs(vahanWebView, AutomationScripts.selectAddNewVltdRadioJs())
            if (radioRes == "NOT_FOUND") {
                failWithScreenshot(input.vahanSerial, "ADD NEW VLTD radio button not found on page.")
                return
            }
            if (radioRes == "CLICKED") delay(120)
            if (waitForElement("kit_maker", visibleOnly = true, abortOnTransientSinceMs = stepStartMs) &&
                waitForVahanIdle(sinceMs = stepStartMs)
            ) {
                radioReady = true
                break
            }
            if (handleExpiredDuringFlow()) return
            if (!recoverIfTransientAjaxError(stepStartMs, "Select ADD NEW VLTD", attempt)) break
        }
        if (!radioReady) {
            failWithScreenshot(input.vahanSerial, "VLTD Maker form did not load after selecting ADD NEW VLTD.")
            return
        }

        // Step 2: Select VLTD Maker = TRIPPLE7BULL INNOVATIONS PVT LTD (150)
        listener.onStatus("3/7 Selecting Maker: TRIPPLE7BULL...", BannerSeverity.RUNNING, true)
        var makerReady = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val makerRes = evalJs(
                vahanWebView,
                AutomationScripts.selectPfOneMenuJs(
                    "widget_kit_maker",
                    "kit_maker_input",
                    VahanConstants.MAKER_TRIPPLE7BULL_CODE,
                    VahanConstants.MAKER_TRIPPLE7BULL_LABEL,
                    forceTrigger = attempt > 0
                )
            )
            if (!makerRes.startsWith("OK")) {
                failWithScreenshot(input.vahanSerial, "Could not select Maker TRIPPLE7BULL ($makerRes).")
                return
            }
            if (makerRes != "OK_ALREADY") delay(120)
            if (waitForSelectOption(
                    "kit_alloted_model_input",
                    VahanConstants.MODEL_GPSBULL_4G_CODE,
                    fallbackLabel = VahanConstants.MODEL_GPSBULL_4G_LABEL,
                    abortOnTransientSinceMs = stepStartMs
                ) && waitForVahanIdle(sinceMs = stepStartMs)
            ) {
                makerReady = true
                break
            }
            if (handleExpiredDuringFlow()) return
            if (!recoverIfTransientAjaxError(stepStartMs, "Load GPSBULL-4G Model", attempt)) break
        }
        if (!makerReady) {
            failWithScreenshot(input.vahanSerial, "Model GPSBULL-4G did not load after selecting Maker.")
            return
        }

        // Step 3: Select VLTD Model = GPSBULL-4G (GPSB4GA)
        listener.onStatus("4/7 Selecting Model: GPSBULL-4G...", BannerSeverity.RUNNING, true)
        var modelReady = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val modelRes = evalJs(
                vahanWebView,
                AutomationScripts.selectPfOneMenuJs(
                    "widget_kit_alloted_model",
                    "kit_alloted_model_input",
                    VahanConstants.MODEL_GPSBULL_4G_CODE,
                    VahanConstants.MODEL_GPSBULL_4G_LABEL,
                    forceTrigger = attempt > 0
                )
            )
            if (!modelRes.startsWith("OK")) {
                failWithScreenshot(input.vahanSerial, "Could not select Model GPSBULL-4G ($modelRes).")
                return
            }
            if (modelRes != "OK_ALREADY") delay(120)
            // Selecting GPSBULL-4G swaps #serialNo dropdown -> #txt_SrNo text input
            if (waitForElement("txt_SrNo", visibleOnly = true, abortOnTransientSinceMs = stepStartMs) &&
                waitForVahanIdle(sinceMs = stepStartMs)
            ) {
                modelReady = true
                break
            }
            if (handleExpiredDuringFlow()) return
            if (!recoverIfTransientAjaxError(stepStartMs, "Load Serial Input", attempt)) break
        }
        if (!modelReady) {
            failWithScreenshot(input.vahanSerial, "VLTD Serial text input (#txt_SrNo) did not render.")
            return
        }

        // Step 4: Fill VLTD Serial Number & verify IMEI + ICC ID auto-population
        listener.onStatus("5/7 Filling Serial & verifying IMEI / ICC ID...", BannerSeverity.RUNNING, true)
        var imei = ""
        var iccid = ""
        var errList = emptyList<String>()
        var warnList = emptyList<String>()
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val srRes = evalJs(vahanWebView, AutomationScripts.fillVltdSerialAndTriggerJs(input.vahanSerial))
            if (srRes != "TRIGGERED") {
                failWithScreenshot(input.vahanSerial, "Could not type serial into #txt_SrNo.")
                return
            }

            delay(220)
            if (!waitForVahanIdle(12_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return

            imei = ""
            iccid = ""
            errList = emptyList()
            warnList = emptyList()
            val verifyDeadline = System.currentTimeMillis() + 9_000L
            while (System.currentTimeMillis() < verifyDeadline) {
                currentCoroutineContext().ensureActive()
                val checkRaw = evalJs(vahanWebView, AutomationScripts.readImeiIccidAndErrorsJs())
                val obj = runCatching { JSONObject(checkRaw) }.getOrNull()
                imei = obj?.optNonNullString("imei").orEmpty()
                iccid = obj?.optNonNullString("iccid").orEmpty()
                errList = jsonArrayToList(obj?.optJSONArray("errors"))
                warnList = jsonArrayToList(obj?.optJSONArray("warnings"))
                if (imei.isNotBlank() && iccid.isNotBlank() && errList.isEmpty()) {
                    break
                }
                if (errList.isNotEmpty()) break
                if (hasRecentTransientAjaxError(stepStartMs)) break
                delay(200)
            }

            if (imei.isNotBlank() && iccid.isNotBlank() && errList.isEmpty()) break
            if (errList.isNotEmpty()) break // Business/validation error from Vahan — never retry
            if (!recoverIfTransientAjaxError(stepStartMs, "Verify Serial IMEI/ICCID", attempt)) break
        }

        if (errList.isNotEmpty() || imei.isBlank() || iccid.isBlank()) {
            val reason = when {
                errList.isNotEmpty() -> errList.joinToString(" | ")
                warnList.isNotEmpty() -> warnList.joinToString(" | ")
                else -> "IMEI / ICC ID did not auto-fill for serial ${input.vahanSerial}"
            }
            failWithScreenshot(input.vahanSerial, reason)
            return
        }

        VahanSessionKeepAliveState.recordForegroundActivity()
        listener.onImeiIccidCaptured(imei, iccid)

        // Step 5: Select Service Provider = Growspace (value="27") in SelectCheckboxMenu
        listener.onStatus("6/7 Selecting Service Provider: Growspace...", BannerSeverity.RUNNING, true)
        var growspaceOk = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val spRes = evalJs(
                vahanWebView,
                AutomationScripts.selectGrowspaceServiceProviderJs(
                    VahanConstants.PROVIDER_GROWSPACE_CODE,
                    forceTrigger = attempt > 0
                )
            )
            if (!spRes.startsWith("OK")) {
                failWithScreenshot(input.vahanSerial, "Could not select Growspace service provider ($spRes).")
                return
            }
            delay(120)
            if (waitForVahanIdle(8_000L, sinceMs = stepStartMs) && !hasRecentTransientAjaxError(stepStartMs)) {
                growspaceOk = true
                break
            }
            if (handleExpiredDuringFlow()) return
            if (!recoverIfTransientAjaxError(stepStartMs, "Select Growspace", attempt)) break
        }
        if (!growspaceOk) {
            failWithScreenshot(input.vahanSerial, "Parivahan failed to apply Growspace service provider after retries.")
            return
        }

        // Step 6: Fill Vehicle Details
        listener.onStatus("7/7 Filling Vehicle Details...", BannerSeverity.RUNNING, true)
        var regTypeOk = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val regTypeRes = evalJs(
                vahanWebView,
                AutomationScripts.selectPfOneMenuJs(
                    "widget_reg_type",
                    "reg_type_input",
                    input.regType.vahanCode,
                    forceTrigger = attempt > 0
                )
            )
            if (!regTypeRes.startsWith("OK")) {
                failWithScreenshot(input.vahanSerial, "Could not select Registration Type ($regTypeRes).")
                return
            }
            if (regTypeRes != "OK_ALREADY") delay(120)
            if (waitForVahanIdle(10_000L, sinceMs = stepStartMs) && !hasRecentTransientAjaxError(stepStartMs)) {
                regTypeOk = true
                break
            }
            if (handleExpiredDuringFlow()) return
            if (!recoverIfTransientAjaxError(stepStartMs, "Select Registration Type", attempt)) break
        }
        if (!regTypeOk) {
            failWithScreenshot(input.vahanSerial, "Parivahan failed to load Registration Type fields after retries.")
            return
        }

        var readyForGetDetails = true
        when (input.regType) {
            RegistrationType.OLD_VEHICLE -> {
                if (!waitForElement("reg_no", visibleOnly = true)) {
                    failWithScreenshot(input.vahanSerial, "Vehicle Registration No field (#reg_no) did not appear.")
                    return
                }
                val cleanReg = input.oldRegNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
                if (cleanReg.isNotBlank()) {
                    evalJs(
                        vahanWebView,
                        AutomationScripts.fillTextInputJs("reg_no", cleanReg, fireBlur = false, stripNonAlnum = true)
                    )
                } else {
                    readyForGetDetails = false
                }
            }

            RegistrationType.NEW_VEHICLE -> {
                if (!waitForElement("temp_reg_no", visibleOnly = true) ||
                    !waitForElement("stateCd", visibleOnly = true)
                ) {
                    failWithScreenshot(input.vahanSerial, "New Vehicle fields did not render.")
                    return
                }
                val cleanChassis = input.chassisNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
                if (cleanChassis.isNotBlank()) {
                    var chassisOk = false
                    for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
                        clearVahanAjaxError()
                        val stepStartMs = System.currentTimeMillis()
                        evalJs(
                            vahanWebView,
                            AutomationScripts.fillTextInputJs("temp_reg_no", cleanChassis, fireBlur = true, stripNonAlnum = true)
                        )
                        delay(180)
                        if (waitForVahanIdle(10_000L, sinceMs = stepStartMs) && !hasRecentTransientAjaxError(stepStartMs)) {
                            chassisOk = true
                            break
                        }
                        if (handleExpiredDuringFlow()) return
                        if (!recoverIfTransientAjaxError(stepStartMs, "Validate Chassis No", attempt)) break
                    }
                    if (!chassisOk) {
                        failWithScreenshot(input.vahanSerial, "Parivahan failed to validate Chassis No after retries.")
                        return
                    }
                } else {
                    readyForGetDetails = false
                }

                val cleanEng5 = WhatsAppDetailsParser.extractEngineLast5(input.engineLast5)
                if (cleanEng5.isNotBlank()) {
                    var eng5Ok = false
                    for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
                        clearVahanAjaxError()
                        val stepStartMs = System.currentTimeMillis()
                        evalJs(
                            vahanWebView,
                            AutomationScripts.fillTextInputJs("temp_eng_no", cleanEng5, fireBlur = true, stripNonAlnum = true)
                        )
                        delay(180)
                        if (waitForVahanIdle(10_000L, sinceMs = stepStartMs) && !hasRecentTransientAjaxError(stepStartMs)) {
                            eng5Ok = true
                            break
                        }
                        if (handleExpiredDuringFlow()) return
                        if (!recoverIfTransientAjaxError(stepStartMs, "Validate Engine Last 5", attempt)) break
                    }
                    if (!eng5Ok) {
                        failWithScreenshot(input.vahanSerial, "Parivahan failed to validate Engine Last 5 after retries.")
                        return
                    }
                } else {
                    readyForGetDetails = false
                }

                // Always auto-select State (default Gujarat "GJ") with label fallback (e.g. TG/TS, OR/OD)
                val stateCode = input.stateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
                val stateLabel = VahanConstants.findStateLabel(stateCode)
                var stateOk = false
                for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
                    clearVahanAjaxError()
                    val stepStartMs = System.currentTimeMillis()
                    val stateRes = evalJs(
                        vahanWebView,
                        AutomationScripts.selectPfOneMenuJs(
                            "widget_stateCd",
                            "stateCd_input",
                            stateCode,
                            stateLabel,
                            forceTrigger = attempt > 0
                        )
                    )
                    if (!stateRes.startsWith("OK")) break
                    if (stateRes != "OK_ALREADY") delay(180)
                    if (waitForVahanIdle(10_000L, sinceMs = stepStartMs) && !hasRecentTransientAjaxError(stepStartMs)) {
                        if (input.rtoCode.isBlank() ||
                            waitForSelectOption("offCd_input", input.rtoCode, 6_000L, abortOnTransientSinceMs = stepStartMs)
                        ) {
                            stateOk = true
                            break
                        }
                        // If state was ALREADY selected but RTO options failed to load earlier, force-retrigger once
                        if (stateRes == "OK_ALREADY" && attempt + 1 < MAX_AJAX_STEP_ATTEMPTS) {
                            continue
                        }
                    }
                    if (handleExpiredDuringFlow()) return
                    if (!recoverIfTransientAjaxError(stepStartMs, "Load State RTOs", attempt)) break
                }
                if (!stateOk) {
                    readyForGetDetails = false
                } else {
                    if (input.rtoCode.isNotBlank()) {
                        clearVahanAjaxError()
                        val rtoStartMs = System.currentTimeMillis()
                        val rtoRes = evalJs(
                            vahanWebView,
                            AutomationScripts.selectPfOneMenuJs("widget_offCd", "offCd_input", input.rtoCode)
                        )
                        if (rtoRes.startsWith("OK")) {
                            delay(120)
                            waitForVahanIdle(5_000L, sinceMs = rtoStartMs)
                            if (handleExpiredDuringFlow()) return
                        } else {
                            readyForGetDetails = false
                        }
                    } else {
                        readyForGetDetails = false
                    }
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

        // Step 7: Click Get Details -> Pause cleanly for manual Save / Close / OTP (auto-retry on transient 502/503/504)
        listener.onStatus("Clicking Get Details...", BannerSeverity.RUNNING, true)
        var otpOpen = false
        var saveOpen = false
        var postErrors = emptyList<String>()
        var postWarnings = emptyList<String>()
        var unrecoveredTransientMsg = ""
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val clickRes = evalJs(vahanWebView, AutomationScripts.clickGetDetailsButtonJs())
            if (clickRes != "CLICKED") {
                failWithScreenshot(input.vahanSerial, "Get Details button not found ($clickRes).")
                return
            }
            delay(250)
            if (!waitForVahanIdle(15_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return

            val postRaw = evalJs(vahanWebView, AutomationScripts.checkPostGetDetailsStateJs())
            val postObj = runCatching { JSONObject(postRaw) }.getOrNull()
            otpOpen = postObj?.optBoolean("otpDlgOpen") == true
            saveOpen = postObj?.optBoolean("saveDlgOpen") == true
            postErrors = jsonArrayToList(postObj?.optJSONArray("errors"))
            postWarnings = jsonArrayToList(postObj?.optJSONArray("warnings"))

            if (otpOpen || saveOpen || postErrors.isNotEmpty() || postWarnings.isNotEmpty()) {
                unrecoveredTransientMsg = ""
                break
            }
            val transientErr = lastVahanAjaxError?.takeIf { hasRecentTransientAjaxError(stepStartMs) }
            if (transientErr != null) {
                if (recoverIfTransientAjaxError(stepStartMs, "Get Details", attempt)) {
                    continue
                }
                unrecoveredTransientMsg = NetworkResilience.friendlyTransportErrorMessage(
                    transientErr.statusCode,
                    transientErr.message
                )
            }
            break
        }

        if (unrecoveredTransientMsg.isNotBlank()) {
            failWithScreenshot(
                input.primaryVehicleKey().ifBlank { input.vahanSerial },
                "$unrecoveredTransientMsg — Get Details did not complete. Please retry."
            )
            return
        }

        // If Save/OTP dialog opened cleanly, do NOT abort on non-fatal warning banners!
        if (!otpOpen && !saveOpen && (postErrors.isNotEmpty() || postWarnings.isNotEmpty())) {
            val combined = (postErrors + postWarnings).joinToString(" | ")
            failWithScreenshot(input.primaryVehicleKey().ifBlank { input.vahanSerial }, combined)
            return
        }
        if (postErrors.isNotEmpty()) {
            failWithScreenshot(input.primaryVehicleKey().ifBlank { input.vahanSerial }, postErrors.joinToString(" | "))
            return
        }

        VahanSessionKeepAliveState.recordForegroundActivity()
        if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
        val msg = when {
            otpOpen -> "OTP dialog opened — enter OTP & click Save/Close manually."
            saveOpen -> "Details fetched! Review & click Save / Close manually."
            else -> "Get Details submitted! Review screen & click Save / Close manually."
        }
        listener.onStatus(msg, BannerSeverity.SUCCESS, isRunning = false)
    }

    private suspend fun failWithScreenshot(tag: String, reason: String) {
        evalJs(vahanWebView, AutomationScripts.scrollToErrorBannerJs())
        delay(350)
        val entry = try {
            storage.captureWebViewErrorScreenshot(
                webView = vahanWebView,
                tag = tag,
                window = listener.onRequestScreenshotWindow()
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        if (entry != null) {
            listener.onErrorScreenshotSaved(entry, reason)
            listener.onStatus(
                "Error saved (${entry.displayName}): $reason",
                BannerSeverity.ERROR,
                isRunning = false
            )
        } else {
            listener.onStatus(
                "Error: $reason",
                BannerSeverity.ERROR,
                isRunning = false
            )
        }
    }

    // ==================== WORKFLOW 2: VLTD ACTIVATION & GPSBULL OTA ====================

    suspend fun checkActivationStatus(
        vehicleNo: String,
        keepRunning: Boolean = false
    ): ActivationStatusResult? {
        lastActivationPanelMissing = false
        lastTransientActivationError = false
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return null

        val targetVeh = vehicleNo.trim().uppercase(Locale.US)
        val targetClean = targetVeh.replace(Regex("[^A-Z0-9]"), "")
        val curUrl = currentUrl(vahanWebView)
        var fastRefresh = false

        if (UrlValidator.isTrustedVahanUrl(curUrl) &&
            curUrl.contains("vltdactivation.xhtml", ignoreCase = true)
        ) {
            val existing = scrapeCurrentActivation()
            if (existing != null && matchesVehicle(existing, targetVeh, targetClean)) {
                fastRefresh = true
            }
        }

        if (!fastRefresh) {
            val onActivationPage = UrlValidator.isTrustedVahanUrl(curUrl) &&
                curUrl.contains("vltdactivation.xhtml", ignoreCase = true)

            if (onActivationPage) {
                // Close any lingering #dialog from a previous vehicle before switching
                evalJs(vahanWebView, AutomationScripts.closeActivationDialogJs())
                delay(100)
            } else {
                listener.onStatus("Opening VLTD Activation page...", BannerSeverity.RUNNING, true)
                val nav = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_ACTIVATION_URL)
                if (nav is NavResult.Error) {
                    if (NetworkResilience.isTransientErrorMessage(nav.reason)) {
                        lastTransientActivationError = true
                    }
                    if (!keepRunning || !lastTransientActivationError) {
                        listener.onStatus("Failed to load VLTD Activation page: ${nav.reason}", BannerSeverity.ERROR, false)
                    }
                    return null
                }
                val landed = (nav as NavResult.Loaded).url
                if (!UrlValidator.isTrustedVahanUrl(landed) || isVahanSessionExpiredUrl(landed)) {
                    ensureVahanLoggedIn()
                    return null
                }
            }

            if (!selectPendingAndVehicle(targetVeh, allowReloadOnNotFound = onActivationPage, keepRunning = keepRunning)) {
                return null
            }
        }

        listener.onStatus("Refreshing Activation Status for $targetVeh...", BannerSeverity.RUNNING, true)
        var result: ActivationStatusResult? = null
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val clickRes = evalJs(
                vahanWebView,
                AutomationScripts.clickViewActivationStatusJs(allowDialogRefresh = fastRefresh)
            )
            if (clickRes == "NO_BUTTON") {
                listener.onStatus("View Activation Status button not found yet.", BannerSeverity.WARNING, false)
                return null
            }
            delay(220)
            if (!waitForVahanIdle(15_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return null

            if (hasRecentTransientAjaxError(stepStartMs)) {
                if (recoverIfTransientAjaxError(stepStartMs, "Refresh Activation Status", attempt)) {
                    continue
                }
                lastTransientActivationError = true
                break
            }
            result = scrapeCurrentActivation()
            if (result != null) break
            if (!recoverIfTransientAjaxError(stepStartMs, "Refresh Activation Status", attempt)) break
        }

        if (result != null) {
            VahanSessionKeepAliveState.recordForegroundActivity()
            VltdSimulatorState.updateFromActivationStatus(result, fallbackVehicle = targetVeh)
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
        } else {
            if (!lastTransientActivationError) {
                lastActivationPanelMissing = true
            }
            if (!keepRunning) {
                val errMsg = if (lastTransientActivationError) {
                    "Parivahan temporary server error while refreshing Activation Status. Please retry."
                } else {
                    "Activation Status panel did not render."
                }
                listener.onStatus(errMsg, BannerSeverity.WARNING, false)
            }
        }
        return result
    }

    private fun matchesVehicle(
        status: ActivationStatusResult,
        targetVeh: String,
        targetClean: String
    ): Boolean {
        val keyClean = status.vehicleKey.uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        val lblClean = status.vehicleLabel.uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        return status.vehicleKey.equals(targetVeh, ignoreCase = true) ||
            status.vehicleLabel.equals(targetVeh, ignoreCase = true) ||
            (targetClean.isNotEmpty() && (keyClean == targetClean || lblClean == targetClean))
    }

    private suspend fun selectPendingAndVehicle(
        targetVeh: String,
        allowReloadOnNotFound: Boolean,
        keepRunning: Boolean = false
    ): Boolean {
        suspend fun reloadAndRetry(reasonMsg: String): Boolean {
            listener.onStatus(reasonMsg, BannerSeverity.RUNNING, true)
            val nav = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_ACTIVATION_URL)
            if (nav is NavResult.Error) {
                if (NetworkResilience.isTransientErrorMessage(nav.reason)) {
                    lastTransientActivationError = true
                }
                if (!keepRunning || !lastTransientActivationError) {
                    listener.onStatus("Reload failed: ${nav.reason}", BannerSeverity.ERROR, false)
                }
                return false
            }
            val landed = (nav as NavResult.Loaded).url
            if (!UrlValidator.isTrustedVahanUrl(landed) || isVahanSessionExpiredUrl(landed)) {
                ensureVahanLoggedIn()
                return false
            }
            return selectPendingAndVehicle(targetVeh, allowReloadOnNotFound = false, keepRunning = keepRunning)
        }

        listener.onStatus("Selecting Pending vehicles...", BannerSeverity.RUNNING, true)
        var pendingTransientExhausted = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val statusRes = evalJs(
                vahanWebView,
                AutomationScripts.selectPendingStatusAndCheckReg1Js(forceReload = attempt > 0)
            )
            if (statusRes == "NO_REG") {
                if (allowReloadOnNotFound) {
                    return reloadAndRetry("Reloading VLTD Activation page...")
                }
                listener.onStatus("Status dropdown not found on VLTD Activation page.", BannerSeverity.ERROR, false)
                return false
            }
            if (statusRes == "TRIGGERED") {
                delay(180)
                if (!waitForVahanIdle(15_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return false
            }
            if (hasRecentTransientAjaxError(stepStartMs)) {
                if (recoverIfTransientAjaxError(stepStartMs, "Load Pending Vehicles", attempt)) {
                    continue
                }
                pendingTransientExhausted = true
            }
            break
        }
        if (pendingTransientExhausted) {
            lastTransientActivationError = true
            if (!keepRunning) {
                listener.onStatus(
                    "Parivahan temporary error while loading Pending vehicles. Please retry.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
            }
            return false
        }

        listener.onStatus("Selecting vehicle $targetVeh...", BannerSeverity.RUNNING, true)
        var selRaw = ""
        var selObj: JSONObject? = null
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            selRaw = evalJs(
                vahanWebView,
                AutomationScripts.selectVehicleInDropdownByPrefixJs(
                    "widget_reg1",
                    "reg1_input",
                    targetVeh,
                    forceTrigger = attempt > 0
                )
            )
            selObj = runCatching { JSONObject(selRaw) }.getOrNull()
            val status = selObj?.optNonNullString("status")
            if (status == "SELECTED") {
                delay(200)
                if (!waitForVahanIdle(12_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return false
                if (hasRecentTransientAjaxError(stepStartMs)) {
                    if (recoverIfTransientAjaxError(stepStartMs, "Select Vehicle $targetVeh", attempt)) {
                        continue
                    }
                    lastTransientActivationError = true
                    if (!keepRunning) {
                        listener.onStatus(
                            "Parivahan temporary error while selecting vehicle $targetVeh. Please retry.",
                            BannerSeverity.WARNING,
                            isRunning = false
                        )
                    }
                    return false
                }
                return true
            }
            if (status == "ALREADY_SELECTED") return true
            break
        }
        return when (selObj?.optNonNullString("status")) {
            "SELECTED", "ALREADY_SELECTED" -> true
            "EMPTY_LIST" -> {
                if (allowReloadOnNotFound) {
                    return reloadAndRetry("Refreshing Pending vehicle list for $targetVeh...")
                }
                listener.onStatus(
                    "Pending vehicle list is empty on VLTD Activation page.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                false
            }
            "VEHICLE_NOT_FOUND" -> {
                if (allowReloadOnNotFound) {
                    // Dropdown may be stale from an earlier visit; reload vltdactivation.xhtml once to refresh
                    return reloadAndRetry("Refreshing Pending vehicle list for $targetVeh...")
                }
                listener.onStatus(
                    "Vehicle $targetVeh not found in Pending list (${selObj.optInt("count")} pending).",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                false
            }
            else -> {
                listener.onStatus("Could not select vehicle $targetVeh ($selRaw).", BannerSeverity.ERROR, false)
                false
            }
        }
    }

    private suspend fun scrapeCurrentActivation(): ActivationStatusResult? {
        val raw = evalJs(vahanWebView, AutomationScripts.scrapeActivationStatusJs())
        return parseActivationJson(raw)
    }

    /**
     * Integrated VLTD Activation flow supporting:
     *  - Optional GPSBull OTA (E-SIM -> ACTV SMS) controlled by [enableGpsBullOta]
     *  - Automatic dual-port AIS-140 VLTD TCP packet simulation for whichever of the 5 device
     *    checks (Login, Health, PVT, EMR ON, EMR OFF) are still red, controlled by [autoSimulatePackets]
     *  - Live 7/7 monitoring & auto-filling final consent checkboxes + Customer Name/Mobile for OTP.
     *
     * Guaranteed to emit isRunning = false on every exit path and caps unbounded waits cleanly.
     */
    suspend fun runEsimAndOtaFlow(
        vehicleNo: String,
        overrideImei: String,
        overrideActvCode: String,
        customerName: String,
        customerMobile: String,
        autoPollForSevenGreen: Boolean,
        autoSimulatePackets: Boolean = prefs.autoSimulatePackets,
        enableGpsBullOta: Boolean = prefs.gpsBullOtaEnabled,
        activeProfile: VahanLoginProfile = prefs.activeVahanProfile,
        simulatorEndpoint: VltdTcpEndpoint = prefs.currentSimulatorEndpoint(),
        simulatorLat: Double = prefs.simLatitude,
        simulatorLon: Double = prefs.simLongitude
    ) {
        val pollMs = prefs.pollIntervalSeconds * 1000L
        val safeEndpoint = simulatorEndpoint.normalized()
        // Traxsmart uses manual ACTV command — never invoke GPSBull OTA portal for Traxsmart
        val effectiveGpsBullOta = enableGpsBullOta && activeProfile == VahanLoginProfile.BULL
        val isTraxsmartManualActv = activeProfile == VahanLoginProfile.TRAXSMART
        var manualActvEmittedCode = ""
        var finishedWithStatus = false

        suspend fun pollStatusWithTolerance(): ActivationStatusResult? {
            var misses = 0
            while (misses < 3) {
                currentCoroutineContext().ensureActive()
                val res = checkActivationStatus(vehicleNo, keepRunning = true)
                if (res != null) return res
                // Retry on transient panel render misses OR transient 502/503/504/network blips
                if (!lastActivationPanelMissing && !lastTransientActivationError) {
                    finishedWithStatus = true
                    return null
                }
                misses++
                if (misses < 3) {
                    listener.onStatus(
                        "Temporary Parivahan glitch — retrying status check ($misses/3)...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                    delay(2_500L)
                }
            }
            listener.onStatus(
                "Activation Status could not load after 3 retries (server busy). Please retry in Browser tab.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            finishedWithStatus = true
            return null
        }

        suspend fun simulateMissingPacketsOnce(
            currentStatus: ActivationStatusResult,
            cycleLabel: String
        ): Triple<Int, Int, String> {
            val missing = VltdPacketBuilder.missingPacketTypes(currentStatus)
            val alreadyGreen = VltdPacketBuilder.passedPacketTypes(currentStatus)
            if (missing.isEmpty()) return Triple(0, 0, "")

            // Avoid racing with continuous background simulator while AutomationEngine drives red-only pushes
            listener.onStopBackgroundSimulator()

            val effectiveImei = VltdPacketBuilder.normalizeImei(
                currentStatus.imei.ifBlank { overrideImei }
            )
            if (!VltdPacketBuilder.isValidImei(effectiveImei)) {
                return Triple(
                    0,
                    missing.size,
                    "Valid IMEI (10–15 digits) not found on portal — enter Target IMEI first."
                )
            }
            val effectiveVreg = currentStatus.vehicleKey
                .ifBlank { currentStatus.vehicleLabel }
                .ifBlank { vehicleNo }
                .trim()
                .uppercase(Locale.US)

            val cfg = VltdPacketConfig(
                imei = effectiveImei,
                vehicleReg = effectiveVreg,
                latitude = simulatorLat,
                longitude = simulatorLon,
                vendor = prefs.simVendor,
                firmware = prefs.simFirmware,
                mobile = VltdPacketBuilder.normalizeMobile(customerMobile)
            )
            val skippedNote = if (alreadyGreen.isNotEmpty()) {
                " | Skipped GREEN: ${alreadyGreen.joinToString(",") { it.code }}"
            } else {
                ""
            }
            safeEndpoint.portMismatchWarning()?.let { warn ->
                VltdSimulatorState.appendLog("WARNING: $warn")
            }
            VltdSimulatorState.appendLog(
                "Auto-Sim [$cycleLabel]: Pushing ONLY RED [${missing.joinToString(",") { it.code }}]$skippedNote for $effectiveVreg (IMEI=${UrlValidator.maskIdentifier(effectiveImei)}) -> ${safeEndpoint.summary()}"
            )

            val greenPrefix = if (alreadyGreen.isNotEmpty()) {
                "Skipped ${alreadyGreen.size} green • "
            } else {
                ""
            }
            listener.onStatus(
                "${greenPrefix}Pushing ${missing.size} RED [${missing.joinToString(",") { it.code }}] -> ${safeEndpoint.host}...",
                BannerSeverity.RUNNING,
                isRunning = true
            )
            val results = VltdTcpClient.sendSequence(
                endpoint = safeEndpoint,
                baseConfig = cfg,
                types = missing,
                stepDelayMs = SIM_STEP_DELAY_MS,
                seqNumProvider = VltdSimulatorState::nextSequenceNumber
            ) { idx, total, res ->
                VltdSimulatorState.recordPacketResult(res, keepCurrentStatus = true)
                listener.onStatus(
                    "${greenPrefix}RED ${res.packetType.label} ($idx/$total) -> :${res.port}",
                    BannerSeverity.RUNNING,
                    isRunning = true
                )
            }
            val sentOk = results.count { it.success }
            val firstErr = results.firstOrNull { !it.success }?.errorMessage.orEmpty()
            return Triple(sentOk, missing.size, firstErr)
        }

        try {
            // Step 1: Fetch live Activation Status from Vahan Parivahan portal
            var status = pollStatusWithTolerance() ?: return

            // Step 2 (Optional): E-SIM wait + Official GPSBull OTA ACTV SMS (Bull profile only)
            if (effectiveGpsBullOta) {
                val esimDeadline = System.currentTimeMillis() + MAX_ESIM_WAIT_MS
                var waitCycle = 0
                while (!status.esimPassed) {
                    currentCoroutineContext().ensureActive()
                    if (System.currentTimeMillis() >= esimDeadline) {
                        listener.onStatus(
                            "E-SIM Details still not GREEN after ${MAX_ESIM_WAIT_MS / 60_000} min. Retry later.",
                            BannerSeverity.WARNING,
                            isRunning = false
                        )
                        finishedWithStatus = true
                        return
                    }
                    waitCycle++
                    listener.onStatus(
                        "Waiting for E-SIM Details to turn GREEN (poll #$waitCycle, every ${prefs.pollIntervalSeconds}s)...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                    delay(pollMs)
                    status = pollStatusWithTolerance() ?: return
                }

                if (!status.actvSmsPassed) {
                    var actvWaitAttempt = 0
                    while (status.actvCode.ifBlank { overrideActvCode }.trim().length != 6 &&
                        !status.actvSmsPassed &&
                        actvWaitAttempt < 4
                    ) {
                        actvWaitAttempt++
                        listener.onStatus(
                            "E-SIM OK! Waiting for 6-digit ACTV code from Vahan ($actvWaitAttempt/4)...",
                            BannerSeverity.RUNNING,
                            isRunning = true
                        )
                        delay(minOf(pollMs, 3_000L))
                        status = pollStatusWithTolerance() ?: return
                    }

                    if (!status.actvSmsPassed) {
                        val imei = status.imei.ifBlank { overrideImei }.trim()
                        val actvCode = status.actvCode.ifBlank { overrideActvCode }.trim()

                        if (imei.length != 15) {
                            listener.onStatus(
                                "Valid 15-digit IMEI required for OTA (got: '$imei').",
                                BannerSeverity.ERROR,
                                isRunning = false
                            )
                            finishedWithStatus = true
                            return
                        }
                        if (actvCode.length != 6) {
                            listener.onStatus(
                                "6-digit ACTV code not found in Activation SMS message yet. Retry after refresh.",
                                BannerSeverity.WARNING,
                                isRunning = false
                            )
                            finishedWithStatus = true
                            return
                        }

                        val otaOk = sendOtaVltdActivation(
                            imei = imei,
                            actvCode = actvCode,
                            keepRunning = true,
                            vahanVehicleNoForCooldownCheck = vehicleNo
                        )
                        if (!otaOk) {
                            finishedWithStatus = true
                            return
                        }

                        // Switch back to Vahan and poll for Activation SMS Response to reflect
                        listener.onSwitchPortal(PortalTab.VAHAN)
                        val postOtaAttempts = if (autoPollForSevenGreen || autoSimulatePackets) 1 else 4
                        for (i in 1..postOtaAttempts) {
                            listener.onStatus(
                                "OTA OK! Refreshing Vahan Activation Status ($i/$postOtaAttempts)...",
                                BannerSeverity.RUNNING,
                                true
                            )
                            delay(if (i == 1) 3_000L else pollMs)
                            status = pollStatusWithTolerance() ?: return
                            if (status.actvSmsPassed) break
                        }
                    }
                }
            }

            // Step 3: Auto-simulate ONLY whichever of the 5 VLTD TCP packets (LGN/HEL/PVT/EMR/SEM) are still RED
            var consecutiveSimFailures = 0
            val initialSettleMs = 1_200L
            val loopSettleMs = minOf(maxOf(1_500L, pollMs), 3_000L)
            if (autoSimulatePackets && !VltdPacketBuilder.allFiveDevicePacketsPassed(status)) {
                val (sentOk, attempted, firstErr) = simulateMissingPacketsOnce(status, "Initial")
                if (attempted > 0 && sentOk == 0) {
                    listener.onStatus(
                        "VLTD TCP simulate failed (${safeEndpoint.host}:${safeEndpoint.primaryPort}/:${safeEndpoint.emergencyPort}): $firstErr",
                        BannerSeverity.ERROR,
                        isRunning = false
                    )
                    finishedWithStatus = true
                    return
                }
                if (sentOk > 0) {
                    listener.onStatus(
                        "Sent $sentOk/$attempted RED packets -> verifying updated portal checks...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                    delay(initialSettleMs)
                    status = pollStatusWithTolerance() ?: return
                }
            }

            // Step 4: Poll portal (and re-push ONLY any checks that are STILL RED) until green
            if (autoPollForSevenGreen && !status.allSevenPassed) {
                val sevenDeadline = System.currentTimeMillis() + MAX_SEVEN_GREEN_WAIT_MS
                var pollCount = 0
                var postFiveGreenRechecks = 0
                while (!status.allSevenPassed) {
                    currentCoroutineContext().ensureActive()
                    if (System.currentTimeMillis() >= sevenDeadline) {
                        listener.onStatus(
                            "Stopped monitoring after ${MAX_SEVEN_GREEN_WAIT_MS / 60_000} min (${status.passedCount}/7 green). Tap Check Status to resume.",
                            BannerSeverity.WARNING,
                            isRunning = false
                        )
                        finishedWithStatus = true
                        return
                    }

                    val fivePacketsGreen = VltdPacketBuilder.allFiveDevicePacketsPassed(status)

                    // Traxsmart manual ACTV mode: once all 5 device packets + E-SIM are green (6/7),
                    // emit & auto-copy `ACTV,<6-digits>,<target>` and keep waiting until user's manual ACTV turns 7/7!
                    if (isTraxsmartManualActv && fivePacketsGreen && status.esimPassed && !status.actvSmsPassed) {
                        val code6 = status.actvCode.ifBlank { overrideActvCode }.trim()
                        val fullCmd = status.actvCommand.ifBlank {
                            WhatsAppDetailsParser.buildManualActvCommand(
                                actvCode = code6,
                                fallbackTarget = prefs.manualActvTargetNumber
                            )
                        }
                        if (code6.length == 6 && fullCmd.isNotBlank() && code6 != manualActvEmittedCode) {
                            manualActvEmittedCode = code6
                            listener.onManualActvCommandReady(fullCmd, code6)
                        }
                        pollCount++
                        val cmdMsg = if (fullCmd.isNotBlank()) {
                            "Traxsmart 6/7 GREEN! Manual ACTV copied: $fullCmd — send manually, waiting for 7/7 (poll #$pollCount)..."
                        } else {
                            "Traxsmart 6/7 GREEN! Waiting for 6-digit ACTV code from Vahan (poll #$pollCount)..."
                        }
                        listener.onStatus(cmdMsg, BannerSeverity.RUNNING, isRunning = true)
                        delay(maxOf(pollMs, 3_000L))
                        status = pollStatusWithTolerance() ?: return
                        continue
                    }

                    if (!effectiveGpsBullOta && !isTraxsmartManualActv && autoSimulatePackets && fivePacketsGreen) {
                        // All 5 simulated packets are GREEN; allow up to 2 quick refreshes in case
                        // Vahan auto-completes E-SIM/ACTV SMS, then finish cleanly.
                        if (postFiveGreenRechecks >= 2) {
                            break
                        }
                        postFiveGreenRechecks++
                        listener.onStatus(
                            "All 5/5 VLTD packets GREEN (${status.passedCount}/7 total) — confirming final portal checks ($postFiveGreenRechecks/2)...",
                            BannerSeverity.RUNNING,
                            isRunning = true
                        )
                        delay(minOf(pollMs, 2_000L))
                        status = pollStatusWithTolerance() ?: return
                        continue
                    }

                    pollCount++
                    if (autoSimulatePackets && !fivePacketsGreen) {
                        val (sentOk, attempted, firstErr) = simulateMissingPacketsOnce(status, "Poll #$pollCount")
                        if (attempted > 0 && sentOk == 0) {
                            consecutiveSimFailures++
                            if (consecutiveSimFailures >= MAX_SIM_CONSECUTIVE_FAIL_CYCLES) {
                                listener.onStatus(
                                    "Stopped after $consecutiveSimFailures failed TCP simulation cycles (${safeEndpoint.host}:${safeEndpoint.primaryPort}/:${safeEndpoint.emergencyPort}): $firstErr",
                                    BannerSeverity.ERROR,
                                    isRunning = false
                                )
                                finishedWithStatus = true
                                return
                            }
                        } else if (sentOk > 0) {
                            consecutiveSimFailures = 0
                        }
                    }

                    val remainingRed = VltdPacketBuilder.missingPacketTypes(status)
                    val waitMsg = if (autoSimulatePackets && remainingRed.isNotEmpty()) {
                        "Pushed remaining RED [${remainingRed.joinToString(",") { it.label }}] (${status.passedCount}/7 green). Verifying (poll #$pollCount)..."
                    } else {
                        "Waiting for portal checks (${status.passedCount}/7 green, poll #$pollCount)..."
                    }
                    listener.onStatus(waitMsg, BannerSeverity.RUNNING, isRunning = true)
                    delay(loopSettleMs)
                    status = pollStatusWithTolerance() ?: return
                }
            }

            // Step 5: If all 7 checks are green, auto-fill checkboxes + Name & Mobile, pause for OTP
            if (status.allSevenPassed) {
                fillFinalActivationDetails(customerName, customerMobile)
            } else if (isTraxsmartManualActv && !status.actvSmsPassed) {
                val code6 = status.actvCode.ifBlank { overrideActvCode }.trim()
                val fullCmd = status.actvCommand.ifBlank {
                    WhatsAppDetailsParser.buildManualActvCommand(
                        actvCode = code6,
                        fallbackTarget = prefs.manualActvTargetNumber
                    )
                }
                if (code6.length == 6 && fullCmd.isNotBlank() && code6 != manualActvEmittedCode) {
                    manualActvEmittedCode = code6
                    listener.onManualActvCommandReady(fullCmd, code6)
                }
                val traxMsg = if (fullCmd.isNotBlank()) {
                    "Traxsmart (${status.passedCount}/7 green) — Manual ACTV command ready & copied: $fullCmd"
                } else {
                    "Traxsmart (${status.passedCount}/7 green) — Tap Check Status once E-SIM is green for 6-digit ACTV code."
                }
                listener.onStatus(traxMsg, BannerSeverity.SUCCESS, isRunning = false)
            } else if (autoSimulatePackets && VltdPacketBuilder.allFiveDevicePacketsPassed(status)) {
                listener.onStatus(
                    "All 5/5 simulated VLTD packets GREEN (${status.passedCount}/7 total)! Enable GPSBull OTA if E-SIM/ACTV SMS is needed.",
                    BannerSeverity.SUCCESS,
                    isRunning = false
                )
            } else {
                val note = when {
                    effectiveGpsBullOta && status.actvSmsPassed -> "ACTV SMS GREEN"
                    effectiveGpsBullOta -> "OTA OK (SMS may take 15-60s to reflect)"
                    autoSimulatePackets -> "VLTD packets pushed to ${safeEndpoint.host}:${safeEndpoint.primaryPort}/:${safeEndpoint.emergencyPort}"
                    else -> "Status checked"
                }
                listener.onStatus(
                    "$note! Current status: ${status.passedCount}/7 green.",
                    BannerSeverity.SUCCESS,
                    isRunning = false
                )
            }
            finishedWithStatus = true
        } catch (ce: CancellationException) {
            finishedWithStatus = true
            throw ce
        } finally {
            if (!finishedWithStatus) {
                listener.onStatus("Activation workflow stopped.", BannerSeverity.INFO, isRunning = false)
            }
        }
    }

    /**
     * One-tap helper for Activation tab: checks live Activation Status on Vahan Parivahan first,
     * SKIPS every already-GREEN check, sends ONLY the remaining RED VLTD packets to the configured
     * TCP endpoint, and then refreshes Activation Status on Vahan Parivahan.
     */
    suspend fun pushAllFivePacketsAndRefresh(
        vehicleNo: String,
        overrideImei: String,
        customerMobile: String,
        simulatorEndpoint: VltdTcpEndpoint = prefs.currentSimulatorEndpoint(),
        simulatorLat: Double = prefs.simLatitude,
        simulatorLon: Double = prefs.simLongitude
    ) {
        val safeEndpoint = simulatorEndpoint.normalized()
        val cleanVeh = vehicleNo.trim().uppercase(Locale.US)
        var effectiveImei = overrideImei.trim()
        var effectiveVreg = cleanVeh
        var packetsToPush: List<VltdPacketType> = VltdPacketType.FULL_SEQUENCE
        var skippedGreen: List<VltdPacketType> = emptyList()

        if (cleanVeh.isNotBlank()) {
            listener.onStatus(
                "Checking live portal status for $cleanVeh before pushing packets...",
                BannerSeverity.RUNNING,
                isRunning = true
            )
            val liveStatus = checkActivationStatus(cleanVeh, keepRunning = true)
            if (liveStatus != null) {
                if (liveStatus.imei.isNotBlank()) {
                    effectiveImei = liveStatus.imei.trim()
                }
                effectiveVreg = liveStatus.vehicleKey
                    .ifBlank { liveStatus.vehicleLabel }
                    .ifBlank { cleanVeh }
                    .trim()
                    .uppercase(Locale.US)
                packetsToPush = VltdPacketBuilder.missingPacketTypes(liveStatus)
                skippedGreen = VltdPacketBuilder.passedPacketTypes(liveStatus)

                if (packetsToPush.isEmpty()) {
                    val msg = if (liveStatus.allSevenPassed) {
                        "All 7/7 checks already GREEN! Tap 7/7 → OTP to finish."
                    } else {
                        "All 5/5 VLTD packet checks already GREEN (${liveStatus.passedCount}/7 total) — no packets needed."
                    }
                    listener.onStatus(msg, BannerSeverity.SUCCESS, isRunning = false)
                    return
                }
            } else {
                // checkActivationStatus already emitted error/session-expired status when fatal
                if (!lastActivationPanelMissing && !lastTransientActivationError) {
                    return
                }
                val (cachedPending, cachedSkipped) = VltdSimulatorState.pendingAndSkippedFor(cleanVeh, effectiveImei)
                packetsToPush = cachedPending
                skippedGreen = cachedSkipped
            }
        } else {
            val (cachedPending, cachedSkipped) = VltdSimulatorState.pendingAndSkippedFor(cleanVeh, effectiveImei)
            packetsToPush = cachedPending
            skippedGreen = cachedSkipped
            if (packetsToPush.isEmpty()) {
                listener.onStatus(
                    "All 5/5 VLTD packet checks already GREEN — no packets needed.",
                    BannerSeverity.SUCCESS,
                    isRunning = false
                )
                return
            }
        }

        val normalizedImei = VltdPacketBuilder.normalizeImei(effectiveImei)
        if (!VltdPacketBuilder.isValidImei(normalizedImei)) {
            listener.onStatus(
                "Enter a valid Target IMEI (10–15 digits) or tap Check Status first to fetch IMEI from portal.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return
        }

        // Stop continuous background simulator to avoid duplicate concurrent pushes
        listener.onStopBackgroundSimulator()

        val cfg = VltdPacketConfig(
            imei = normalizedImei,
            vehicleReg = effectiveVreg.ifBlank { VltdPacketConfig.DEFAULT_VEHICLE_REG },
            latitude = simulatorLat,
            longitude = simulatorLon,
            vendor = prefs.simVendor,
            firmware = prefs.simFirmware,
            mobile = VltdPacketBuilder.normalizeMobile(customerMobile)
        )
        val skippedNote = if (skippedGreen.isNotEmpty()) {
            " | Skipped GREEN: ${skippedGreen.joinToString(",") { it.code }}"
        } else {
            ""
        }
        safeEndpoint.portMismatchWarning()?.let { warn ->
            VltdSimulatorState.appendLog("WARNING: $warn")
        }
        VltdSimulatorState.appendLog(
            "Smart Push for ${cfg.vehicleReg} (IMEI=${UrlValidator.maskIdentifier(normalizedImei)}): Pushing RED [${
                packetsToPush.joinToString(",") { it.code }
            }]$skippedNote -> ${safeEndpoint.summary()}"
        )

        val skipPrefix = if (skippedGreen.isNotEmpty()) "Skipped ${skippedGreen.size} green • " else ""
        listener.onStatus(
            "${skipPrefix}Pushing ${packetsToPush.size} RED [${packetsToPush.joinToString(",") { it.code }}] -> ${safeEndpoint.host}...",
            BannerSeverity.RUNNING,
            isRunning = true
        )
        val results = VltdTcpClient.sendSequence(
            endpoint = safeEndpoint,
            baseConfig = cfg,
            types = packetsToPush,
            stepDelayMs = SIM_STEP_DELAY_MS,
            seqNumProvider = VltdSimulatorState::nextSequenceNumber
        ) { idx, total, res ->
            VltdSimulatorState.recordPacketResult(res, keepCurrentStatus = true)
            listener.onStatus(
                "${skipPrefix}RED ${res.packetType.label} ($idx/$total) -> :${res.port}",
                BannerSeverity.RUNNING,
                isRunning = true
            )
        }
        val sentOk = results.count { it.success }
        val firstErr = results.firstOrNull { !it.success }?.errorMessage.orEmpty()

        if (sentOk == 0) {
            listener.onStatus(
                "All ${packetsToPush.size} RED packets failed (${safeEndpoint.host}:${safeEndpoint.primaryPort}/:${safeEndpoint.emergencyPort}): $firstErr",
                BannerSeverity.ERROR,
                isRunning = false
            )
            return
        }

        if (cleanVeh.isNotBlank()) {
            listener.onStatus(
                "Sent $sentOk/${packetsToPush.size} RED packets (skipped ${skippedGreen.size} green)! Refreshing portal...",
                BannerSeverity.RUNNING,
                isRunning = true
            )
            delay(1_200L)
            checkActivationStatus(cleanVeh, keepRunning = false)
        } else {
            listener.onStatus(
                "Sent $sentOk/${packetsToPush.size} RED packets to ${safeEndpoint.host}:${safeEndpoint.primaryPort}/:${safeEndpoint.emergencyPort}.",
                BannerSeverity.SUCCESS,
                isRunning = false
            )
        }
    }

    /**
     * Verifies on GPSBull Remote Access (/ota/remote) that the target IMEI device is ONLINE
     * and Live Console reports OK/live. If the device is not online yet, displays a live
     * waiting message in the bottom status strip and automatically retries Disconnect -> Connect
     * until online (or user stops / timeout).
     */
    private suspend fun waitForDeviceOnlineInRemoteAccess(
        cleanImei: String,
        phaseLabel: String,
        maxWaitMs: Long = MAX_REMOTE_ONLINE_WAIT_MS
    ): Boolean {
        listener.onSwitchPortal(PortalTab.GPSBULL)
        val masked = UrlValidator.maskIdentifier(cleanImei)
        val remoteTargetUrl = "${VahanConstants.GPSBULL_OTA_REMOTE_URL}?imei=$cleanImei"

        listener.onStatus(
            "OTA ($phaseLabel): Opening Remote Access for $masked...",
            BannerSeverity.RUNNING,
            isRunning = true
        )
        val nav = navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, remoteTargetUrl)
        if (nav is NavResult.Error) {
            listener.onStatus("Failed to load GPSBull Remote Access: ${nav.reason}", BannerSeverity.ERROR, false)
            return false
        }

        var st = waitForGpsBullRemoteReady(8_000L)
        var hasRemotePanel = st?.optBoolean("hasRemotePanel") == true
        var hasLoginForm = st?.optBoolean("hasLoginForm") == true
        val jwtExpired = st?.optBoolean("jwtExpired") == true

        if (jwtExpired && UrlValidator.isTrustedGpsBullLoginOrigin(st?.optNonNullString("url"))) {
            listener.onStatus("GPSBull session expired — refreshing login...", BannerSeverity.RUNNING, true)
            evalJs(gpsBullWebView, AutomationScripts.gpsBullClearExpiredJwtJs())
            val retryNav = navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, remoteTargetUrl)
            if (retryNav is NavResult.Error) {
                listener.onStatus("Failed to refresh GPSBull login: ${retryNav.reason}", BannerSeverity.ERROR, false)
                return false
            }
            st = waitForGpsBullRemoteReady(8_000L)
            hasRemotePanel = st?.optBoolean("hasRemotePanel") == true
            hasLoginForm = st?.optBoolean("hasLoginForm") == true
        }

        if (!hasRemotePanel && hasLoginForm) {
            val loginOk = performGpsBullAutoLogin(targetUrl = remoteTargetUrl, expectRemotePanel = true)
            if (!loginOk) return false
            hasRemotePanel = true
        }

        if (!hasRemotePanel) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "GPSBull Remote Access panel did not load. Please check login/network in Browser tab.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        evalJs(gpsBullWebView, AutomationScripts.installGpsBullBackgroundRafFixJs())

        val overallStartMs = System.currentTimeMillis()
        val overallDeadline = overallStartMs + maxWaitMs
        var probeCycle = 0

        try {
            while (System.currentTimeMillis() < overallDeadline) {
                currentCoroutineContext().ensureActive()
                probeCycle++
                val waitPrefix = if (probeCycle == 1) {
                    "OTA ($phaseLabel): Waiting for device $masked to come online in Remote Access / Live Console..."
                } else {
                    "OTA ($phaseLabel): Device $masked offline — waiting & retrying Remote Access (cycle #$probeCycle)..."
                }
                listener.onStatus(waitPrefix, BannerSeverity.RUNNING, isRunning = true)

                // Fill IMEI & click Connect (with short settle for React state / search result row)
                var connectedStart = false
                val connectDeadline = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < connectDeadline) {
                    currentCoroutineContext().ensureActive()
                    val connRes = evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteFillImeiAndConnectJs(cleanImei))
                    when (connRes) {
                        "CLICKED_CONNECT", "ALREADY_CONNECTED" -> {
                            connectedStart = true
                            break
                        }
                        "DISCONNECTED_OTHER" -> delay(450)
                        "SELECTED_DEVICE", "CONNECT_DISABLED", "NO_CONNECT_BTN", "NO_IMEI_INPUT" -> delay(300)
                        else -> delay(300)
                    }
                }
                if (!connectedStart) {
                    listener.onStatus(
                        "OTA ($phaseLabel): Remote Access Connect button not ready for $masked — retrying...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                    delay(1_500L)
                    continue
                }

                // Poll SignalR live probe & Live Console (GPSBull sends up to 6x GETLIVE every 5s = ~35s)
                val probeStartMs = System.currentTimeMillis()
                val probeDeadline = minOf(overallDeadline, probeStartMs + 42_000L)
                while (System.currentTimeMillis() < probeDeadline) {
                    currentCoroutineContext().ensureActive()
                    delay(1_500L)
                    val readRaw = evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteReadStatusJs(cleanImei))
                    val readObj = runCatching { JSONObject(readRaw) }.getOrNull() ?: continue

                    if (readObj.optBoolean("hasLoginForm") || readObj.optBoolean("jwtExpired")) {
                        if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
                        listener.onStatus(
                            "GPSBull session expired during Remote Access check! Please sign in and retry.",
                            BannerSeverity.WARNING,
                            isRunning = false
                        )
                        return false
                    }

                    if (readObj.optBoolean("isNotAllowed")) {
                        val detail = readObj.optNonNullString("statusDetail")
                            .ifBlank { readObj.optNonNullString("errorAlert") }
                            .ifBlank { "Device is not allocated to this GPSBull account." }
                        listener.onStatus("GPSBull Remote Access denied: $detail", BannerSeverity.ERROR, false)
                        return false
                    }

                    if (readObj.optBoolean("onlineAndOk")) {
                        listener.onStatus(
                            "OTA ($phaseLabel): Device $masked ONLINE & Live Console OK!",
                            BannerSeverity.RUNNING,
                            isRunning = true
                        )
                        evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteDisconnectJs())
                        delay(350)
                        return true
                    }

                    val isOfflineErr = readObj.optBoolean("isOfflineError")
                    val isProbing = readObj.optBoolean("isProbing")
                    val hasDisconnect = readObj.optBoolean("hasDisconnectBtn")
                    val probeElapsedSec = ((System.currentTimeMillis() - probeStartMs) / 1_000L).coerceAtLeast(1L)
                    val totalElapsedSec = ((System.currentTimeMillis() - overallStartMs) / 1_000L).coerceAtLeast(1L)

                    if (isOfflineErr || (!isProbing && !hasDisconnect && probeElapsedSec >= 6L)) {
                        listener.onStatus(
                            "OTA ($phaseLabel): Device $masked not online yet (${totalElapsedSec}s) — waiting & retrying Remote Access...",
                            BannerSeverity.RUNNING,
                            isRunning = true
                        )
                        evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteDisconnectJs())
                        delay(2_500L)
                        break
                    }

                    listener.onStatus(
                        "OTA ($phaseLabel): Waiting for device $masked to come online in Live Console (${totalElapsedSec}s, cycle #$probeCycle)...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                }

                // If probe timed out cleanly before overall deadline, reset SignalR session and retry
                if (System.currentTimeMillis() < overallDeadline) {
                    evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteDisconnectJs())
                    delay(1_000L)
                }
            }

            evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteDisconnectJs())
            listener.onStatus(
                "OTA ($phaseLabel): Device $masked did not come online in Remote Access after ${maxWaitMs / 60_000} min. Check device power/SIM and retry.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                evalJs(gpsBullWebView, AutomationScripts.gpsBullRemoteDisconnectJs(), timeoutMs = 2_000L)
            }
            throw ce
        }
    }

    /**
     * Sends official VLTD Activation OTA command via https://iotportal.gpsbull.com:8443/ota:
     * 1) Pre-ACTV: verifies device is ONLINE & Live Console OK in Remote Access (/ota/remote)
     * 2) Sends VLTD Activation ACTV command on /ota/send
     * 3) Post-ACTV: verifies device comes ONLINE & Live Console OK in Remote Access (/ota/remote)
     * 4) Confirms NEW ACTV row completed with OK in Recent Commands (/ota/send)
     */
    suspend fun sendOtaVltdActivation(
        imei: String,
        actvCode: String,
        keepRunning: Boolean = false,
        vahanVehicleNoForCooldownCheck: String = ""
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

        // Step 0 (Pre-ACTV): Verify device is ONLINE & Live Console shows OK in Remote Access before sending ACTV
        val preOnlineOk = waitForDeviceOnlineInRemoteAccess(
            cleanImei = cleanImei,
            phaseLabel = "Pre-ACTV"
        )
        if (!preOnlineOk) return false

        listener.onSwitchPortal(PortalTab.GPSBULL)
        val otaState = prefs.otaState // Default: "Gujrat"
        val altOtaState = when {
            otaState.equals("Gujrat", ignoreCase = true) -> "Gujarat"
            otaState.equals("Gujarat", ignoreCase = true) -> "Gujrat"
            else -> ""
        }

        val curUrl = currentUrl(gpsBullWebView)
        if (!UrlValidator.isTrustedGpsBullLoginOrigin(curUrl) ||
            !curUrl.contains("/ota/send", ignoreCase = true)
        ) {
            listener.onStatus("Opening GPSBull OTA Send Command...", BannerSeverity.RUNNING, true)
            val nav = navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, VahanConstants.GPSBULL_OTA_SEND_URL)
            if (nav is NavResult.Error) {
                listener.onStatus("Failed to load GPSBull OTA: ${nav.reason}", BannerSeverity.ERROR, false)
                return false
            }
        }

        var st = waitForGpsBullReady(8_000L)
        var hasSendPanel = st?.optBoolean("hasSendPanel") == true
        var hasLoginForm = st?.optBoolean("hasLoginForm") == true
        val jwtExpired = st?.optBoolean("jwtExpired") == true

        // If JWT expired mid-session while /ota/send was still mounted, clear & reload to trigger login cleanly
        if (jwtExpired && UrlValidator.isTrustedGpsBullLoginOrigin(st?.optNonNullString("url"))) {
            listener.onStatus("GPSBull session expired — refreshing login...", BannerSeverity.RUNNING, true)
            evalJs(gpsBullWebView, AutomationScripts.gpsBullClearExpiredJwtJs())
            val nav = navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, VahanConstants.GPSBULL_OTA_SEND_URL)
            if (nav is NavResult.Error) {
                listener.onStatus("Failed to refresh GPSBull login: ${nav.reason}", BannerSeverity.ERROR, false)
                return false
            }
            st = waitForGpsBullReady(8_000L)
            hasSendPanel = st?.optBoolean("hasSendPanel") == true
            hasLoginForm = st?.optBoolean("hasLoginForm") == true
        }

        if (!hasSendPanel && hasLoginForm) {
            val loginOk = performGpsBullAutoLogin()
            if (!loginOk) return false
            hasSendPanel = true
        }

        if (!hasSendPanel) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "GPSBull Send Command panel did not load. Please check login/network in Browser tab.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        // Ensure Mantine v7 transitions mount modals/drawers/listboxes even while Browser tab is INVISIBLE
        evalJs(gpsBullWebView, AutomationScripts.installGpsBullBackgroundRafFixJs())

        // Refresh state after potential login & snapshot Recent Commands BEFORE sending (mobile switches tab briefly)
        st = waitForGpsBullReady(4_000L) ?: st
        val isMobileSegmented = st?.optBoolean("isMobileSegmented") == true
        var preSnapshotJson = "{}"
        if (isMobileSegmented) {
            evalJs(gpsBullWebView, AutomationScripts.gpsBullSelectTabJs("recent"))
            val snapDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < snapDeadline) {
                currentCoroutineContext().ensureActive()
                delay(350)
                val snapRaw = evalJs(
                    gpsBullWebView,
                    AutomationScripts.gpsBullSnapshotRecentCommandsJs(cleanImei, cleanCode)
                ).ifBlank { "{}" }
                preSnapshotJson = snapRaw
                val snapObj = runCatching { JSONObject(snapRaw) }.getOrNull()
                if (snapObj?.optBoolean("loaded") == true) break
            }
            evalJs(gpsBullWebView, AutomationScripts.gpsBullSelectTabJs("send"))
            delay(400)
        }

        // Step 1: Fill IMEI & open Command Set (polls up to 8s for async command-set load & mobile button render)
        listener.onStatus("OTA 2/5 Setting IMEI & VLTD Activation...", BannerSeverity.RUNNING, true)
        var step1 = "NO_CMD_SET"
        val cmdDeadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < cmdDeadline) {
            currentCoroutineContext().ensureActive()
            step1 = evalJs(gpsBullWebView, AutomationScripts.gpsBullFillImeiAndOpenCommandSetJs(cleanImei))
            if (step1 == "OPENED_CMD_SET" || step1 == "ALREADY_VLTD_ACTIVATION") break
            if (step1 == "NO_IMEI_BOX" && isMobileSegmented) {
                evalJs(gpsBullWebView, AutomationScripts.gpsBullSelectTabJs("send"))
            }
            delay(350)
        }
        if (step1 != "OPENED_CMD_SET" && step1 != "ALREADY_VLTD_ACTIVATION") {
            listener.onStatus("GPSBull Send Command panel not ready ($step1).", BannerSeverity.ERROR, false)
            return false
        }
        if (step1 == "OPENED_CMD_SET") {
            delay(300) // Settle cleanly for mobile modal mount & 450ms Td click-guard
            var pickCmd = waitAndClickGpsBullOption(
                optionValue = VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_VALUE,
                optionText = VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_LABEL,
                dialogHint = "command set"
            )
            if (pickCmd == "NO_VISIBLE_LISTBOX") {
                // Re-ensure rAF shim & click Command Set once more if the first click raced with mount/focus
                evalJs(gpsBullWebView, AutomationScripts.installGpsBullBackgroundRafFixJs())
                val retryOpen = evalJs(gpsBullWebView, AutomationScripts.gpsBullFillImeiAndOpenCommandSetJs(cleanImei))
                if (retryOpen == "ALREADY_VLTD_ACTIVATION") {
                    pickCmd = "ALREADY_SELECTED"
                } else if (retryOpen == "OPENED_CMD_SET") {
                    delay(300)
                    pickCmd = waitAndClickGpsBullOption(
                        optionValue = VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_VALUE,
                        optionText = VahanConstants.GPSBULL_CMD_SET_VLTD_ACTIVATION_LABEL,
                        dialogHint = "command set"
                    )
                }
            }
            if (pickCmd != "SELECTED" && pickCmd != "ALREADY_SELECTED") {
                listener.onStatus("Could not select 'VLTD Activation' in Command Set ($pickCmd).", BannerSeverity.ERROR, false)
                return false
            }
        }

        // Step 2: Wait for State control & select State = Gujrat (with Gujarat tolerance)
        listener.onStatus("OTA 3/5 Selecting State: $otaState & ACTV code...", BannerSeverity.RUNNING, true)
        var openState = "NO_STATE_INPUT"
        val stateDeadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < stateDeadline) {
            currentCoroutineContext().ensureActive()
            openState = evalJs(gpsBullWebView, AutomationScripts.gpsBullOpenStateSelectJs(otaState, altOtaState))
            if (openState != "NO_STATE_INPUT") break
            delay(250)
        }
        if (openState == "NO_STATE_INPUT") {
            listener.onStatus("GPSBull State dropdown did not appear.", BannerSeverity.ERROR, false)
            return false
        }
        if (openState == "OPENED_STATE") {
            delay(300)
            var pickState = waitAndClickGpsBullOption(
                optionValue = otaState,
                optionText = otaState,
                altText = altOtaState,
                dialogHint = "state"
            )
            if (pickState == "NO_VISIBLE_LISTBOX") {
                evalJs(gpsBullWebView, AutomationScripts.installGpsBullBackgroundRafFixJs())
                val retryState = evalJs(gpsBullWebView, AutomationScripts.gpsBullOpenStateSelectJs(otaState, altOtaState))
                if (retryState == "ALREADY_SELECTED") {
                    pickState = "ALREADY_SELECTED"
                } else if (retryState == "OPENED_STATE") {
                    delay(300)
                    pickState = waitAndClickGpsBullOption(
                        optionValue = otaState,
                        optionText = otaState,
                        altText = altOtaState,
                        dialogHint = "state"
                    )
                }
            }
            if (pickState != "SELECTED" && pickState != "ALREADY_SELECTED") {
                listener.onStatus("Could not select state '$otaState' in GPSBull ($pickState).", BannerSeverity.ERROR, false)
                return false
            }
        }

        // Step 3: Fill 6-digit Unique Code & poll React 18 committed state for Send to 1 device enabled
        var codeFillRes = "NO_CODE_INPUT"
        val codeDeadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < codeDeadline) {
            currentCoroutineContext().ensureActive()
            codeFillRes = evalJs(gpsBullWebView, AutomationScripts.gpsBullFillUniqueCodeJs(cleanCode))
            if (codeFillRes == "FILLED") break
            delay(200)
        }
        if (codeFillRes != "FILLED") {
            listener.onStatus("6-digit Unique Code input not found on GPSBull.", BannerSeverity.ERROR, false)
            return false
        }

        var verifyObj: JSONObject? = null
        val readyDeadline = System.currentTimeMillis() + 3_500L
        while (System.currentTimeMillis() < readyDeadline) {
            currentCoroutineContext().ensureActive()
            delay(150)
            val verifyRaw = evalJs(gpsBullWebView, AutomationScripts.gpsBullVerifySendReadyJs(cleanCode))
            verifyObj = runCatching { JSONObject(verifyRaw) }.getOrNull()
            if (verifyObj?.optBoolean("ready") == true) break
        }
        if (verifyObj?.optBoolean("ready") != true) {
            listener.onStatus(
                "Send to 1 device button not ready (check IMEI/State/Code). Detail: ${verifyObj?.toString().orEmpty()}",
                BannerSeverity.ERROR,
                isRunning = false
            )
            return false
        }

        // Snapshot existing desktop Recent Commands rows right before Send
        if (!isMobileSegmented) {
            preSnapshotJson = evalJs(
                gpsBullWebView,
                AutomationScripts.gpsBullSnapshotRecentCommandsJs(cleanImei, cleanCode)
            ).ifBlank { "{}" }
        }

        val sendRes = evalJs(gpsBullWebView, AutomationScripts.gpsBullClickSendToDeviceJs())
        if (sendRes != "CLICKED") {
            listener.onStatus("Could not click Send to Device ($sendRes).", BannerSeverity.ERROR, false)
            return false
        }

        // Wait briefly & inspect immediate GPSBull toast (e.g., cooldown "An activation command was sent to this device at...")
        delay(1_800L)
        var postClickRaw = evalJs(gpsBullWebView, AutomationScripts.checkGpsBullStateJs())
        var postClickObj = runCatching { JSONObject(postClickRaw) }.getOrNull()
        var immediateErr = postClickObj?.optNonNullString("errorAlert").orEmpty()

        if (immediateErr.isNotBlank() && isGpsBullActvCooldownMessage(immediateErr)) {
            // Cooldown active: periodically check if earlier ACTV already turned Vahan ACTV SMS GREEN, else retry Send cleanly
            var cooldownCycle = 0
            while (cooldownCycle < MAX_COOLDOWN_RETRY_CYCLES) {
                currentCoroutineContext().ensureActive()
                cooldownCycle++
                if (vahanVehicleNoForCooldownCheck.isNotBlank()) {
                    listener.onStatus(
                        "GPSBull cooldown ($cooldownCycle/$MAX_COOLDOWN_RETRY_CYCLES) — checking if earlier ACTV already passed on Vahan...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                    val vahanCheck = checkActivationStatus(vahanVehicleNoForCooldownCheck, keepRunning = true)
                    if (vahanCheck?.actvSmsPassed == true) {
                        listener.onStatus(
                            "Earlier ACTV command already turned ACTV SMS GREEN on Vahan!",
                            BannerSeverity.RUNNING,
                            isRunning = true
                        )
                        return true
                    }
                    listener.onSwitchPortal(PortalTab.GPSBULL)
                }

                val waitSec = 30
                for (rem in waitSec downTo 1 step 5) {
                    currentCoroutineContext().ensureActive()
                    listener.onStatus(
                        "GPSBull cooldown: ACTV was recently sent — waiting ${rem}s before retry ($cooldownCycle/$MAX_COOLDOWN_RETRY_CYCLES)...",
                        BannerSeverity.RUNNING,
                        isRunning = true
                    )
                    delay(minOf(5, rem) * 1_000L)
                }

                // Re-attempt clicking Send to 1 device on /ota/send (reload cleanly if needed)
                val retrySend = evalJs(gpsBullWebView, AutomationScripts.gpsBullClickSendToDeviceJs())
                if (retrySend != "CLICKED") {
                    listener.onStatus(
                        "GPSBull cooldown elapsed — please retry OTA if command did not send ($retrySend).",
                        BannerSeverity.WARNING,
                        isRunning = false
                    )
                    return false
                }
                delay(1_800L)
                postClickRaw = evalJs(gpsBullWebView, AutomationScripts.checkGpsBullStateJs())
                postClickObj = runCatching { JSONObject(postClickRaw) }.getOrNull()
                immediateErr = postClickObj?.optNonNullString("errorAlert").orEmpty()
                if (immediateErr.isBlank()) break
                if (!isGpsBullActvCooldownMessage(immediateErr)) {
                    listener.onStatus("GPSBull reported error: $immediateErr", BannerSeverity.ERROR, false)
                    return false
                }
            }
            if (immediateErr.isNotBlank()) {
                listener.onStatus(
                    "GPSBull cooldown still active: $immediateErr",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return false
            }
        } else if (immediateErr.isNotBlank()) {
            listener.onStatus("GPSBull reported error: $immediateErr", BannerSeverity.ERROR, false)
            return false
        }

        listener.onStatus("OTA 3/5 ACTV command sent! Checking Post-ACTV device online status...", BannerSeverity.RUNNING, true)

        // Step 4 (Post-ACTV): Verify device comes ONLINE & Live Console shows OK in Remote Access after sending ACTV
        val postOnlineOk = waitForDeviceOnlineInRemoteAccess(
            cleanImei = cleanImei,
            phaseLabel = "Post-ACTV"
        )
        if (!postOnlineOk) return false

        // Step 5: Return to /ota/send and confirm NEW ACTV row completed with OK in Recent Commands
        listener.onStatus("OTA 5/5 Verifying ACTV command OK in Recent Commands...", BannerSeverity.RUNNING, true)
        val backNav = navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, VahanConstants.GPSBULL_OTA_SEND_URL)
        if (backNav is NavResult.Error) {
            listener.onStatus("Failed to reopen GPSBull Recent Commands: ${backNav.reason}", BannerSeverity.ERROR, false)
            return false
        }
        val postSendState = waitForGpsBullReady(8_000L)
        evalJs(gpsBullWebView, AutomationScripts.installGpsBullBackgroundRafFixJs())
        val postMobileSegmented = postSendState?.optBoolean("isMobileSegmented") == true
        if (postMobileSegmented) {
            evalJs(gpsBullWebView, AutomationScripts.gpsBullSelectTabJs("recent"))
            delay(500)
        }

        val pollMs = prefs.pollIntervalSeconds.coerceAtLeast(3) * 1000L
        val deadline = System.currentTimeMillis() + 60_000L
        var attempt = 0
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            attempt++
            listener.onStatus(
                "OTA 5/5 Confirming ACTV ACK 'OK' in Recent Commands (check #$attempt)...",
                BannerSeverity.RUNNING,
                isRunning = true
            )
            delay(if (attempt == 1) 1_000L else pollMs)

            // Detect mid-session JWT expiry / login redirect / Mantine error alert early
            val stateRaw = evalJs(gpsBullWebView, AutomationScripts.checkGpsBullStateJs())
            val stateObj = runCatching { JSONObject(stateRaw) }.getOrNull()
            if (stateObj?.optBoolean("hasLoginForm") == true || stateObj?.optBoolean("jwtExpired") == true) {
                if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
                listener.onStatus(
                    "GPSBull session expired during OTA! Please sign in again and retry.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return false
            }
            val alertMsg = stateObj?.optNonNullString("errorAlert").orEmpty()
            if (alertMsg.isNotBlank() && attempt <= 2 && !isGpsBullActvCooldownMessage(alertMsg)) {
                listener.onStatus("GPSBull reported error: $alertMsg", BannerSeverity.ERROR, false)
                return false
            }

            if (postMobileSegmented) {
                evalJs(gpsBullWebView, AutomationScripts.gpsBullSelectTabJs("recent"))
            }
            evalJs(gpsBullWebView, AutomationScripts.gpsBullClickRefreshRecentJs())
            delay(1_000L)

            val recentRaw = evalJs(
                gpsBullWebView,
                AutomationScripts.gpsBullReadNewRecentCommandStatusJs(cleanImei, cleanCode, preSnapshotJson)
            )
            val recent = runCatching { JSONObject(recentRaw) }.getOrNull()
            if (recent?.optBoolean("foundNew") == true) {
                val stText = recent.optNonNullString("status")
                val ack = recent.optNonNullString("ackText")
                if (recent.optBoolean("isOk")) {
                    if (!keepRunning) {
                        listener.onStatus(
                            "GPSBull OTA completed with OK! Device verified online in Remote Access & Live Console.",
                            BannerSeverity.SUCCESS,
                            isRunning = false
                        )
                    }
                    return true
                }
                if (recent.optBoolean("isFailed")) {
                    listener.onStatus(
                        "GPSBull OTA command failed: status=$stText, ack=$ack",
                        BannerSeverity.ERROR,
                        isRunning = false
                    )
                    return false
                }
            }
        }

        listener.onStatus(
            "Device came online in Remote Access, still waiting for ACTV OK row after 60s. Check Recent Commands.",
            BannerSeverity.WARNING,
            isRunning = false
        )
        return false
    }

    private suspend fun waitForGpsBullRemoteReady(maxWaitMs: Long): JSONObject? {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var last: JSONObject? = null
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val raw = evalJs(gpsBullWebView, AutomationScripts.checkGpsBullRemoteStateJs())
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            last = obj
            if (obj?.optBoolean("hasRemotePanel") == true || obj?.optBoolean("hasLoginForm") == true) {
                return obj
            }
            delay(350)
        }
        return last
    }

    private suspend fun waitForGpsBullReady(maxWaitMs: Long): JSONObject? {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var last: JSONObject? = null
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val raw = evalJs(gpsBullWebView, AutomationScripts.checkGpsBullStateJs())
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            last = obj
            if (obj?.optBoolean("hasSendPanel") == true || obj?.optBoolean("hasLoginForm") == true) {
                return obj
            }
            delay(350)
        }
        return last
    }

    private suspend fun performGpsBullAutoLogin(
        targetUrl: String = VahanConstants.GPSBULL_OTA_SEND_URL,
        expectRemotePanel: Boolean = false
    ): Boolean {
        val pageUrl = currentUrl(gpsBullWebView)
        if (!UrlValidator.isTrustedGpsBullLoginOrigin(pageUrl)) {
            listener.onStatus(
                "Refusing GPSBull auto-login on untrusted origin.",
                BannerSeverity.ERROR,
                isRunning = false
            )
            return false
        }

        val savedUser = prefs.gpsBullUsername
        val savedPass = prefs.gpsBullPassword
        if (savedUser.isBlank() || savedPass.isBlank()) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "Please login to GPSBull OTA once (or save credentials in Settings), then tap Send OTA.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        listener.onStatus("Signing in to GPSBull OTA using saved Settings...", BannerSeverity.RUNNING, true)
        val loginRes = evalJs(gpsBullWebView, AutomationScripts.gpsBullAutoLoginJs(savedUser, savedPass))
        if (loginRes != "SUBMITTED") {
            listener.onStatus(
                "Could not submit GPSBull login form ($loginRes). Please log in manually.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            return false
        }

        // Poll up to 10s for SPA login completion (JWT saved or target panel mounted or error alert)
        val loginDeadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < loginDeadline) {
            currentCoroutineContext().ensureActive()
            delay(400)
            val checkScript = if (expectRemotePanel) {
                AutomationScripts.checkGpsBullRemoteStateJs()
            } else {
                AutomationScripts.checkGpsBullStateJs()
            }
            val st = runCatching {
                JSONObject(evalJs(gpsBullWebView, checkScript))
            }.getOrNull() ?: continue

            val panelReady = if (expectRemotePanel) {
                st.optBoolean("hasRemotePanel")
            } else {
                st.optBoolean("hasSendPanel")
            }
            if (panelReady && !st.optBoolean("jwtExpired")) {
                return true
            }
            val err = st.optNonNullString("errorAlert")
            if (err.isNotBlank()) {
                listener.onStatus("GPSBull login failed: $err", BannerSeverity.ERROR, false)
                return false
            }
            // Logged in on another route (e.g. /ota workspace) -> navigate cleanly to targetUrl
            if (st.optBoolean("hasJwt") && !st.optBoolean("jwtExpired") && !st.optBoolean("hasLoginForm")) {
                val nav = navigateAndWait(gpsBullWebView, PortalTab.GPSBULL, targetUrl)
                if (nav is NavResult.Error) {
                    listener.onStatus("Could not open GPSBull OTA after login: ${nav.reason}", BannerSeverity.ERROR, false)
                    return false
                }
                val after = if (expectRemotePanel) {
                    waitForGpsBullRemoteReady(6_000L)
                } else {
                    waitForGpsBullReady(6_000L)
                }
                val afterReady = if (expectRemotePanel) {
                    after?.optBoolean("hasRemotePanel") == true
                } else {
                    after?.optBoolean("hasSendPanel") == true
                }
                if (afterReady) return true
            }
        }

        if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
        listener.onStatus(
            "GPSBull auto-login timed out. Please verify credentials & sign in manually.",
            BannerSeverity.WARNING,
            isRunning = false
        )
        return false
    }

    private suspend fun waitAndClickGpsBullOption(
        optionValue: String,
        optionText: String,
        altText: String = "",
        dialogHint: String = "",
        maxWaitMs: Long = 7_500L
    ): String {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastRes = "OPTION_NOT_FOUND"
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            delay(180)
            lastRes = evalJs(
                gpsBullWebView,
                AutomationScripts.gpsBullClickListboxOptionJs(optionValue, optionText, altText, dialogHint)
            )
            if (lastRes == "SELECTED" || lastRes == "ALREADY_SELECTED") {
                delay(250)
                return lastRes
            }
        }
        return lastRes
    }

    suspend fun fillFinalActivationDetails(customerName: String, customerMobile: String) {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return

        // Step 1: Tick visible, enabled consent checkboxes & wait for any PrimeFaces AJAX to settle
        val cbRaw = evalJs(vahanWebView, AutomationScripts.tickFinalActivationCheckboxesJs())
        val cbObj = runCatching { JSONObject(cbRaw) }.getOrNull()
        val tickedNow = cbObj?.optInt("tickedNow", 0) ?: 0
        var totalChecked = cbObj?.optInt("totalChecked", 0) ?: 0
        if (tickedNow > 0) {
            delay(160)
            waitForVahanIdle(8_000L)
            // Re-run once in case checkbox #1 AJAX revealed/enabled checkbox #2
            val cbRaw2 = evalJs(vahanWebView, AutomationScripts.tickFinalActivationCheckboxesJs())
            val cbObj2 = runCatching { JSONObject(cbRaw2) }.getOrNull()
            totalChecked = cbObj2?.optInt("totalChecked", totalChecked) ?: totalChecked
            if ((cbObj2?.optInt("tickedNow", 0) ?: 0) > 0) {
                delay(160)
                waitForVahanIdle(8_000L)
            }
        }

        // Step 2: Poll briefly for Customer Name & Mobile inputs rendered by checkbox AJAX, then fill
        val cleanName = customerName.trim()
        val cleanMobile = customerMobile.trim()
        var nameOk = false
        var mobileOk = false
        val inputDeadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < inputDeadline) {
            currentCoroutineContext().ensureActive()
            val pendingName = if (nameOk) "" else cleanName
            val pendingMobile = if (mobileOk) "" else cleanMobile
            val inpRaw = evalJs(
                vahanWebView,
                AutomationScripts.fillFinalActivationInputsJs(pendingName, pendingMobile)
            )
            val inpObj = runCatching { JSONObject(inpRaw) }.getOrNull()
            nameOk = nameOk || (inpObj?.optBoolean("nameFilled", false) == true)
            mobileOk = mobileOk || (inpObj?.optBoolean("mobileFilled", false) == true)
            val wantName = cleanName.isNotEmpty()
            val wantMobile = cleanMobile.isNotEmpty()
            if ((!wantName || nameOk) && (!wantMobile || mobileOk)) break
            delay(160)
            waitForVahanIdle(3_000L)
        }

        if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
        val anyFilled = totalChecked > 0 || nameOk || mobileOk
        val severity = if (anyFilled) BannerSeverity.SUCCESS else BannerSeverity.WARNING
        val msg = if (anyFilled) {
            "7/7 Final Form: Ticked $totalChecked checkbox(es), Name=${if (nameOk) "OK" else "manual"}, Mobile=${if (mobileOk) "OK" else "manual"}. Enter OTP manually!"
        } else {
            "Final activation checkboxes/inputs not visible yet on page. Scroll & verify 7/7 checks."
        }
        listener.onStatus(msg, severity, isRunning = false)
    }

    // ==================== WORKFLOW 3: FITMENT RECEIPT & UPLOAD LETTER ====================

    suspend fun downloadAndRenameFitmentReceipt(
        vehicleNo: String,
        keepRunning: Boolean = false
    ): SavedFileEntry? {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return null

        val targetVeh = vehicleNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        if (targetVeh.isBlank()) {
            listener.onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
            return null
        }

        listener.onStatus("1/3 Opening Fitment Receipts page...", BannerSeverity.RUNNING, true)
        val nav = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_RECEIPT_URL)
        if (nav is NavResult.Error) {
            listener.onStatus("Failed to load Fitment Receipts page: ${nav.reason}", BannerSeverity.ERROR, false)
            return null
        }
        val landed = (nav as NavResult.Loaded).url
        if (!UrlValidator.isTrustedVahanUrl(landed) || isVahanSessionExpiredUrl(landed)) {
            ensureVahanLoggedIn()
            return null
        }
        waitForVahanIdle(8_000L)
        if (handleExpiredDuringFlow()) return null

        evalJs(vahanWebView, AutomationScripts.installReceiptInterceptorJs())

        // Select Criteria = Registration No./Chassis No. ("R") with transient 502/503/504 retry
        listener.onStatus("2/3 Selecting Registration/Chassis criteria...", BannerSeverity.RUNNING, true)
        var kitSerialReady = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val critRes = evalJs(
                vahanWebView,
                AutomationScripts.selectPfOneMenuJs(
                    "widget_cbType",
                    "cbType_input",
                    "R",
                    forceTrigger = attempt > 0
                )
            )
            if (!critRes.startsWith("OK")) {
                listener.onStatus("Could not select criteria 'R' ($critRes).", BannerSeverity.ERROR, false)
                return null
            }
            if (critRes != "OK_ALREADY") delay(150)
            if (!waitForVahanIdle(10_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return null
            if (waitForElement("kitserial", maxWaitMs = 8_000L, visibleOnly = true, abortOnTransientSinceMs = stepStartMs)) {
                kitSerialReady = true
                break
            }
            if (!recoverIfTransientAjaxError(stepStartMs, "Select Receipt Criteria", attempt)) break
        }
        if (!kitSerialReady) {
            failWithScreenshot(targetVeh, "Registration/Chassis input (#kitserial) did not appear.")
            return null
        }

        val receiptUrlDeferred = CompletableDeferred<ReceiptSignal>()
        val receiptPrintDeferred = CompletableDeferred<String>()
        receiptWorkflowActive = true
        pendingReceiptUrlDeferred = receiptUrlDeferred
        pendingReceiptPrintDeferred = receiptPrintDeferred

        return try {
            // Snapshot pre-existing embedded iframes/links BEFORE clicking Print so stale URLs are skipped
            val preEmbeddedJson = evalJs(vahanWebView, AutomationScripts.listEmbeddedPdfUrlsJs())
                .takeIf { it.startsWith("[") } ?: "[]"

            listener.onStatus("3/3 Requesting Fitment Receipt for $targetVeh...", BannerSeverity.RUNNING, true)
            val printRes = evalJs(vahanWebView, AutomationScripts.fillReceiptAndClickPrintJs(targetVeh))
            if (printRes != "CLICKED_PRINT") {
                failWithScreenshot(targetVeh, "Print button not found on Fitment Receipts page ($printRes).")
                return null
            }

            // Poll concurrently for DownloadListener/popup URL, NEW embedded PDF, printable HTML page, OR early Vahan errors
            var capturedUrl = ""
            var capturedSignal: ReceiptSignal? = null
            var detectedPrintableHtml = false
            val waitDeadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < waitDeadline) {
                currentCoroutineContext().ensureActive()
                if (receiptUrlDeferred.isCompleted) {
                    capturedSignal = receiptUrlDeferred.await()
                    capturedUrl = capturedSignal.url
                    break
                }
                if (receiptPrintDeferred.isCompleted) {
                    detectedPrintableHtml = true
                    break
                }
                val embedded = evalJs(vahanWebView, AutomationScripts.findEmbeddedPdfUrlJs(preEmbeddedJson))
                if (embedded.isNotBlank()) {
                    capturedUrl = embedded
                    break
                }
                val htmlCheckRaw = evalJs(vahanWebView, AutomationScripts.checkPrintableReceiptPageJs())
                val htmlCheck = runCatching { JSONObject(htmlCheckRaw) }.getOrNull()
                if (htmlCheck?.optBoolean("isPrintableHtml") == true) {
                    detectedPrintableHtml = true
                    break
                }
                val errRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
                val errObj = runCatching { JSONObject(errRaw) }.getOrNull()
                val errs = jsonArrayToList(errObj?.optJSONArray("errors"))
                if (errs.isNotEmpty()) {
                    failWithScreenshot(targetVeh, errs.joinToString(" | "))
                    return null
                }
                delay(150)
            }

            val pageUrl = currentUrl(vahanWebView)
            if (isVahanSessionExpiredUrl(pageUrl)) {
                ensureVahanLoggedIn()
                return null
            }
            var savedEntry: SavedFileEntry? = null
            var bridgeSaveError = ""

            // Path A: URL captured (printable HTML certificate, GET download, trusted Vahan blob:/PDF data:, or .xhtml POST download)
            if (capturedUrl.isNotBlank()) {
                val resolved = UrlValidator.resolveAgainst(pageUrl, capturedUrl)
                val looksHtmlReceiptUrl = resolved.contains("printFitmentReceipt", ignoreCase = true) ||
                    (resolved.contains(".xhtml", ignoreCase = true) &&
                        !resolved.contains("dynamiccontent", ignoreCase = true) &&
                        !resolved.contains("pfdrid", ignoreCase = true) &&
                        capturedSignal?.mimeType?.contains("pdf", ignoreCase = true) != true)

                if (UrlValidator.isTrustedVahanBlobUrl(resolved) || UrlValidator.isPdfDataUrl(resolved)) {
                    listener.onStatus("Extracting receipt PDF bytes for $targetVeh...", BannerSeverity.RUNNING, true)
                    val bridgeRes = fetchReceiptViaInPageBridge(resolved, targetVeh)
                    savedEntry = bridgeRes.getOrNull()
                    bridgeSaveError = bridgeRes.exceptionOrNull()?.message.orEmpty()
                } else if (looksHtmlReceiptUrl && UrlValidator.isTrustedVahanUrl(resolved)) {
                    // Vahan opened an HTML printable certificate (e.g., printFitmentReceipt.xhtml) — load & capture as single-page A4 PDF!
                    listener.onStatus("Loading Fitment Certificate for $targetVeh...", BannerSeverity.RUNNING, true)
                    val certNav = navigateAndWait(vahanWebView, PortalTab.VAHAN, resolved)
                    if (certNav is NavResult.Loaded && !isVahanSessionExpiredUrl(certNav.url)) {
                        waitForVahanIdle(6_000L)
                        delay(250)
                        val certCheckRaw = evalJs(vahanWebView, AutomationScripts.checkPrintableReceiptPageJs())
                        val certCheck = runCatching { JSONObject(certCheckRaw) }.getOrNull()
                        if (certCheck?.optBoolean("isPrintableHtml") == true) {
                            listener.onStatus("Saving single-page A4 Fitment Receipt PDF for $targetVeh...", BannerSeverity.RUNNING, true)
                            val capRes = captureCurrentPrintableReceipt(targetVeh, preferHint = false)
                            savedEntry = capRes.getOrNull()
                            bridgeSaveError = capRes.exceptionOrNull()?.message.orEmpty()
                        }
                    } else if (handleExpiredDuringFlow()) {
                        return null
                    }
                } else if (UrlValidator.isTrustedVahanDownloadUrl(resolved)) {
                    listener.onStatus("Downloading & renaming PDF for $targetVeh...", BannerSeverity.RUNNING, true)
                    val ua = withContext(Dispatchers.Main) { vahanWebView.settings.userAgentString }
                    val dlRes = storage.downloadAndRenameReceiptPdf(resolved, ua, targetVeh, refererUrl = pageUrl)
                    savedEntry = dlRes.getOrNull()

                    // If GET failed (PrimeFaces <p:fileDownload> POST OR printable HTML receipt page), try POST stream then HTML capture
                    if (savedEntry == null) {
                        val dlErr = dlRes.exceptionOrNull()
                        val wasHtmlResponse = dlErr?.message?.contains("HTML instead of PDF", ignoreCase = true) == true
                        val likelyJsfPost = dlErr !is SecurityException && (
                            resolved.contains(".xhtml", ignoreCase = true) ||
                                capturedSignal?.mimeType?.contains("pdf", ignoreCase = true) == true
                            )
                        if (likelyJsfPost) {
                            listener.onStatus("Capturing JSF POST PDF stream for $targetVeh...", BannerSeverity.RUNNING, true)
                            val bridgeRes = fetchReceiptViaInPageBridge("", targetVeh)
                            savedEntry = bridgeRes.getOrNull()
                            bridgeSaveError = bridgeRes.exceptionOrNull()?.message.orEmpty()
                        }
                        if (savedEntry == null && wasHtmlResponse && UrlValidator.isTrustedVahanUrl(resolved)) {
                            // Load the HTML receipt URL in WebView and capture as A4 PDF instead of failing!
                            val certNav = navigateAndWait(vahanWebView, PortalTab.VAHAN, resolved)
                            if (certNav is NavResult.Loaded && !isVahanSessionExpiredUrl(certNav.url)) {
                                waitForVahanIdle(6_000L)
                                delay(250)
                                val certCheckRaw = evalJs(vahanWebView, AutomationScripts.checkPrintableReceiptPageJs())
                                val certCheck = runCatching { JSONObject(certCheckRaw) }.getOrNull()
                                if (certCheck?.optBoolean("isPrintableHtml") == true) {
                                    listener.onStatus("Saving single-page A4 Fitment Receipt PDF for $targetVeh...", BannerSeverity.RUNNING, true)
                                    val capRes = captureCurrentPrintableReceipt(targetVeh, preferHint = false)
                                    savedEntry = capRes.getOrNull()
                                    if (savedEntry != null) bridgeSaveError = ""
                                }
                            }
                        }
                        if (savedEntry == null) {
                            if (handleExpiredDuringFlow()) return null
                            val errMsg = bridgeSaveError.ifBlank { dlErr?.message ?: "Unable to download PDF" }
                            listener.onStatus("PDF download failed: $errMsg", BannerSeverity.ERROR, false)
                            return null
                        }
                    }
                } else {
                    listener.onStatus(
                        "Blocked untrusted receipt URL (non-Parivahan host).",
                        BannerSeverity.ERROR,
                        isRunning = false
                    )
                    return null
                }
            }

            // Path B: No URL yet — wait for idle, re-check embedded PDF, then HTML-to-PDF or JSF form POST fallback
            if (savedEntry == null) {
                waitForVahanIdle(5_000L)
                if (handleExpiredDuringFlow()) return null
                if (!detectedPrintableHtml) {
                    val lateEmbedded = evalJs(vahanWebView, AutomationScripts.findEmbeddedPdfUrlJs(preEmbeddedJson))
                    if (lateEmbedded.isNotBlank()) {
                        val resolved = UrlValidator.resolveAgainst(currentUrl(vahanWebView), lateEmbedded)
                        if (UrlValidator.isTrustedVahanBlobUrl(resolved) || UrlValidator.isPdfDataUrl(resolved)) {
                            val bridgeRes = fetchReceiptViaInPageBridge(resolved, targetVeh)
                            savedEntry = bridgeRes.getOrNull()
                            bridgeSaveError = bridgeRes.exceptionOrNull()?.message.orEmpty()
                        } else if (UrlValidator.isTrustedVahanDownloadUrl(resolved)) {
                            val ua = withContext(Dispatchers.Main) { vahanWebView.settings.userAgentString }
                            savedEntry = storage.downloadAndRenameReceiptPdf(
                                resolved,
                                ua,
                                targetVeh,
                                refererUrl = currentUrl(vahanWebView)
                            ).getOrNull()
                        }
                    }
                }
                if (savedEntry == null) {
                    val errRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
                    val errObj = runCatching { JSONObject(errRaw) }.getOrNull()
                    val errs = jsonArrayToList(errObj?.optJSONArray("errors")) +
                        jsonArrayToList(errObj?.optJSONArray("warnings"))
                    if (errs.isNotEmpty()) {
                        failWithScreenshot(targetVeh, errs.joinToString(" | "))
                        return null
                    }
                    // Skip spurious form POST replay when printable HTML receipt is already detected
                    if (!detectedPrintableHtml) {
                        val bridgeRes = fetchReceiptViaInPageBridge("", targetVeh)
                        savedEntry = bridgeRes.getOrNull()
                        if (bridgeSaveError.isBlank()) {
                            bridgeSaveError = bridgeRes.exceptionOrNull()?.message.orEmpty()
                        }
                    }
                    if (savedEntry == null) {
                        val lateHtmlRaw = evalJs(vahanWebView, AutomationScripts.checkPrintableReceiptPageJs())
                        val lateHtml = runCatching { JSONObject(lateHtmlRaw) }.getOrNull()
                        if (detectedPrintableHtml || lateHtml?.optBoolean("isPrintableHtml") == true) {
                            listener.onStatus("Saving single-page A4 Fitment Receipt PDF for $targetVeh...", BannerSeverity.RUNNING, true)
                            delay(220)
                            val capRes = captureCurrentPrintableReceipt(
                                fallbackVehicleNo = targetVeh,
                                preferHint = false
                            )
                            savedEntry = capRes.getOrNull()
                            if (savedEntry == null && bridgeSaveError.isBlank()) {
                                bridgeSaveError = capRes.exceptionOrNull()?.message.orEmpty()
                            }
                        }
                    }
                }
            }

            if (savedEntry == null) {
                val hint = if (bridgeSaveError.isNotBlank() &&
                    bridgeSaveError != "NOT_PDF" &&
                    bridgeSaveError != "NO_FORM"
                ) {
                    " ($bridgeSaveError)"
                } else {
                    ""
                }
                listener.onStatus(
                    "Print triggered$hint — if PDF opened inside browser, tap download or pick PDF manually.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return null
            }

            VahanSessionKeepAliveState.recordForegroundActivity()
            listener.onReceiptPdfSaved(savedEntry)
            if (!keepRunning) {
                listener.onStatus(
                    "Saved: ${savedEntry.publicLocation}",
                    BannerSeverity.SUCCESS,
                    isRunning = false
                )
            }
            savedEntry
        } finally {
            receiptWorkflowActive = false
            if (pendingReceiptUrlDeferred === receiptUrlDeferred) pendingReceiptUrlDeferred = null
            if (pendingReceiptPrintDeferred === receiptPrintDeferred) pendingReceiptPrintDeferred = null
        }
    }

    /**
     * Captures the currently loaded printable Vahan Fitment Certificate (`printFitmentReceipt.xhtml`)
     * as a complete, unclipped, single-page A4 Portrait (`<= 80 KB`) PDF. Shared by BOTH automated
     * Receipt downloads and manual Browser-tab Print button taps.
     */
    suspend fun captureCurrentPrintableReceipt(
        fallbackVehicleNo: String,
        preferHint: Boolean = false
    ): Result<SavedFileEntry> {
        val cleanFallback = fallbackVehicleNo.trim()
            .uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]"), "")
        return try {
            evalJs(vahanWebView, AutomationScripts.toggleReceiptPrintCssJs(hideChrome = true))
            delay(320)
            val desktopBoundsJson = evalJs(vahanWebView, AutomationScripts.measureDesktopReceiptJs())
            val boundsObj = runCatching { JSONObject(desktopBoundsJson) }.getOrNull()
            val hint = boundsObj?.optNonNullString("vehicleHint").orEmpty()
                .trim()
                .uppercase(Locale.US)
                .replace(Regex("[^A-Z0-9]"), "")
            val resolvedVeh = when {
                preferHint && hint.length >= 6 -> hint
                cleanFallback.isNotBlank() && cleanFallback != "VEHICLE" -> cleanFallback
                hint.length >= 6 -> hint
                else -> "VEHICLE"
            }
            storage.captureWebViewAsReceiptPdf(
                webView = vahanWebView,
                vehicleNo = resolvedVeh,
                desktopBoundsJson = desktopBoundsJson
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            withContext(NonCancellable) {
                evalJs(
                    vahanWebView,
                    AutomationScripts.toggleReceiptPrintCssJs(hideChrome = false),
                    timeoutMs = 3_000L
                )
            }
        }
    }

    /**
     * Public wrapper for standalone (manual Browser click) blob:/PDF data: downloads so they
     * share the same origin check, magic-byte validation, 15 MB cap, and transfer-ID correlation.
     */
    suspend fun fetchStandaloneReceiptViaBridge(
        blobOrDataUrl: String,
        vehicleNo: String
    ): Result<SavedFileEntry> {
        val targetVeh = vehicleNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "").ifBlank { "VEHICLE" }
        val resolved = UrlValidator.resolveAgainst(currentUrl(vahanWebView), blobOrDataUrl)
        if (!UrlValidator.isTrustedVahanBlobUrl(resolved) && !UrlValidator.isPdfDataUrl(resolved)) {
            return Result.failure(SecurityException("Blocked untrusted receipt URL."))
        }
        return fetchReceiptViaInPageBridge(resolved, targetVeh)
    }

    private suspend fun fetchReceiptViaInPageBridge(
        urlOrEmpty: String,
        targetVeh: String
    ): Result<SavedFileEntry> {
        val tid = UUID.randomUUID().toString()
        val bytesDeferred = CompletableDeferred<Result<ByteArray>>()
        pendingReceiptTransferId = tid
        pendingReceiptBytesDeferred = bytesDeferred
        listener.onExpectReceiptTransfer(tid)
        return try {
            val started = evalJs(
                vahanWebView,
                AutomationScripts.fetchReceiptPdfViaInPagePostOrBlobJs(urlOrEmpty, targetVeh, tid)
            )
            if (started != "STARTED") {
                return Result.failure(IllegalStateException("In-page receipt transfer did not start ($started)."))
            }
            val res = withTimeoutOrNull(18_000L) { bytesDeferred.await() }
                ?: return Result.failure(IllegalStateException("Timed out waiting for PDF stream."))
            val bytes = res.getOrElse { return Result.failure(it) }
            if (bytes.isEmpty()) {
                return Result.failure(IllegalStateException("Received empty PDF payload."))
            }
            try {
                Result.success(storage.saveReceiptPdfBytes(bytes, targetVeh))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        } finally {
            listener.onClearReceiptTransfer(tid)
            if (pendingReceiptTransferId == tid) pendingReceiptTransferId = ""
            if (pendingReceiptBytesDeferred === bytesDeferred) pendingReceiptBytesDeferred = null
        }
    }

    suspend fun uploadFitmentLetter(vehicleNo: String, pdfFile: File): Boolean {
        listener.onSwitchPortal(PortalTab.VAHAN)
        if (!ensureVahanLoggedIn()) return false

        val targetVeh = vehicleNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        if (targetVeh.isBlank()) {
            listener.onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
            return false
        }
        val (fileValid, fileSizeBytes) = withContext(Dispatchers.IO) {
            storage.isValidReceiptFile(pdfFile) to (if (pdfFile.exists()) pdfFile.length() else 0L)
        }
        if (!fileValid) {
            listener.onStatus("No valid Fitment Receipt PDF selected to upload.", BannerSeverity.ERROR, false)
            return false
        }
        if (fileSizeBytes > LocalMediaStorage.MAX_VAHAN_UPLOAD_BYTES) {
            listener.onStatus(
                "Selected PDF (${fileSizeBytes / 1024L} KB) exceeds Vahan's 3.67 MB upload limit. Pick or re-download a smaller PDF.",
                BannerSeverity.ERROR,
                false
            )
            return false
        }

        listener.onStatus("1/4 Opening Upload Fitment Letter...", BannerSeverity.RUNNING, true)
        val nav = navigateAndWait(vahanWebView, PortalTab.VAHAN, VahanConstants.VAHAN_UPLOAD_LETTER_URL)
        if (nav is NavResult.Error) {
            listener.onStatus("Failed to load Upload Fitment Letter: ${nav.reason}", BannerSeverity.ERROR, false)
            return false
        }
        val landed = (nav as NavResult.Loaded).url
        if (!UrlValidator.isTrustedVahanUrl(landed) || isVahanSessionExpiredUrl(landed)) {
            ensureVahanLoggedIn()
            return false
        }
        waitForVahanIdle(8_000L)
        if (handleExpiredDuringFlow()) return false

        if (!waitForElement("reg_input", maxWaitMs = 8_000L, visibleOnly = false)) {
            failWithScreenshot(targetVeh, "Vehicle dropdown (#reg_input) did not load on Upload Fitment Letter.")
            return false
        }

        listener.onStatus("2/4 Selecting vehicle $targetVeh...", BannerSeverity.RUNNING, true)
        var selStatus: String? = null
        var selCount = 0
        var selTransientExhausted = false
        for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
            clearVahanAjaxError()
            val stepStartMs = System.currentTimeMillis()
            val selRaw = evalJs(
                vahanWebView,
                AutomationScripts.selectVehicleInDropdownByPrefixJs(
                    "widget_reg",
                    "reg_input",
                    targetVeh,
                    forceTrigger = attempt > 0
                )
            )
            val selObj = runCatching { JSONObject(selRaw) }.getOrNull()
            selStatus = selObj?.optNonNullString("status")
            selCount = selObj?.optInt("count", 0) ?: 0
            if (selStatus == "SELECTED") {
                delay(200)
                if (!waitForVahanIdle(12_000L, sinceMs = stepStartMs) && handleExpiredDuringFlow()) return false
                if (hasRecentTransientAjaxError(stepStartMs)) {
                    if (recoverIfTransientAjaxError(stepStartMs, "Select Upload Vehicle", attempt)) {
                        continue
                    }
                    selTransientExhausted = true
                }
            }
            break
        }
        if (selTransientExhausted) {
            failWithScreenshot(targetVeh, "Parivahan temporary error while selecting $targetVeh for upload. Please retry.")
            return false
        }
        if (selStatus != "SELECTED" && selStatus != "ALREADY_SELECTED") {
            val detail = if (selStatus == "VEHICLE_NOT_FOUND") "$selCount available" else selStatus.orEmpty()
            listener.onStatus(
                "Vehicle $targetVeh not found in Upload Fitment Letter list ($detail).",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        // Check #primefacesmessagedlg BEFORE attempting upload: dismiss info dialogs, abort on error dialogs
        val preMsgRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
        val preMsg = runCatching { JSONObject(preMsgRaw) }.getOrNull()
        if (preMsg?.optBoolean("dialogOpen") == true) {
            val sev = preMsg.optNonNullString("dialogSeverity")
            val txt = preMsg.optNonNullString("dialogText")
            if (sev == "error") {
                failWithScreenshot(targetVeh, txt.ifBlank { "Upload blocked by Vahan dialog." })
                return false
            } else {
                evalJs(vahanWebView, AutomationScripts.dismissPrimeFacesMessageDlgJs())
                delay(250)
            }
        }
        val preErrors = jsonArrayToList(preMsg?.optJSONArray("errors"))
        if (preErrors.isNotEmpty()) {
            failWithScreenshot(targetVeh, preErrors.joinToString(" | "))
            return false
        }

        if (!waitForElement("out_pnl", maxWaitMs = 8_000L, visibleOnly = true)) {
            failWithScreenshot(targetVeh, "Upload widget panel (#out_pnl) did not render for $targetVeh.")
            return false
        }

        // Auto-select Doc Type = "R" (Fitment Letter) when present on uploadretrofitmentletter.xhtml
        // Note: selectPfOneMenuJs returns OK / OK_ALREADY / OK_FORCED / OK_FALLBACK (never "SELECTED").
        val hasDocType = evalJs(vahanWebView, AutomationScripts.checkElementExistsJs("doc_type_input")) == "YES"
        if (hasDocType) {
            var docSelected = false
            var lastDocRes = ""
            for (attempt in 0 until MAX_AJAX_STEP_ATTEMPTS) {
                clearVahanAjaxError()
                val docStartMs = System.currentTimeMillis()
                lastDocRes = evalJs(
                    vahanWebView,
                    AutomationScripts.selectPfOneMenuJs(
                        widgetVar = "widget_doc_type",
                        selectInputId = "doc_type_input",
                        value = "R",
                        fallbackLabel = "Fitment Letter",
                        forceTrigger = attempt > 0
                    )
                )
                if (lastDocRes.startsWith("OK")) {
                    if (lastDocRes != "OK_ALREADY") {
                        delay(150)
                        if (!waitForVahanIdle(8_000L, sinceMs = docStartMs) && handleExpiredDuringFlow()) return false
                        if (hasRecentTransientAjaxError(docStartMs)) {
                            if (recoverIfTransientAjaxError(docStartMs, "Select Doc Type", attempt)) {
                                continue
                            }
                            break
                        }
                    }
                    docSelected = true
                    break
                }
                if (lastDocRes == "OPTION_NOT_READY" && attempt < MAX_AJAX_STEP_ATTEMPTS - 1) {
                    delay(350)
                    continue
                }
                break
            }
            if (!docSelected) {
                if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
                listener.onStatus(
                    "Could not auto-select Doc Type (Fitment Letter) [$lastDocRes]. Please select Doc Type on page.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return false
            }
        }

        // Step 3: Attach PDF — Tier 1 (zero-OOM onShowFileChooser), Tier 2 (chunked Base64 DataTransfer)
        listener.onStatus("3/4 Attaching ${pdfFile.name}...", BannerSeverity.RUNNING, true)
        clearVahanAjaxError()
        val attachStartMs = System.currentTimeMillis()
        var attached = tryAttachViaFileChooser(pdfFile)
        if (!attached) {
            attached = tryAttachViaChunkedBase64(targetVeh, pdfFile)
            if (!attached) return false
        }

        delay(220)
        if (!waitForVahanIdle(12_000L, sinceMs = attachStartMs) && handleExpiredDuringFlow()) return false
        val attachTransient = consumeTransientAjaxError(attachStartMs)
        if (attachTransient != null) {
            evalJs(vahanWebView, AutomationScripts.recoverFromVahanAjaxErrorJs())
            val friendly = NetworkResilience.friendlyTransportErrorMessage(attachTransient.statusCode, attachTransient.message)
            failWithScreenshot(targetVeh, "$friendly — Fitment Letter upload did not complete. Please retry.")
            return false
        }

        // Check for PrimeFaces upload widget validation errors or auto="true" completion
        val queueRaw = evalJs(vahanWebView, AutomationScripts.checkUploadQueuedStateJs())
        val queueObj = runCatching { JSONObject(queueRaw) }.getOrNull()
        val widgetErrors = jsonArrayToList(queueObj?.optJSONArray("widgetErrors"))
        if (widgetErrors.isNotEmpty()) {
            failWithScreenshot(targetVeh, widgetErrors.joinToString(" | "))
            return false
        }

        val midFeedbackRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
        val midFeedback = runCatching { JSONObject(midFeedbackRaw) }.getOrNull()
        val midErrs = jsonArrayToList(midFeedback?.optJSONArray("errors"))
        val midInfos = jsonArrayToList(midFeedback?.optJSONArray("infos"))
        if (midErrs.isNotEmpty()) {
            failWithScreenshot(targetVeh, midErrs.joinToString(" | "))
            return false
        }
        val hasUploadBtn = queueObj?.optBoolean("hasUploadBtn") == true
        val pfFiles = queueObj?.optInt("pfFiles", 0) ?: 0
        val queuedAny = (queueObj?.optInt("queuedRows", 0) ?: 0) > 0 ||
            pfFiles > 0 ||
            hasUploadBtn
        if (!hasUploadBtn && midInfos.isNotEmpty()) {
            // <p:fileUpload auto="true"> already uploaded & displayed success info
            VahanSessionKeepAliveState.recordForegroundActivity()
            listener.onStatus(midInfos.first(), BannerSeverity.SUCCESS, isRunning = false)
            return true
        }
        if (!queuedAny) {
            val midWarnings = jsonArrayToList(midFeedback?.optJSONArray("warnings"))
            val reason = midWarnings.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: "PDF was not queued by the upload widget. Tap Choose on page."
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(reason, BannerSeverity.WARNING, isRunning = false)
            return false
        }

        // Re-verify Doc Type = "R" didn't reset during PDF attach (zero delay when OK_ALREADY)
        if (hasDocType) {
            val verifyStartMs = System.currentTimeMillis()
            val verifyDocRes = evalJs(
                vahanWebView,
                AutomationScripts.selectPfOneMenuJs(
                    widgetVar = "widget_doc_type",
                    selectInputId = "doc_type_input",
                    value = "R",
                    fallbackLabel = "Fitment Letter"
                )
            )
            if (verifyDocRes.startsWith("OK") && verifyDocRes != "OK_ALREADY") {
                delay(150)
                if (!waitForVahanIdle(8_000L, sinceMs = verifyStartMs) && handleExpiredDuringFlow()) return false
            }
        }

        // Step 4: Click Upload button strictly inside #out_pnl / .ui-fileupload
        listener.onStatus("4/4 Clicking Upload button...", BannerSeverity.RUNNING, true)
        clearVahanAjaxError()
        val uploadStartMs = System.currentTimeMillis()
        val clickRes = evalJs(vahanWebView, AutomationScripts.clickUploadFitmentButtonJs())
        if (clickRes != "CLICKED_UPLOAD") {
            val lateRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
            val lateObj = runCatching { JSONObject(lateRaw) }.getOrNull()
            val lateInfos = jsonArrayToList(lateObj?.optJSONArray("infos"))
            val lateErrs = jsonArrayToList(lateObj?.optJSONArray("errors"))
            if (lateErrs.isNotEmpty()) {
                failWithScreenshot(targetVeh, lateErrs.joinToString(" | "))
                return false
            }
            if (lateInfos.isNotEmpty()) {
                VahanSessionKeepAliveState.recordForegroundActivity()
                listener.onStatus(lateInfos.first(), BannerSeverity.SUCCESS, isRunning = false)
                return true
            }
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "PDF attached! Please review & tap Upload button on page.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        delay(220)
        val uploadIdle = waitForVahanIdle(15_000L, sinceMs = uploadStartMs)
        if (!uploadIdle && handleExpiredDuringFlow()) return false

        val uploadTransient = consumeTransientAjaxError(uploadStartMs)
        if (uploadTransient != null) {
            evalJs(vahanWebView, AutomationScripts.recoverFromVahanAjaxErrorJs())
            val friendly = NetworkResilience.friendlyTransportErrorMessage(uploadTransient.statusCode, uploadTransient.message)
            failWithScreenshot(targetVeh, "$friendly — Fitment Letter was NOT uploaded. Please retry.")
            return false
        }

        val postQueueRaw = evalJs(vahanWebView, AutomationScripts.checkUploadQueuedStateJs())
        val postQueueObj = runCatching { JSONObject(postQueueRaw) }.getOrNull()
        val postWidgetErrors = jsonArrayToList(postQueueObj?.optJSONArray("widgetErrors"))
        if (postWidgetErrors.isNotEmpty()) {
            failWithScreenshot(targetVeh, postWidgetErrors.joinToString(" | "))
            return false
        }

        val feedbackRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
        val feedback = runCatching { JSONObject(feedbackRaw) }.getOrNull()
        val errs = jsonArrayToList(feedback?.optJSONArray("errors"))
        val warnings = jsonArrayToList(feedback?.optJSONArray("warnings"))
        val infos = jsonArrayToList(feedback?.optJSONArray("infos"))

        if (errs.isNotEmpty()) {
            failWithScreenshot(targetVeh, errs.joinToString(" | "))
            return false
        }

        val stillQueued = ((postQueueObj?.optInt("queuedRows", 0) ?: 0) > 0 ||
            (postQueueObj?.optInt("pfFiles", 0) ?: 0) > 0) &&
            postQueueObj?.optBoolean("hasUploadBtn") == true
        if (infos.isEmpty() && warnings.isNotEmpty()) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(warnings.joinToString(" | "), BannerSeverity.WARNING, isRunning = false)
            return false
        }
        if (infos.isEmpty() && (stillQueued || !uploadIdle)) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "Upload did not confirm completion — please check Upload button on page.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        VahanSessionKeepAliveState.recordForegroundActivity()
        val doneMsg = infos.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: "Fitment Letter (${pdfFile.name}) upload submitted!"
        listener.onStatus(doneMsg, BannerSeverity.SUCCESS, isRunning = false)
        return true
    }

    private suspend fun tryAttachViaFileChooser(pdfFile: File): Boolean {
        val deferred = CompletableDeferred<Unit>()
        pendingAutoUploadDeferred = deferred
        listener.onPrepareAutoUpload(pdfFile)
        return try {
            val trigRaw = evalJs(vahanWebView, AutomationScripts.triggerUploadFileChooserJs())
            val trigObj = runCatching { JSONObject(trigRaw) }.getOrNull()
            if (trigObj?.optNonNullString("status") != "CLICKED_CHOOSER") return false
            val consumed = withTimeoutOrNull(2_000L) { deferred.await() } != null
            if (!consumed) return false
            delay(220)
            waitForVahanIdle(8_000L)
            val qRaw = evalJs(vahanWebView, AutomationScripts.checkUploadQueuedStateJs())
            val qObj = runCatching { JSONObject(qRaw) }.getOrNull()
            val queued = (qObj?.optInt("queuedRows", 0) ?: 0) > 0 ||
                (qObj?.optInt("pfFiles", 0) ?: 0) > 0 ||
                qObj?.optBoolean("hasUploadBtn") == true ||
                jsonArrayToList(qObj?.optJSONArray("widgetErrors")).isNotEmpty()
            if (queued) return true
            // Also return true if <p:fileUpload auto="true"> already completed with info/error feedback
            val fbRaw = evalJs(vahanWebView, AutomationScripts.readVahanErrorsJs())
            val fbObj = runCatching { JSONObject(fbRaw) }.getOrNull()
            jsonArrayToList(fbObj?.optJSONArray("infos")).isNotEmpty() ||
                jsonArrayToList(fbObj?.optJSONArray("errors")).isNotEmpty()
        } finally {
            listener.onClearAutoUpload()
            if (pendingAutoUploadDeferred === deferred) pendingAutoUploadDeferred = null
        }
    }

    private suspend fun tryAttachViaChunkedBase64(targetVeh: String, pdfFile: File): Boolean {
        if (pdfFile.length() > MAX_CHUNKED_UPLOAD_BYTES) {
            if (prefs.autoCollapsePanel) listener.onCollapsePanel(true)
            listener.onStatus(
                "PDF is too large (${pdfFile.length() / (1024 * 1024)} MB) for JS fallback. Tap Choose on page.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return false
        }

        val b64 = try {
            storage.readFileAsBase64(pdfFile)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            failWithScreenshot(targetVeh, "Selected PDF could not be read: ${t.message ?: t.javaClass.simpleName}")
            return false
        }
        if (b64.isBlank()) {
            failWithScreenshot(targetVeh, "Selected PDF could not be read.")
            return false
        }

        var chunksInitialized = false
        var chunksConsumed = false
        try {
            val initRes = evalJs(vahanWebView, AutomationScripts.uploadChunkInitJs())
            if (initRes != "OK") {
                failWithScreenshot(targetVeh, "Could not initialize PDF chunk buffer.")
                return false
            }
            chunksInitialized = true

            var offset = 0
            while (offset < b64.length) {
                currentCoroutineContext().ensureActive()
                val end = (offset + BASE64_CHUNK_CHARS).coerceAtMost(b64.length)
                val appendRes = evalJs(
                    vahanWebView,
                    AutomationScripts.uploadChunkAppendJs(b64.substring(offset, end))
                )
                if (appendRes != "OK") {
                    failWithScreenshot(targetVeh, "Failed buffering PDF chunk at offset $offset.")
                    return false
                }
                offset = end
            }

            val attachRaw = evalJs(vahanWebView, AutomationScripts.uploadChunkAttachJs(pdfFile.name))
            chunksConsumed = true
            val attachObj = runCatching { JSONObject(attachRaw) }.getOrNull()
            if (attachObj?.optNonNullString("status") != "ATTACHED") {
                failWithScreenshot(
                    targetVeh,
                    "Could not attach PDF to upload widget: ${attachObj?.optNonNullString("message").orEmpty().ifBlank { attachRaw }}"
                )
                return false
            }
            return true
        } finally {
            if (chunksInitialized && !chunksConsumed) {
                withContext(NonCancellable) {
                    evalJs(vahanWebView, AutomationScripts.clearUploadChunksJs(), timeoutMs = 3_000L)
                }
            }
        }
    }

    suspend fun runFullReceiptAndUpload(vehicleNo: String) {
        val entry = downloadAndRenameFitmentReceipt(vehicleNo, keepRunning = true) ?: return
        delay(150)
        uploadFitmentLetter(vehicleNo, entry.file)
    }

    companion object {
        internal const val EVAL_JS_TIMEOUT_MS = 15_000L
        internal const val MAX_NAV_ATTEMPTS = 3
        internal const val MAX_AJAX_STEP_ATTEMPTS = 3
        internal const val MAX_ESIM_WAIT_MS = 20 * 60 * 1000L
        internal const val MAX_SEVEN_GREEN_WAIT_MS = 25 * 60 * 1000L
        internal const val MAX_REMOTE_ONLINE_WAIT_MS = 5 * 60 * 1000L
        internal const val MAX_COOLDOWN_RETRY_CYCLES = 8
        internal const val SIM_STEP_DELAY_MS = VltdTcpEndpoint.DEFAULT_STEP_DELAY_MS

        internal fun isGpsBullActvCooldownMessage(msg: String): Boolean {
            val lower = msg.lowercase(Locale.ROOT)
            return lower.contains("activation command was sent") ||
                lower.contains("wait a few minutes") ||
                lower.contains("before sending again") ||
                lower.contains("cooldown")
        }
        internal const val MAX_SIM_CONSECUTIVE_FAIL_CYCLES = 3
        internal const val MAX_CHUNKED_UPLOAD_BYTES = 10L * 1024L * 1024L
        internal const val BASE64_CHUNK_CHARS = 128 * 1024

        internal fun JSONObject.optNonNullString(key: String): String =
            if (isNull(key)) "" else optString(key, "")

        internal fun unquoteEvalResult(raw: String?): String {
            if (raw == null || raw == "null") return ""
            return runCatching {
                if (raw.startsWith("\"") && raw.endsWith("\"")) {
                    JSONObject("{\"v\":$raw}").getString("v")
                } else {
                    raw
                }
            }.getOrElse { raw }
        }

        internal fun isVahanSessionExpiredUrl(url: String): Boolean =
            VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any { url.contains(it, ignoreCase = true) }

        internal fun parseActivationJson(raw: String): ActivationStatusResult? {
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (!obj.optBoolean("hasPanel")) return null

            val checksArr = obj.optJSONArray("checks") ?: JSONArray()
            val checks = mutableListOf<ActivationCheckItem>()
            for (i in 0 until checksArr.length()) {
                val item = checksArr.optJSONObject(i) ?: continue
                checks.add(
                    ActivationCheckItem(
                        name = item.optNonNullString("name"),
                        passed = item.optBoolean("passed"),
                        rawPacket = item.optNonNullString("rawPacket"),
                        message = item.optNonNullString("message"),
                        timeOrValidity = item.optNonNullString("timeOrValidity"),
                        fullRowText = item.optNonNullString("fullRowText")
                    )
                )
            }

            val actvRow = checks.firstOrNull {
                it.name.contains("Activation SMS", ignoreCase = true) ||
                    it.name.contains("ACTV SMS", ignoreCase = true) ||
                    it.name.contains("SMS Response", ignoreCase = true)
            }
            val esimRow = checks.firstOrNull {
                it.name.contains("E-SIM", ignoreCase = true) ||
                    it.name.contains("E SIM", ignoreCase = true) ||
                    it.name.contains("ESIM", ignoreCase = true)
            }
            val actvCode = WhatsAppDetailsParser.extractActvCode(actvRow?.message.orEmpty())
                .ifBlank { WhatsAppDetailsParser.extractActvCode(actvRow?.rawPacket.orEmpty()) }
                .ifBlank { WhatsAppDetailsParser.extractActvCode(actvRow?.fullRowText.orEmpty()) }
            val actvRawForTarget = actvRow?.message.orEmpty()
                .ifBlank { actvRow?.rawPacket.orEmpty() }
                .ifBlank { actvRow?.fullRowText.orEmpty() }
            val actvCommand = WhatsAppDetailsParser.buildManualActvCommand(
                actvCode = actvCode,
                rawMessage = actvRawForTarget
            )
            val imeiVal = obj.optNonNullString("imei")
            val iccidVal = obj.optNonNullString("iccid")
            val deviceSrNoVal = obj.optNonNullString("deviceSrNo")
            val tableCells = jsonArrayToList(obj.optJSONArray("tableCells"))
            val mobileSources = buildList {
                actvRow?.let {
                    add(it.message)
                    add(it.fullRowText)
                }
                esimRow?.let {
                    add(it.message)
                    add(it.fullRowText)
                }
                tableCells.forEach { cell ->
                    if (cell.isNotBlank() &&
                        cell != imeiVal &&
                        cell != iccidVal &&
                        cell != deviceSrNoVal
                    ) {
                        add(cell)
                    }
                }
            }
            val deviceMobiles = WhatsAppDetailsParser.extractDeviceMobiles(
                sources = mobileSources,
                excludeIds = listOf(imeiVal, iccidVal, deviceSrNoVal),
                allowUnlabeledFallback = true
            )

            return ActivationStatusResult(
                vehicleKey = obj.optNonNullString("vehicleKey"),
                deviceSrNo = deviceSrNoVal,
                imei = imeiVal,
                iccid = iccidVal,
                serviceProvider = obj.optNonNullString("serviceProvider"),
                checks = checks,
                actvCode = actvCode,
                actvCommand = actvCommand,
                deviceMobile1 = deviceMobiles.getOrElse(0) { "" },
                deviceMobile2 = deviceMobiles.getOrElse(1) { "" },
                esimValidity = esimRow?.timeOrValidity.orEmpty(),
                hasFinalFormInputs = obj.optBoolean("hasFinalForm"),
                vehicleLabel = obj.optNonNullString("vehicleLabel")
            )
        }

        internal fun jsonArrayToList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                if (arr.isNull(i)) continue
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) list.add(s)
            }
            return list
        }
    }
}
