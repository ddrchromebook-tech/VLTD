package com.vltd.automation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.method.ScrollingMovementMethod
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import com.vltd.automation.data.AppPreferences
import com.vltd.automation.data.VahanConstants
import com.vltd.automation.databinding.ActivityMainBinding
import com.vltd.automation.databinding.DialogFilesBinding
import com.vltd.automation.databinding.DialogUpdateAvailableBinding
import com.vltd.automation.databinding.DialogVahanLoginBinding
import com.vltd.automation.model.ActivationStatusResult
import com.vltd.automation.model.AddVltdInput
import com.vltd.automation.model.BannerSeverity
import com.vltd.automation.model.ParsedDeviceDetails
import com.vltd.automation.model.PortalTab
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.model.SavedFileEntry
import com.vltd.automation.model.SelectOption
import com.vltd.automation.network.KeepAliveOutcome
import com.vltd.automation.network.VahanKeepAliveClient
import com.vltd.automation.parser.WhatsAppDetailsParser
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.service.KeepAliveSnapshot
import com.vltd.automation.service.VahanSessionKeepAliveService
import com.vltd.automation.service.VahanSessionKeepAliveState
import com.vltd.automation.storage.LocalMediaStorage
import com.vltd.automation.update.AppUpdateChecker
import com.vltd.automation.update.AppUpdateInfo
import com.vltd.automation.update.UpdateCheckResult
import com.vltd.automation.util.NetworkResilience
import com.vltd.automation.webview.AutomationEngine
import com.vltd.automation.webview.AutomationScripts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), AutomationEngine.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences
    private lateinit var uiDraftPrefs: SharedPreferences
    private lateinit var storage: LocalMediaStorage
    private lateinit var engine: AutomationEngine

    private var activePortal: PortalTab = PortalTab.VAHAN
    private var currentJob: Job? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var vahanRetryJob: Job? = null
    private var gpsBullRetryJob: Job? = null
    private var selectedPdfFile: File? = null

    private var vahanMainFrameErrorPending: Boolean = false
    private var gpsBullMainFrameErrorPending: Boolean = false
    private var vahanMainFrameRetryCount: Int = 0
    private var gpsBullMainFrameRetryCount: Int = 0
    private var lastVahanAjaxNoticeMs: Long = 0L
    private var vahanViewExpiredReloadCount: Int = 0
    private var lastVahanViewExpiredReloadMs: Long = 0L
    private var lastSessionExpireRedirectMs: Long = 0L
    private var isImeVisible: Boolean = false

    private var selectedStateCode: String = VahanConstants.DEFAULT_VAHAN_STATE_CODE
    @Volatile
    private var selectedStateLabel: String = VahanConstants.DEFAULT_VAHAN_STATE_LABEL
    private var selectedRtoCode: String = ""
    @Volatile
    private var selectedRtoLabel: String = ""

    private var isProgrammaticUpdate: Boolean = false
    private var isSyncingBottomNav: Boolean = false
    private var lastKnownVahanSerial: String = ""
    private var lastBackPressMs: Long = 0L
    private var legacyStoragePermissionRequested: Boolean = false
    private var notificationPermissionRequested: Boolean = false

    @Volatile
    private var lastKeepAliveMs: Long = 0L

    private val keepAliveStateListener: (KeepAliveSnapshot) -> Unit = { snap ->
        runUiIfAlive { renderKeepAliveStatus(snap) }
    }

    @Volatile
    private var pendingAutoUploadUri: Uri? = null

    @Volatile
    private var pendingAutoUploadExpiryMs: Long = 0L

    private var webFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val activePopupWebViews = mutableSetOf<WebView>()
    private val activeDialogs = mutableSetOf<AlertDialog>()

    private var cachedDownloadedApk: File? = null
    private var cachedDownloadedVersion: String = ""

    // Chunked receipt transfer buffer (accessed strictly on Main thread via runUiIfAlive)
    private var activeReceiptTransferId: String = ""
    private val receiptChunkBuffer = StringBuilder()
    private var receiptTransferOverflowed: Boolean = false

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            runUiIfAlive {
                Toast.makeText(
                    this,
                    "Storage permission denied — files will still be saved inside App Storage.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = if (result.resultCode == Activity.RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        } else {
            null
        }
        webFileChooserCallback?.onReceiveValue(uris)
        webFileChooserCallback = null
    }

    private val pickPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            ensureLegacyStoragePermissionIfNeeded()
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                .ifBlank { currentPrimaryVehicleNo() }
                .ifBlank { "VEHICLE" }
            lifecycleScope.launch {
                onStatus("Importing PDF for $veh...", BannerSeverity.RUNNING, currentJob?.isActive == true)
                val res = storage.importPickedPdf(uri, veh)
                runUiIfAlive {
                    res.onSuccess { entry ->
                        onReceiptPdfSaved(entry)
                        onStatus("PDF ready for upload: ${entry.displayName}", BannerSeverity.SUCCESS, false)
                    }.onFailure { ex ->
                        onStatus("Could not import PDF: ${ex.message}", BannerSeverity.ERROR, false)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)

        val toolbarColor = ContextCompat.getColor(this, R.color.vltd_toolbar)
        val cardColor = ContextCompat.getColor(this, R.color.vltd_card)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(toolbarColor),
            navigationBarStyle = SystemBarStyle.light(cardColor, toolbarColor)
        )

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupWindowInsets()

        prefs = AppPreferences(applicationContext)
        uiDraftPrefs = applicationContext.getSharedPreferences(UI_DRAFT_PREFS_NAME, Context.MODE_PRIVATE)
        storage = LocalMediaStorage(applicationContext)

        binding.tvPersistentAlertBody.movementMethod = ScrollingMovementMethod()

        setupWebViews()
        VahanSessionKeepAliveState.cachedUserAgent =
            NetworkResilience.sanitizeWebViewUserAgent(binding.vahanWebView.settings.userAgentString)
        VahanSessionKeepAliveState.addListener(keepAliveStateListener)

        engine = AutomationEngine(
            vahanWebView = binding.vahanWebView,
            gpsBullWebView = binding.gpsBullWebView,
            prefs = prefs,
            storage = storage,
            listener = this
        )

        setupToolbarAndNavigation()
        setupSessionCard()
        setupAddVltdSection()
        setupActivationSection()
        setupReceiptSection()
        setupBrowserControls()
        setupSettingsTab()
        restoreDraftInputs()
        updateParsedPreview()
        renderAuditLogs()
        setupBackNavigation()

        if (!prefs.isSecureStorageAvailable) {
            showPersistentAlert(
                "Secure Storage Unavailable",
                "Android Keystore encryption is unavailable on this device. Sensitive credentials and PII drafts are kept in memory only and will not persist after closing the app.",
                isError = false
            )
        }

        lastKeepAliveMs = System.currentTimeMillis()
        startVahanKeepAliveLoop()

        // Background housekeeping: prune old internal files & stale update APKs off main thread
        lifecycleScope.launch(Dispatchers.IO) {
            storage.cleanupOldFiles(14)
            AppUpdateChecker.cleanupStaleUpdates(applicationContext)
        }

        // Open Vahan login panel directly by default unless an existing session cookie is already present
        val initialVahanUrl = if (VahanKeepAliveClient.hasSessionCookie()) {
            VahanConstants.VAHAN_HOME_URL
        } else {
            VahanConstants.VAHAN_LOGIN_URL
        }
        binding.vahanWebView.loadUrl(initialVahanUrl)
        binding.gpsBullWebView.loadUrl(VahanConstants.GPSBULL_OTA_SEND_URL)

        // Silent background update check on launch
        if (prefs.autoCheckUpdates) {
            lifecycleScope.launch {
                delay(2_500)
                if (!isFinishing && !isDestroyed) {
                    checkForAppUpdates(manual = false)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) {
            binding.vahanWebView.onResume()
            binding.vahanWebView.resumeTimers()
            binding.gpsBullWebView.onResume()
            binding.gpsBullWebView.resumeTimers()
            updateBatteryOptimizationButton()
            renderKeepAliveStatus(VahanSessionKeepAliveState.snapshot)

            val vahanUrl = binding.vahanWebView.url.orEmpty()
            val loggedIn = isVahanLoggedInUrl(vahanUrl)
            if (loggedIn && prefs.keepAliveEnabled) {
                ensureKeepAliveServiceRunning()
                val elapsed = System.currentTimeMillis() - VahanSessionKeepAliveState.snapshot.lastPingOkMs
                if (currentJob?.isActive != true && elapsed > KEEP_ALIVE_RESUME_THRESHOLD_MS) {
                    triggerImmediateNativeKeepAlive(quiet = true)
                }
            }
        }
    }

    override fun onPause() {
        if (::binding.isInitialized) {
            saveDraftInputs()
            CookieManager.getInstance().flush()
            binding.vahanWebView.onPause()
            binding.gpsBullWebView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        VahanSessionKeepAliveState.removeListener(keepAliveStateListener)
        VahanSessionKeepAliveState.isAutomationBusy = false
        currentJob?.cancel()
        updateCheckJob?.cancel()
        updateDownloadJob?.cancel()
        vahanRetryJob?.cancel()
        gpsBullRetryJob?.cancel()

        dismissActiveDialogs()

        webFileChooserCallback?.onReceiveValue(null)
        webFileChooserCallback = null
        pendingAutoUploadUri = null
        pendingAutoUploadExpiryMs = 0L
        clearReceiptChunkBuffer()

        activePopupWebViews.toList().forEach { popup ->
            runCatching {
                popup.stopLoading()
                popup.webViewClient = WebViewClient()
                popup.setDownloadListener(null)
                popup.destroy()
            }
        }
        activePopupWebViews.clear()

        if (::binding.isInitialized) {
            destroyWebView(binding.vahanWebView, removeBridge = true)
            destroyWebView(binding.gpsBullWebView, removeBridge = false)
            binding.webViewContainer.removeAllViews()
        }

        super.onDestroy()
    }

    // ==================== ANDROID 15 EDGE-TO-EDGE WINDOW INSETS ====================

    private fun setupWindowInsets() {
        val toolbarInitLeft = binding.toolbar.paddingLeft
        val toolbarInitTop = binding.toolbar.paddingTop
        val toolbarInitRight = binding.toolbar.paddingRight
        val toolbarInitBottom = binding.toolbar.paddingBottom

        val rootInitLeft = binding.mainContentRoot.paddingLeft
        val rootInitTop = binding.mainContentRoot.paddingTop
        val rootInitRight = binding.mainContentRoot.paddingRight
        val rootInitBottom = binding.mainContentRoot.paddingBottom

        val bottomNavInitLeft = binding.bottomNav.paddingLeft
        val bottomNavInitTop = binding.bottomNav.paddingTop
        val bottomNavInitRight = binding.bottomNav.paddingRight
        val bottomNavInitBottom = binding.bottomNav.paddingBottom

        // Prevent BottomNavigationView's internal inset handler from double-padding
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { _, insets -> insets }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val sysAndCutout = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime()) && ime.bottom > 0
            isImeVisible = imeVisible

            binding.toolbar.setPadding(
                toolbarInitLeft,
                toolbarInitTop + sysAndCutout.top,
                toolbarInitRight,
                toolbarInitBottom
            )

            binding.mainContentRoot.setPadding(
                rootInitLeft + sysAndCutout.left,
                rootInitTop,
                rootInitRight + sysAndCutout.right,
                if (imeVisible) rootInitBottom + ime.bottom else rootInitBottom
            )

            binding.bottomNav.setPadding(
                bottomNavInitLeft,
                bottomNavInitTop,
                bottomNavInitRight,
                if (imeVisible) bottomNavInitBottom else bottomNavInitBottom + sysAndCutout.bottom
            )

            updateBrowserImeFocusMode(imeVisible)

            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    /**
     * When the soft keyboard opens on the Browser tab (e.g., entering OTP or CAPTCHA),
     * temporarily hide bottomNav, status footer, and browser status text so the full
     * PrimeFaces OTP dialog & submit button fit cleanly above the keyboard.
     */
    private fun updateBrowserImeFocusMode(imeVisible: Boolean) {
        if (!::binding.isInitialized) return
        val compactForBrowserIme = imeVisible && binding.tabBrowser.visibility == View.VISIBLE
        val footerVis = if (compactForBrowserIme) View.GONE else View.VISIBLE
        binding.bottomNav.visibility = footerVis
        binding.tvLastStatus.visibility = footerVis
        binding.dividerStatusTop.visibility = footerVis
        binding.dividerStatusBottom.visibility = footerVis
        binding.tvBrowserStatus.visibility = if (compactForBrowserIme) View.GONE else View.VISIBLE
    }

    // ==================== DUAL PERSISTENT WEBVIEWS ====================

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebViews() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        configureWebView(binding.vahanWebView, PortalTab.VAHAN, cookieManager)
        configureWebView(binding.gpsBullWebView, PortalTab.GPSBULL, cookieManager)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(
        webView: WebView,
        portal: PortalTab,
        cookieManager: CookieManager
    ) {
        cookieManager.setAcceptThirdPartyCookies(webView, false)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(portal == PortalTab.VAHAN)
            javaScriptCanOpenWindowsAutomatically = (portal == PortalTab.VAHAN)
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            // Strip Android WebView '; wv' & 'Version/4.0' tokens so Parivahan WAF treats requests as Chrome Mobile
            userAgentString = NetworkResilience.sanitizeWebViewUserAgent(userAgentString)
        }

        // Attach JS bridge strictly to Vahan WebView (never to GPSBull)
        if (portal == PortalTab.VAHAN) {
            webView.addJavascriptInterface(AndroidJsBridge(), JS_BRIDGE_NAME)
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val targetUrl = request?.url?.toString().orEmpty()
                if (targetUrl.isBlank()) return true
                if (targetUrl.equals("about:blank", ignoreCase = true)) return false

                val allowed = when (portal) {
                    PortalTab.VAHAN -> UrlValidator.isTrustedVahanUrl(targetUrl)
                    PortalTab.GPSBULL -> UrlValidator.isTrustedGpsBullUrl(targetUrl)
                }
                if (!allowed) {
                    runUiIfAlive {
                        onStatus(
                            "Blocked navigation outside trusted ${portal.name} portal.",
                            BannerSeverity.WARNING,
                            isRunning = currentJob?.isActive == true
                        )
                    }
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (isFinishing || isDestroyed) return
                setMainFrameErrorPending(portal, false)
                val safeUrl = url.orEmpty()
                if (portal == activePortal) {
                    binding.webProgressBar.visibility = View.VISIBLE
                }
                if (::engine.isInitialized) {
                    engine.notifyPageStarted(portal, safeUrl)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (isFinishing || isDestroyed) return
                if (isMainFrameErrorPending(portal)) {
                    // Chromium also fires onPageFinished for error/502 pages; do not treat as clean load
                    if (portal == activePortal && !isMainFrameRetryActive(portal)) {
                        binding.webProgressBar.visibility = View.GONE
                    }
                    return
                }
                setMainFrameRetryCount(portal, 0)
                CookieManager.getInstance().flush()
                if (portal == activePortal) {
                    binding.webProgressBar.visibility = View.GONE
                }
                val safeUrl = url.orEmpty()
                if (portal == PortalTab.VAHAN) {
                    // Never leave user stuck on "Your session expired" — jump straight to Login (welcome.xhtml)
                    if (safeUrl.contains("sessionExpire", ignoreCase = true) &&
                        UrlValidator.isTrustedVahanUrl(safeUrl)
                    ) {
                        val now = System.currentTimeMillis()
                        if (now - lastSessionExpireRedirectMs > SESSION_EXPIRE_REDIRECT_COOLDOWN_MS) {
                            lastSessionExpireRedirectMs = now
                            clearStaleVahanNodeCookiesIfUnauthenticated(safeUrl)
                            updateVahanSessionBadge(safeUrl)
                            if (::engine.isInitialized) {
                                engine.notifyPageFinished(portal, safeUrl)
                            }
                            view?.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
                            return
                        }
                    }
                    if (UrlValidator.isTrustedVahanUrl(safeUrl)) {
                        view?.evaluateJavascript(AutomationScripts.installVahanResilienceHookJs(), null)
                        if (safeUrl.contains("welcome.xhtml", ignoreCase = true) && prefs.hasVahanLogin()) {
                            binding.vahanWebView.postDelayed({
                                if (!isFinishing && !isDestroyed) {
                                    autoFillVahanLoginOnPage(showToast = false)
                                }
                            }, 280L)
                        }
                    }
                    updateVahanSessionBadge(safeUrl)
                } else if (portal == PortalTab.GPSBULL && UrlValidator.isTrustedGpsBullUrl(safeUrl)) {
                    view?.evaluateJavascript(AutomationScripts.installGpsBullBackgroundRafFixJs(), null)
                }
                updateBrowserStatusText(portal, safeUrl)
                if (::engine.isInitialized) {
                    engine.notifyPageFinished(portal, safeUrl)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (isFinishing || isDestroyed || request?.isForMainFrame != true) return
                setMainFrameErrorPending(portal, true)
                val errorCode = error?.errorCode ?: 0
                val desc = error?.description?.toString().orEmpty().ifBlank { "Network error" }
                val failedUrl = request.url?.toString().orEmpty()
                if (NetworkResilience.isTransientWebViewErrorCode(errorCode) &&
                    tryScheduleMainFrameAutoRetry(portal, view, failedUrl, desc)
                ) {
                    return
                }
                handlePortalLoadError(portal, desc)
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (isFinishing || isDestroyed || request?.isForMainFrame != true) return
                val statusCode = errorResponse?.statusCode ?: return
                if (statusCode >= 500 || statusCode == 408 || statusCode == 429) {
                    setMainFrameErrorPending(portal, true)
                    val desc = "HTTP $statusCode ${errorResponse.reasonPhrase.orEmpty()}".trim()
                    val failedUrl = request.url?.toString().orEmpty()
                    if (NetworkResilience.isTransientHttpStatus(statusCode) &&
                        tryScheduleMainFrameAutoRetry(portal, view, failedUrl, desc)
                    ) {
                        return
                    }
                    handlePortalLoadError(portal, desc)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                val crashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail?.didCrash() == true
                val reason = if (crashed) {
                    "WebView renderer crashed"
                } else {
                    "WebView renderer closed by system"
                }
                if (::engine.isInitialized) {
                    engine.notifyPageError(portal, reason)
                }
                runUiIfAlive {
                    onStatus(
                        "$reason (${portal.name}). Tap Reload or reopen the app.",
                        BannerSeverity.ERROR,
                        isRunning = false
                    )
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                val msg = message.orEmpty().trim()
                // Never let Mojarra jsf.js / PrimeFaces 502/503/504/emptyResponse alerts freeze WebView!
                if (portal == PortalTab.VAHAN && NetworkResilience.isJsfTransportAlert(msg)) {
                    result?.confirm()
                    val code = NetworkResilience.extractHttpStatusFromMessage(msg) ?: 0
                    view?.evaluateJavascript(AutomationScripts.recoverFromVahanAjaxErrorJs(), null)
                    handleVahanAjaxTransportError(code, "js_alert", msg)
                    return true
                }

                val resolved = AtomicBoolean(false)
                val dlg = MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(if (portal == PortalTab.VAHAN) "Vahan Portal Notice" else "GPSBull Notice")
                    .setMessage(msg.ifBlank { "Portal alert" })
                    .setPositiveButton("OK") { _, _ ->
                        if (resolved.compareAndSet(false, true)) result?.confirm()
                    }
                    .setOnCancelListener {
                        if (resolved.compareAndSet(false, true)) result?.confirm()
                    }
                    .create()
                trackAndShowDialog(dlg) {
                    if (resolved.compareAndSet(false, true)) result?.confirm()
                }
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                val resolved = AtomicBoolean(false)
                val dlg = MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(if (portal == PortalTab.VAHAN) "Confirm Action" else "GPSBull Confirm")
                    .setMessage(message.orEmpty().trim().ifBlank { "Proceed?" })
                    .setPositiveButton("OK") { _, _ ->
                        if (resolved.compareAndSet(false, true)) result?.confirm()
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        if (resolved.compareAndSet(false, true)) result?.cancel()
                    }
                    .setOnCancelListener {
                        if (resolved.compareAndSet(false, true)) result?.cancel()
                    }
                    .create()
                trackAndShowDialog(dlg) {
                    if (resolved.compareAndSet(false, true)) result?.cancel()
                }
                return true
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (isFinishing || isDestroyed) return
                if (portal == activePortal) {
                    binding.webProgressBar.progress = newProgress
                    binding.webProgressBar.visibility =
                        if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (isFinishing || isDestroyed || filePathCallback == null) return false
                webFileChooserCallback?.onReceiveValue(null)
                webFileChooserCallback = null

                // Tier-1 zero-OOM auto-upload for Vahan Upload Fitment Letter
                if (portal == PortalTab.VAHAN) {
                    val autoUri = pendingAutoUploadUri
                    val expiry = pendingAutoUploadExpiryMs
                    if (autoUri != null) {
                        pendingAutoUploadUri = null
                        pendingAutoUploadExpiryMs = 0L
                        if (System.currentTimeMillis() <= expiry) {
                            filePathCallback.onReceiveValue(arrayOf(autoUri))
                            if (::engine.isInitialized) {
                                engine.notifyAutoUploadFileConsumed()
                            }
                            return true
                        }
                    }
                }

                webFileChooserCallback = filePathCallback
                return runCatching {
                    val intent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    webFileChooserLauncher.launch(intent)
                    true
                }.getOrElse {
                    webFileChooserCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (portal != PortalTab.VAHAN || isFinishing || isDestroyed) return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false

                val popupCapture = WebView(this@MainActivity).apply {
                    settings.apply {
                        javaScriptEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        setGeolocationEnabled(false)
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }
                }
                activePopupWebViews.add(popupCapture)
                val handled = AtomicBoolean(false)

                fun destroyPopupAsync() {
                    runUiIfAlive {
                        activePopupWebViews.remove(popupCapture)
                        runCatching { popupCapture.stopLoading() }
                        binding.root.post {
                            runCatching {
                                popupCapture.webViewClient = WebViewClient()
                                popupCapture.setDownloadListener(null)
                                popupCapture.destroy()
                            }
                        }
                    }
                }

                fun capturePopupUrl(
                    candidateUrl: String?,
                    mimeType: String? = null,
                    contentDisposition: String? = null
                ) {
                    val raw = candidateUrl?.trim().orEmpty()
                    if (raw.isBlank() || raw.equals("about:blank", ignoreCase = true)) return
                    if (!handled.compareAndSet(false, true)) return
                    val resolved = UrlValidator.resolveAgainst(binding.vahanWebView.url, raw)
                    destroyPopupAsync()
                    when {
                        UrlValidator.isTrustedVahanDownloadUrl(resolved) -> {
                            handleDetectedReceiptUrl(resolved, mimeType, contentDisposition)
                        }
                        resolved.startsWith("blob:", ignoreCase = true) ||
                            resolved.startsWith("data:", ignoreCase = true) -> {
                            if (::engine.isInitialized) {
                                engine.tryConsumeReceiptDownload(resolved, mimeType, contentDisposition)
                            }
                        }
                        else -> {
                            runUiIfAlive {
                                onStatus(
                                    "Blocked untrusted popup download URL.",
                                    BannerSeverity.WARNING,
                                    isRunning = currentJob?.isActive == true
                                )
                            }
                        }
                    }
                }

                popupCapture.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        capturePopupUrl(request?.url?.toString())
                        return true
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        capturePopupUrl(url)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true && handled.compareAndSet(false, true)) {
                            destroyPopupAsync()
                        }
                    }
                }

                popupCapture.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                    capturePopupUrl(url, mimeType, contentDisposition)
                }

                // Auto-destroy orphan popup after 15 seconds if it never navigated
                lifecycleScope.launch {
                    delay(POPUP_CAPTURE_TIMEOUT_MS)
                    if (handled.compareAndSet(false, true)) {
                        destroyPopupAsync()
                    }
                }

                transport.webView = popupCapture
                resultMsg.sendToTarget()
                return true
            }
        }

        if (portal == PortalTab.VAHAN) {
            webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                if (isFinishing || isDestroyed || url.isNullOrBlank()) return@setDownloadListener
                val resolved = UrlValidator.resolveAgainst(binding.vahanWebView.url, url)
                if (::engine.isInitialized &&
                    engine.tryConsumeReceiptDownload(resolved, mimeType, contentDisposition)
                ) {
                    return@setDownloadListener
                }
                handleStandaloneReceiptDownload(resolved, userAgent)
            }
        }
    }

    private fun isMainFrameErrorPending(portal: PortalTab): Boolean =
        if (portal == PortalTab.VAHAN) vahanMainFrameErrorPending else gpsBullMainFrameErrorPending

    private fun setMainFrameErrorPending(portal: PortalTab, pending: Boolean) {
        if (portal == PortalTab.VAHAN) {
            vahanMainFrameErrorPending = pending
        } else {
            gpsBullMainFrameErrorPending = pending
        }
    }

    private fun setMainFrameRetryCount(portal: PortalTab, count: Int) {
        if (portal == PortalTab.VAHAN) {
            vahanMainFrameRetryCount = count
        } else {
            gpsBullMainFrameRetryCount = count
        }
    }

    private fun isMainFrameRetryActive(portal: PortalTab): Boolean =
        if (portal == PortalTab.VAHAN) vahanRetryJob?.isActive == true else gpsBullRetryJob?.isActive == true

    private fun tryScheduleMainFrameAutoRetry(
        portal: PortalTab,
        webView: WebView?,
        failedUrl: String,
        description: String
    ): Boolean {
        val currentRetries = if (portal == PortalTab.VAHAN) vahanMainFrameRetryCount else gpsBullMainFrameRetryCount
        if (currentRetries >= MAX_MAIN_FRAME_RETRIES) return false

        val nextAttempt = currentRetries + 1
        setMainFrameRetryCount(portal, nextAttempt)

        val retryTarget = when {
            portal == PortalTab.VAHAN && UrlValidator.isTrustedVahanUrl(failedUrl) -> failedUrl
            portal == PortalTab.GPSBULL && UrlValidator.isTrustedGpsBullUrl(failedUrl) -> failedUrl
            portal == PortalTab.VAHAN -> VahanConstants.VAHAN_HOME_URL
            else -> VahanConstants.GPSBULL_OTA_SEND_URL
        }

        if (portal == PortalTab.VAHAN) {
            clearStaleVahanNodeCookiesIfUnauthenticated(retryTarget)
        }

        val backoffMs = NetworkResilience.retryDelayMs(currentRetries, baseMs = 1_500L, maxMs = 4_500L)
        if (portal == activePortal) {
            binding.webProgressBar.visibility = View.VISIBLE
            binding.tvBrowserStatus.text =
                "${portal.name}: $description — auto-retrying ($nextAttempt/$MAX_MAIN_FRAME_RETRIES)..."
        }
        logActivity("${portal.name} transient load error ($description) — auto-retry $nextAttempt/$MAX_MAIN_FRAME_RETRIES")

        val job = lifecycleScope.launch {
            delay(backoffMs)
            if (isFinishing || isDestroyed) return@launch
            val targetWv = webView ?: if (portal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
            targetWv.loadUrl(retryTarget)
        }
        if (portal == PortalTab.VAHAN) {
            vahanRetryJob?.cancel()
            vahanRetryJob = job
        } else {
            gpsBullRetryJob?.cancel()
            gpsBullRetryJob = job
        }
        return true
    }

    /**
     * Clears ONLY HAProxy sticky-node SERVERID* cookies when on an unauthenticated / login / expired
     * Vahan page so the next request routes to a healthy backend node (NEVER touches JSESSIONID!).
     */
    private fun clearStaleVahanNodeCookiesIfUnauthenticated(urlHint: String?) {
        val checkUrl = urlHint?.trim().orEmpty().ifBlank { binding.vahanWebView.url.orEmpty() }
        val isUnauthenticated = checkUrl.isBlank() ||
            AutomationEngine.isVahanSessionExpiredUrl(checkUrl) ||
            !checkUrl.contains("/vltdmaker/vahan/user/", ignoreCase = true)
        if (!isUnauthenticated) return

        runCatching {
            val cm = CookieManager.getInstance()
            val rawCookies = cm.getCookie(VahanConstants.VAHAN_LOGIN_URL)
            val staleNames = NetworkResilience.extractStaleServerIdCookieNames(rawCookies)
            if (staleNames.isNotEmpty()) {
                staleNames.forEach { name ->
                    cm.setCookie("https://vahan.parivahan.gov.in", "$name=; Max-Age=0; Path=/; Secure")
                    cm.setCookie("https://vahan.parivahan.gov.in/vltdmaker", "$name=; Max-Age=0; Path=/vltdmaker; Secure")
                }
                cm.flush()
            }
        }
    }

    private fun handleVahanAjaxTransportError(statusCode: Int, source: String, detail: String) {
        if (::engine.isInitialized) {
            engine.notifyVahanAjaxError(statusCode, detail)
        }
        val friendly = NetworkResilience.friendlyTransportErrorMessage(statusCode, detail)
        val now = System.currentTimeMillis()
        val isDebounced = (now - lastVahanAjaxNoticeMs) < AJAX_ERROR_DEBOUNCE_MS
        if (!isDebounced) {
            lastVahanAjaxNoticeMs = now
            logActivity("Vahan AJAX recovery (HTTP $statusCode/$source): $friendly")
        }

        val automationBusy = currentJob?.isActive == true
        if (activePortal == PortalTab.VAHAN) {
            binding.tvBrowserStatus.text = if (automationBusy) {
                "$friendly — automation retrying..."
            } else {
                "$friendly — loader cleared; retry action or tap Reload."
            }
        }
        if (automationBusy || isDebounced) return

        val curUrl = binding.vahanWebView.url.orEmpty()
        val isUnauthPage = curUrl.isBlank() || AutomationEngine.isVahanSessionExpiredUrl(curUrl)
        if (isUnauthPage) {
            clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
            if (NetworkResilience.isViewExpiredAlert(detail)) {
                if (now - lastVahanViewExpiredReloadMs > 30_000L) {
                    vahanViewExpiredReloadCount = 0
                }
                if (vahanViewExpiredReloadCount < 2) {
                    vahanViewExpiredReloadCount++
                    lastVahanViewExpiredReloadMs = now
                    Toast.makeText(
                        this,
                        "Vahan login token expired — refreshing page automatically...",
                        Toast.LENGTH_SHORT
                    ).show()
                    binding.vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
                    return
                }
            }
            Toast.makeText(
                this,
                "$friendly — switched server node. Tap button again or Reload.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(
                this,
                "$friendly — cleared stuck loader. Please try again.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun handlePortalLoadError(portal: PortalTab, description: String) {
        if (::engine.isInitialized) {
            engine.notifyPageError(portal, description)
        }
        if (portal == activePortal) {
            binding.webProgressBar.visibility = View.GONE
            binding.tvBrowserStatus.text = "${portal.name} load error: $description (tap Reload)"
        }
        if (portal == PortalTab.VAHAN) {
            binding.tvSessionBadge.text = "Vahan offline / error ($description)"
            binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_error))
        }
    }

    private fun destroyWebView(webView: WebView, removeBridge: Boolean) {
        runCatching {
            webView.stopLoading()
            if (removeBridge) {
                webView.removeJavascriptInterface(JS_BRIDGE_NAME)
            }
            webView.webViewClient = WebViewClient()
            webView.webChromeClient = null
            webView.setDownloadListener(null)
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
    }

    private fun handleDetectedReceiptUrl(
        popupUrl: String,
        mimeType: String? = null,
        contentDisposition: String? = null
    ) {
        val resolved = UrlValidator.resolveAgainst(binding.vahanWebView.url, popupUrl)
        if (::engine.isInitialized &&
            engine.tryConsumeReceiptDownload(resolved, mimeType, contentDisposition)
        ) {
            return
        }
        handleStandaloneReceiptDownload(resolved, binding.vahanWebView.settings.userAgentString)
    }

    private fun handleStandaloneReceiptDownload(resolvedUrl: String, userAgent: String?) {
        if (!UrlValidator.isTrustedVahanDownloadUrl(resolvedUrl)) {
            onStatus(
                "Blocked untrusted receipt download URL.",
                BannerSeverity.WARNING,
                isRunning = currentJob?.isActive == true
            )
            return
        }
        ensureLegacyStoragePermissionIfNeeded()
        val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
            .ifBlank { currentPrimaryVehicleNo() }
            .ifBlank { "RECEIPT" }
        val referer = binding.vahanWebView.url
        runExclusiveJob {
            onStatus("Downloading receipt PDF for $veh...", BannerSeverity.RUNNING, true)
            storage.downloadAndRenameReceiptPdf(resolvedUrl, userAgent, veh, refererUrl = referer)
                .onSuccess { entry ->
                    onReceiptPdfSaved(entry)
                    onStatus("Saved: ${entry.publicLocation}", BannerSeverity.SUCCESS, false)
                }
                .onFailure { ex ->
                    onStatus("Download failed: ${ex.message}", BannerSeverity.ERROR, false)
                }
        }
    }

    private fun isVahanLoggedInUrl(url: String): Boolean =
        url.isNotBlank() &&
            UrlValidator.isTrustedVahanUrl(url) &&
            url.contains("/vltdmaker/vahan/user/", ignoreCase = true) &&
            VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.none { url.contains(it, ignoreCase = true) }

    private fun updateVahanSessionBadge(url: String) {
        val explicitExpired = url.isNotBlank() &&
            VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any { url.contains(it, ignoreCase = true) }
        val expired = url.isBlank() ||
            !UrlValidator.isTrustedVahanUrl(url) ||
            explicitExpired
        when {
            expired -> {
                if (explicitExpired && VahanSessionKeepAliveState.snapshot.running) {
                    VahanSessionKeepAliveService.stop(applicationContext)
                }
                binding.tvSessionBadge.text = getString(R.string.session_badge_default)
                binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_warning))
            }
            url.contains("/vltdmaker/vahan/user/", ignoreCase = true) -> {
                VahanSessionKeepAliveState.recordForegroundActivity()
                if (prefs.keepAliveEnabled) {
                    ensureKeepAliveServiceRunning()
                }
                val snap = VahanSessionKeepAliveState.snapshot
                val pingSuffix = if (prefs.keepAliveEnabled) {
                    val t = if (snap.lastPingOkMs > 0L) {
                        SimpleDateFormat("hh:mm a", Locale.US).format(Date(snap.lastPingOkMs))
                    } else {
                        "ON"
                    }
                    " • All-Day Keep-Alive ($t)"
                } else {
                    " • Ready for automation"
                }
                binding.tvSessionBadge.text = "Vahan Active$pingSuffix"
                binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_success))
            }
            else -> {
                binding.tvSessionBadge.text = "Loading Vahan portal..."
                binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))
            }
        }
    }

    private fun ensureKeepAliveServiceRunning() {
        if (!prefs.keepAliveEnabled) return
        requestNotificationPermissionIfNeeded()
        val ua = if (::binding.isInitialized) {
            NetworkResilience.sanitizeWebViewUserAgent(binding.vahanWebView.settings.userAgentString)
        } else {
            VahanSessionKeepAliveState.cachedUserAgent
        }
        VahanSessionKeepAliveService.start(applicationContext, ua)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notificationPermissionRequested) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionRequested = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun renderKeepAliveStatus(snap: KeepAliveSnapshot) {
        if (!::binding.isInitialized) return
        val timeText = if (snap.lastPingOkMs > 0L) {
            SimpleDateFormat("hh:mm a", Locale.US).format(Date(snap.lastPingOkMs))
        } else {
            "—"
        }
        binding.tvKeepAliveStatus.text = when {
            !prefs.keepAliveEnabled -> "All-Day Keep-Alive: Disabled"
            snap.running && snap.sessionAlive ->
                "All-Day Keep-Alive: Active ✓ • Last ping $timeText (${snap.successfulPings} OK)"
            snap.running ->
                "All-Day Keep-Alive: Active (${snap.lastDetail.ifBlank { "monitoring" }})"
            snap.lastDetail.isNotBlank() && !snap.sessionAlive && snap.lastPingOkMs > 0L ->
                "Session ended: ${snap.lastDetail}"
            else -> getString(R.string.keep_alive_status_default)
        }
        binding.tvKeepAliveStatus.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    snap.running && snap.sessionAlive -> R.color.vltd_success
                    snap.running -> R.color.vltd_warning
                    else -> R.color.vltd_muted
                }
            )
        )

        val curUrl = binding.vahanWebView.url.orEmpty()
        if (isVahanLoggedInUrl(curUrl) && snap.sessionAlive) {
            val badgeSuffix = if (prefs.keepAliveEnabled && snap.lastPingOkMs > 0L) {
                " • All-Day Keep-Alive ($timeText)"
            } else {
                " • Ready for automation"
            }
            binding.tvSessionBadge.text = "Vahan Active$badgeSuffix"
            binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_success))
        }
    }

    private fun triggerImmediateNativeKeepAlive(quiet: Boolean) {
        val ua = NetworkResilience.sanitizeWebViewUserAgent(binding.vahanWebView.settings.userAgentString)
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { VahanKeepAliveClient.ping(ua) }
            runUiIfAlive {
                when (res.outcome) {
                    KeepAliveOutcome.ALIVE -> {
                        lastKeepAliveMs = System.currentTimeMillis()
                        VahanSessionKeepAliveState.update {
                            it.copy(
                                sessionAlive = true,
                                lastPingOkMs = lastKeepAliveMs,
                                successfulPings = it.successfulPings + 1,
                                consecutiveErrors = 0,
                                lastDetail = res.detail
                            )
                        }
                        if (prefs.keepAliveEnabled) {
                            ensureKeepAliveServiceRunning()
                        }
                        updateVahanSessionBadge(binding.vahanWebView.url.orEmpty())
                        if (!quiet) {
                            Toast.makeText(
                                this@MainActivity,
                                "Vahan session active & all-day keep-alive ON ✓",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    KeepAliveOutcome.EXPIRED, KeepAliveOutcome.NO_SESSION -> {
                        VahanSessionKeepAliveService.stop(applicationContext)
                        VahanSessionKeepAliveState.markSessionExpired(res.detail)
                        updateVahanSessionBadge(VahanConstants.VAHAN_LOGIN_URL)
                        if (!quiet) {
                            onStatus(
                                "Vahan login required — tap Open Browser to sign in & solve CAPTCHA.",
                                BannerSeverity.WARNING,
                                isRunning = currentJob?.isActive == true
                            )
                        } else {
                            showPersistentAlert(
                                "Vahan Session Expired",
                                "Please log in & solve CAPTCHA in Browser tab (your form data is saved).",
                                isError = false
                            )
                        }
                    }

                    KeepAliveOutcome.TRANSIENT_ERROR, KeepAliveOutcome.AUTH_CHALLENGE -> {
                        if (!quiet) {
                            Toast.makeText(
                                this@MainActivity,
                                "Parivahan busy (${res.detail}) — session kept, auto-retrying.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }
    }

    private fun updateBrowserStatusText(portal: PortalTab, url: String) {
        if (portal != activePortal) return
        binding.tvBrowserStatus.text = when (portal) {
            PortalTab.VAHAN -> when {
                VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any { url.contains(it, true) } ->
                    "Vahan: Please log in & solve CAPTCHA, then tap Go Automate."
                url.contains("sldfittingDetails.xhtml", true) ->
                    "Vahan: Add/Remove VLTD (Review details, then tap Save / Close manually)"
                url.contains("vltdactivation.xhtml", true) ->
                    "Vahan: VLTD Activation status"
                url.contains("fitmentReceipt.xhtml", true) ->
                    "Vahan: Fitment Receipts"
                url.contains("uploadretrofitmentletter.xhtml", true) ->
                    "Vahan: Upload Fitment Letter"
                else -> "Vahan Portal active • Both sessions preserved."
            }
            PortalTab.GPSBULL -> "GPSBull OTA Portal • /ota/send ready"
        }
    }

    // ==================== TOOLBAR, BOTTOM NAV & ALERT BANNER ====================

    private fun setupToolbarAndNavigation() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_saved_files -> {
                    showSavedFilesDialog()
                    true
                }
                R.id.action_check_updates -> {
                    checkForAppUpdates(manual = true)
                    true
                }
                else -> false
            }
        }

        binding.btnDismissAlert.setOnClickListener {
            binding.persistentAlertBanner.visibility = View.GONE
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            if (isSyncingBottomNav) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.nav_automation -> {
                    showMainTab(MainTab.AUTOMATION, syncBottomNav = false)
                    true
                }
                R.id.nav_browser -> {
                    // Always return Browser tab to Vahan when user opens it manually
                    if (currentJob?.isActive != true && activePortal != PortalTab.VAHAN) {
                        switchPortalInternal(PortalTab.VAHAN)
                    }
                    showMainTab(MainTab.BROWSER, syncBottomNav = false)
                    true
                }
                R.id.nav_settings -> {
                    showMainTab(MainTab.SETTINGS, syncBottomNav = false)
                    true
                }
                else -> false
            }
        }

        binding.toggleWorkflowMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            binding.sectionAddVltd.visibility = if (checkedId == R.id.btnModeAddVltd) View.VISIBLE else View.GONE
            binding.sectionActivation.visibility = if (checkedId == R.id.btnModeActivation) View.VISIBLE else View.GONE
            binding.sectionReceipt.visibility = if (checkedId == R.id.btnModeReceipt) View.VISIBLE else View.GONE
        }
    }

    private enum class MainTab { AUTOMATION, BROWSER, SETTINGS }

    private fun showMainTab(tab: MainTab, syncBottomNav: Boolean = true) {
        // Keep Browser tab INVISIBLE (not GONE) so WebViews stay live and measurable for screenshots
        binding.tabAutomation.visibility = if (tab == MainTab.AUTOMATION) View.VISIBLE else View.GONE
        binding.tabBrowser.visibility = if (tab == MainTab.BROWSER) View.VISIBLE else View.INVISIBLE
        binding.tabSettings.visibility = if (tab == MainTab.SETTINGS) View.VISIBLE else View.GONE
        updateBrowserImeFocusMode(isImeVisible)

        if (syncBottomNav) {
            val desiredNavId = when (tab) {
                MainTab.AUTOMATION -> R.id.nav_automation
                MainTab.BROWSER -> R.id.nav_browser
                MainTab.SETTINGS -> R.id.nav_settings
            }
            if (binding.bottomNav.selectedItemId != desiredNavId) {
                isSyncingBottomNav = true
                try {
                    binding.bottomNav.selectedItemId = desiredNavId
                } finally {
                    isSyncingBottomNav = false
                }
            }
        }
    }

    private fun openBrowserPortal(portal: PortalTab) {
        switchPortalInternal(portal)
        showMainTab(MainTab.BROWSER, syncBottomNav = true)
    }

    private fun switchPortalInternal(tab: PortalTab) {
        activePortal = tab
        binding.vahanWebView.visibility = if (tab == PortalTab.VAHAN) View.VISIBLE else View.INVISIBLE
        binding.gpsBullWebView.visibility = if (tab == PortalTab.GPSBULL) View.VISIBLE else View.INVISIBLE

        val activeWv = if (tab == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
        val prog = activeWv.progress
        binding.webProgressBar.progress = prog
        binding.webProgressBar.visibility = if (prog in 1..99) View.VISIBLE else View.GONE

        updateBrowserStatusText(tab, activeWv.url.orEmpty())
    }

    private fun showPersistentAlert(title: String, body: String, isError: Boolean = true) {
        val strokeColor = ContextCompat.getColor(this, if (isError) R.color.vltd_error else R.color.vltd_warning)
        val bgColor = ContextCompat.getColor(this, if (isError) R.color.vltd_error_bg else R.color.vltd_warning_bg)
        binding.persistentAlertBanner.setCardBackgroundColor(bgColor)
        binding.persistentAlertBanner.strokeColor = strokeColor
        binding.tvPersistentAlertTitle.setTextColor(strokeColor)
        binding.btnDismissAlert.setTextColor(strokeColor)
        binding.tvPersistentAlertTitle.text = title
        binding.tvPersistentAlertBody.text = body
        binding.tvPersistentAlertBody.scrollTo(0, 0)
        binding.persistentAlertBanner.visibility = View.VISIBLE
    }

    // ==================== PORTAL SESSION CARD ====================

    private fun setupSessionCard() {
        // Always open Vahan when user taps Open Browser
        binding.btnOpenLoginBrowser.setOnClickListener { openBrowserPortal(PortalTab.VAHAN) }

        binding.btnVerifySession.setOnClickListener {
            val url = binding.vahanWebView.url.orEmpty()
            updateVahanSessionBadge(url)
            if (currentJob?.isActive == true) {
                Toast.makeText(this, "Automation is running — session active.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!VahanKeepAliveClient.hasSessionCookie() && !isVahanLoggedInUrl(url)) {
                onStatus(
                    "Vahan login required — tap Open Browser to sign in & solve CAPTCHA.",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
                return@setOnClickListener
            }
            Toast.makeText(this, "Verifying Vahan session...", Toast.LENGTH_SHORT).show()
            triggerImmediateNativeKeepAlive(quiet = false)
        }

        binding.btnStopAutomation.setOnClickListener { stopRunningAutomation() }

        binding.switchAutoOpenBrowser.isChecked = prefs.autoCollapsePanel
        binding.switchAutoOpenBrowser.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoCollapsePanel = isChecked
        }
    }

    private fun stopRunningAutomation() {
        currentJob?.cancel()
        currentJob = null
        onStatus("Automation stopped by user.", BannerSeverity.WARNING, isRunning = false)
    }

    private fun setRunningButtonsVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.btnStopAutomation.visibility = vis
        binding.btnBrowserStop.visibility = vis
    }

    // ==================== SECTION 1: ADD NEW VLTD ====================

    private fun setupAddVltdSection() {
        val stateAdapter = SubstringSelectAdapter(this, VahanConstants.INDIAN_STATES) { selectedStateLabel }
        binding.actvState.threshold = 1
        binding.actvState.setAdapter(stateAdapter)
        withProgrammaticUpdate {
            binding.actvState.setText(VahanConstants.DEFAULT_VAHAN_STATE_LABEL, false)
        }
        binding.actvState.setOnClickListener {
            binding.actvState.post { if (!isFinishing && !isDestroyed) binding.actvState.showDropDown() }
        }
        binding.actvState.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                binding.actvState.post { if (!isFinishing && !isDestroyed) binding.actvState.showDropDown() }
            }
        }
        binding.actvState.setOnItemClickListener { _, _, position, _ ->
            val opt = stateAdapter.getItem(position) ?: return@setOnItemClickListener
            selectedStateCode = opt.code
            selectedStateLabel = opt.label
            withProgrammaticUpdate {
                binding.actvState.setText(opt.label, false)
            }
            bindRtoAdapterForState(opt.code, resetSelection = true)
            updateParsedPreview()
        }
        binding.actvState.addTextChangedListener(simpleAfterTextChanged { raw ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val trimmed = raw.trim()
            if (trimmed.equals(selectedStateLabel, ignoreCase = true)) return@simpleAfterTextChanged
            val exact = VahanConstants.INDIAN_STATES.firstOrNull {
                it.label.equals(trimmed, ignoreCase = true) || it.code.equals(trimmed, ignoreCase = true)
            }
            if (exact != null) {
                selectedStateCode = exact.code
                selectedStateLabel = exact.label
                bindRtoAdapterForState(exact.code, resetSelection = true)
            } else {
                selectedStateCode = ""
                selectedStateLabel = ""
            }
            updateParsedPreview()
        })

        bindRtoAdapterForState(selectedStateCode, resetSelection = false)

        binding.btnPasteDetails.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (clip.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsed = WhatsAppDetailsParser.parseDeviceMessage(clip)
            val isStructuredBlock = clip.contains('\n') || clip.contains('\r') ||
                clip.contains(':') || parsed.imei.isNotBlank() || parsed.iccid.isNotBlank()
            if (isStructuredBlock) {
                withProgrammaticUpdate {
                    binding.etRawDetails.setText(clip)
                }
                parseAndBindWhatsAppText(clip, isExplicitPaste = true)
            } else {
                // Direct single Vahan Serial Number paste — populate serial directly without requiring a *Details* block
                val directSerial = parsed.vahanSerial.ifBlank {
                    WhatsAppDetailsParser.normalizeDirectVahanSerial(clip)
                }
                withProgrammaticUpdate {
                    binding.etRawDetails.setText("")
                    binding.etVahanSerial.setText(directSerial)
                    if (lastKnownVahanSerial.isNotBlank() && directSerial != lastKnownVahanSerial) {
                        binding.etActImei.setText("")
                        binding.etActvCode.setText("")
                    }
                    lastKnownVahanSerial = directSerial
                }
                updateParsedPreview()
            }
        }

        binding.btnClearDetails.setOnClickListener {
            lastKnownVahanSerial = ""
            withProgrammaticUpdate {
                binding.etRawDetails.setText("")
                binding.etVahanSerial.setText("")
                binding.etActImei.setText("")
                binding.etActvCode.setText("")
            }
            updateParsedPreview()
        }

        binding.etRawDetails.addTextChangedListener(simpleAfterTextChanged { text ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            if (text.isNotBlank()) {
                parseAndBindWhatsAppText(text, isExplicitPaste = false)
            } else {
                updateParsedPreview()
            }
        })

        binding.etVahanSerial.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            // If user long-pressed Paste with a full *Details* block or "Vahan: ..." inside the serial field, auto-clean it
            if (txt.contains('\n') || txt.contains('\r') || txt.contains(':')) {
                val parsed = WhatsAppDetailsParser.parseDeviceMessage(txt)
                val clean = parsed.vahanSerial.ifBlank { WhatsAppDetailsParser.normalizeDirectVahanSerial(txt) }
                if (clean.isNotBlank() && clean != txt.trim()) {
                    withProgrammaticUpdate {
                        binding.etVahanSerial.setText(clean)
                        binding.etVahanSerial.setSelection(clean.length)
                        if (parsed.imei.isNotBlank()) {
                            binding.etActImei.setText(parsed.imei.take(15))
                        }
                        if (lastKnownVahanSerial.isNotBlank() && clean != lastKnownVahanSerial) {
                            binding.etActvCode.setText("")
                        }
                    }
                    lastKnownVahanSerial = clean
                    updateParsedPreview(if (parsed.imei.isNotBlank() || parsed.iccid.isNotBlank()) parsed else null)
                    return@simpleAfterTextChanged
                }
            }
            val cleaned = WhatsAppDetailsParser.normalizeDirectVahanSerial(txt)
            if (cleaned.isNotBlank() && lastKnownVahanSerial.isNotBlank() && cleaned != lastKnownVahanSerial) {
                val rawParsed = WhatsAppDetailsParser.parseDeviceMessage(binding.etRawDetails.text?.toString().orEmpty())
                withProgrammaticUpdate {
                    binding.etActvCode.setText("")
                    // Clear stale IMEI copied from an older *Details* block when user switches to a different direct serial
                    if (rawParsed.vahanSerial.isNotBlank() &&
                        !rawParsed.vahanSerial.equals(cleaned, ignoreCase = true) &&
                        rawParsed.imei.isNotBlank() &&
                        binding.etActImei.text?.toString()?.trim() == rawParsed.imei.take(15)
                    ) {
                        binding.etActImei.setText("")
                    }
                }
            }
            lastKnownVahanSerial = cleaned
            updateParsedPreview()
        })

        binding.btnVehiclePaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val cleaned = clip.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
            if (cleaned.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (binding.btnNewVehicle.isChecked) {
                binding.etChassisNo.setText(cleaned.take(30))
            } else {
                binding.etOldRegNo.setText(cleaned.take(15))
            }
        }

        binding.btnVehicleClear.setOnClickListener {
            withProgrammaticUpdate {
                binding.etOldRegNo.setText("")
                binding.etChassisNo.setText("")
                binding.etEngineLast5.setText("")
                binding.etActVehicleNo.setText("")
                binding.etReceiptVehicleNo.setText("")
            }
            updateParsedPreview()
        }

        binding.regTypeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isNew = checkedId == R.id.btnNewVehicle
            binding.layoutOldVehicle.visibility = if (isNew) View.GONE else View.VISIBLE
            binding.layoutNewVehicle.visibility = if (isNew) View.VISIBLE else View.GONE
            updateParsedPreview()
        }

        binding.etOldRegNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            if (binding.btnOldVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase().replace(Regex("[^A-Z0-9]"), ""))
            }
            updateParsedPreview()
        })
        binding.etChassisNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            if (binding.btnNewVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase().replace(Regex("[^A-Z0-9]"), ""))
            }
            updateParsedPreview()
        })
        binding.etEngineLast5.addTextChangedListener(simpleAfterTextChanged {
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            updateParsedPreview()
        })

        binding.btnRunAddVltd.setOnClickListener {
            var serial = WhatsAppDetailsParser.normalizeDirectVahanSerial(
                binding.etVahanSerial.text?.toString().orEmpty()
            )
            if (serial.isBlank()) {
                val fallbackRaw = binding.etRawDetails.text?.toString().orEmpty()
                if (fallbackRaw.isNotBlank()) {
                    serial = WhatsAppDetailsParser.parseDeviceMessage(fallbackRaw).vahanSerial
                        .ifBlank { WhatsAppDetailsParser.normalizeDirectVahanSerial(fallbackRaw) }
                    if (serial.isNotBlank()) {
                        withProgrammaticUpdate {
                            binding.etVahanSerial.setText(serial)
                            lastKnownVahanSerial = serial
                        }
                        updateParsedPreview()
                    }
                }
            }
            if (serial.isBlank()) {
                onStatus("Enter Vahan Serial Number or paste Details block first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            val isNew = binding.btnNewVehicle.isChecked
            val effectiveState = selectedStateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
            val input = AddVltdInput(
                vahanSerial = serial,
                regType = if (isNew) RegistrationType.NEW_VEHICLE else RegistrationType.OLD_VEHICLE,
                oldRegNo = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase(),
                chassisNo = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase(),
                engineLast5 = binding.etEngineLast5.text?.toString().orEmpty().trim().uppercase(),
                stateCode = effectiveState,
                rtoCode = if (effectiveState == "GJ") selectedRtoCode else ""
            )
            ensureLegacyStoragePermissionIfNeeded()
            saveDraftInputs()
            runExclusiveJob { engine.runAddNewVltd(input) }
        }

        binding.btnCaptureScreenshot.setOnClickListener {
            capturePortalScreenshot(PortalTab.VAHAN)
        }
    }

    private fun capturePortalScreenshot(portal: PortalTab) {
        ensureLegacyStoragePermissionIfNeeded()
        val wv = if (portal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
        val tag = binding.etVahanSerial.text?.toString().orEmpty()
            .ifBlank { currentPrimaryVehicleNo() }
            .ifBlank { portal.name }
        lifecycleScope.launch {
            val result = try {
                Result.success(
                    storage.captureWebViewErrorScreenshot(
                        webView = wv,
                        tag = tag,
                        window = onRequestScreenshotWindow()
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            runUiIfAlive {
                result.onSuccess { entry ->
                    Toast.makeText(this@MainActivity, "Saved: ${entry.publicLocation}", Toast.LENGTH_LONG).show()
                    onStatus(
                        "Screenshot saved (${portal.name}): ${entry.publicLocation}",
                        BannerSeverity.SUCCESS,
                        isRunning = currentJob?.isActive == true
                    )
                }.onFailure { ex ->
                    onStatus(
                        "Screenshot failed: ${ex.message ?: ex.javaClass.simpleName}",
                        BannerSeverity.ERROR,
                        isRunning = currentJob?.isActive == true
                    )
                }
            }
        }
    }

    private fun bindRtoAdapterForState(stateCode: String, resetSelection: Boolean) {
        val items = if (stateCode == "GJ") {
            VahanConstants.GUJARAT_RTOS
        } else {
            listOf(SelectOption("", "-- Select RTO on Vahan page --"))
        }
        if (resetSelection) {
            selectedRtoCode = ""
            selectedRtoLabel = ""
            withProgrammaticUpdate {
                binding.actvRto.setText("", false)
            }
        }
        val rtoAdapter = SubstringSelectAdapter(this, items) { selectedRtoLabel }
        binding.actvRto.threshold = 1
        binding.actvRto.setAdapter(rtoAdapter)
        binding.actvRto.setOnClickListener {
            binding.actvRto.post { if (!isFinishing && !isDestroyed) binding.actvRto.showDropDown() }
        }
        binding.actvRto.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                binding.actvRto.post { if (!isFinishing && !isDestroyed) binding.actvRto.showDropDown() }
            }
        }
        binding.actvRto.setOnItemClickListener { _, _, position, _ ->
            val opt = rtoAdapter.getItem(position) ?: return@setOnItemClickListener
            selectedRtoCode = opt.code
            selectedRtoLabel = if (opt.code.isNotBlank()) opt.label else ""
            withProgrammaticUpdate {
                binding.actvRto.setText(if (opt.code.isNotBlank()) opt.label else "", false)
            }
            updateParsedPreview()
        }
        if (binding.actvRto.getTag(R.id.actvRto) == null) {
            binding.actvRto.setTag(R.id.actvRto, true)
            binding.actvRto.addTextChangedListener(simpleAfterTextChanged { raw ->
                if (isProgrammaticUpdate) return@simpleAfterTextChanged
                val trimmed = raw.trim()
                if (trimmed.equals(selectedRtoLabel, ignoreCase = true)) return@simpleAfterTextChanged
                val exact = if (selectedStateCode == "GJ") {
                    VahanConstants.GUJARAT_RTOS.firstOrNull {
                        it.code.isNotBlank() && it.label.equals(trimmed, ignoreCase = true)
                    }
                } else {
                    null
                }
                if (exact != null) {
                    selectedRtoCode = exact.code
                    selectedRtoLabel = exact.label
                } else {
                    selectedRtoCode = ""
                    selectedRtoLabel = ""
                }
                updateParsedPreview()
            })
        }
    }

    private fun parseAndBindWhatsAppText(raw: String, isExplicitPaste: Boolean) {
        val parsed = WhatsAppDetailsParser.parseDeviceMessage(raw)
        val prevSerial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase()
        val prevImei = binding.etActImei.text?.toString().orEmpty().trim()
        val serialChanged = parsed.vahanSerial.isNotBlank() && parsed.vahanSerial != prevSerial
        val imeiChanged = parsed.imei.isNotBlank() && parsed.imei.take(15) != prevImei

        withProgrammaticUpdate {
            if (parsed.vahanSerial.isNotBlank() && prevSerial != parsed.vahanSerial) {
                binding.etVahanSerial.setText(parsed.vahanSerial)
                lastKnownVahanSerial = parsed.vahanSerial
            }
            if (parsed.imei.isNotBlank()) {
                if (isExplicitPaste || serialChanged || imeiChanged || prevImei.isBlank()) {
                    binding.etActImei.setText(parsed.imei.take(15))
                }
            }
            if (serialChanged || imeiChanged) {
                binding.etActvCode.setText("")
            }
        }
        updateParsedPreview(parsed)
    }

    private fun updateParsedPreview(preParsed: ParsedDeviceDetails? = null) {
        val parsed = preParsed
            ?: WhatsAppDetailsParser.parseDeviceMessage(binding.etRawDetails.text?.toString().orEmpty())
        val serial = WhatsAppDetailsParser.normalizeDirectVahanSerial(
            binding.etVahanSerial.text?.toString().orEmpty()
        )
        val parsedMatchesSerial = parsed.vahanSerial.isBlank() ||
            serial.isBlank() ||
            parsed.vahanSerial.equals(serial, ignoreCase = true)
        val isNew = binding.btnNewVehicle.isChecked
        val effectiveState = selectedStateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
        val stateDisplay = VahanConstants.findStateLabel(effectiveState).ifBlank { effectiveState }
        val rtoLabel = if (effectiveState == "GJ") {
            VahanConstants.GUJARAT_RTOS
                .firstOrNull { it.code == selectedRtoCode && it.code.isNotBlank() }?.label ?: "(select RTO)"
        } else {
            "(select on Vahan page)"
        }

        val lines = mutableListOf(
            "Maker    : ${VahanConstants.MAKER_TRIPPLE7BULL_LABEL}",
            "Model    : ${VahanConstants.MODEL_GPSBULL_4G_LABEL}",
            "Provider : ${VahanConstants.PROVIDER_GROWSPACE_LABEL}",
            "Serial   : ${serial.ifBlank { "(enter serial or paste details)" }}"
        )
        if (parsedMatchesSerial && parsed.imei.isNotBlank()) lines.add("IMEI     : ${parsed.imei}")
        if (parsedMatchesSerial && parsed.iccid.isNotBlank()) lines.add("ICCID    : ${parsed.iccid}")
        if (isNew) {
            val ch = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase()
            val eng = binding.etEngineLast5.text?.toString().orEmpty().trim().uppercase()
            lines.add("Vehicle  : New | Chassis: ${ch.ifBlank { "-" }} | Eng5: ${eng.ifBlank { "-" }}")
            lines.add("State/RTO: $stateDisplay / $rtoLabel")
        } else {
            val reg = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase()
            lines.add("Vehicle  : Old | Reg: ${reg.ifBlank { "(enter Reg No)" }}")
        }
        binding.tvParsedPreview.text = lines.joinToString("\n")
    }

    // ==================== SECTION 2: VLTD ACTIVATION & OTA ====================

    private fun setupActivationSection() {
        binding.btnActVehiclePaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val cleaned = clip.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
            if (cleaned.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val veh = cleaned.take(30)
            withProgrammaticUpdate {
                binding.etActVehicleNo.setText(veh)
                binding.etReceiptVehicleNo.setText(veh)
            }
            saveDraftInputs()
        }

        binding.btnActClearAll.setOnClickListener {
            withProgrammaticUpdate {
                binding.etActVehicleNo.setText("")
                binding.etActImei.setText("")
                binding.etActvCode.setText("")
                binding.etCustomerName.setText("")
                binding.etCustomerMobile.setText("")
            }
            resetActivationStatusChips()
            saveDraftInputs()
        }

        binding.etActVehicleNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val cleaned = txt.trim().uppercase()
            if (cleaned.isNotBlank() && binding.etReceiptVehicleNo.text?.toString()?.trim().orEmpty() != cleaned) {
                withProgrammaticUpdate {
                    binding.etReceiptVehicleNo.setText(cleaned)
                }
            }
        })

        binding.btnCheckStatus.setOnClickListener {
            val veh = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase()
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            saveDraftInputs()
            runExclusiveJob { engine.checkActivationStatus(veh) }
        }

        binding.btnRunEsimOta.setOnClickListener {
            val veh = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase()
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            val imei = binding.etActImei.text?.toString().orEmpty().trim()
            val actv = binding.etActvCode.text?.toString().orEmpty().trim()
            val custName = binding.etCustomerName.text?.toString().orEmpty().trim()
            val custMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
            val autoPoll = binding.switchAutoMonitor.isChecked
            saveDraftInputs()
            runExclusiveJob {
                engine.runEsimAndOtaFlow(veh, imei, actv, custName, custMobile, autoPoll)
            }
        }

        binding.btnFillFinalActivation.setOnClickListener {
            val custName = binding.etCustomerName.text?.toString().orEmpty().trim()
            val custMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
            saveDraftInputs()
            runExclusiveJob { engine.fillFinalActivationDetails(custName, custMobile) }
        }
    }

    // ==================== SECTION 3: RECEIPT & UPLOAD LETTER ====================

    private fun setupReceiptSection() {
        binding.btnPickPdf.setOnClickListener {
            ensureLegacyStoragePermissionIfNeeded()
            pickPdfLauncher.launch(arrayOf("application/pdf"))
        }

        binding.btnOpenFilesFromReceipt.setOnClickListener { showSavedFilesDialog() }

        binding.btnDownloadReceipt.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase()
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            ensureLegacyStoragePermissionIfNeeded()
            saveDraftInputs()
            runExclusiveJob { engine.downloadAndRenameFitmentReceipt(veh) }
        }

        binding.btnUploadLetter.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase()
            val pdf = selectedPdfFile
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            if (pdf == null) {
                onStatus("Download Fitment Receipt or tap Pick PDF first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            saveDraftInputs()
            runExclusiveJob {
                val valid = withContext(Dispatchers.IO) { storage.isValidReceiptFile(pdf) }
                if (!valid) {
                    onStatus("Download Fitment Receipt or tap Pick PDF first.", BannerSeverity.WARNING, false)
                    return@runExclusiveJob
                }
                engine.uploadFitmentLetter(veh, pdf)
            }
        }

        binding.btnFullReceiptAndUpload.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase()
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            ensureLegacyStoragePermissionIfNeeded()
            saveDraftInputs()
            runExclusiveJob { engine.runFullReceiptAndUpload(veh) }
        }
    }

    // ==================== TAB 2: BUILT-IN BROWSER CONTROLS ====================

    private fun setupBrowserControls() {
        binding.btnBrowserStop.setOnClickListener { stopRunningAutomation() }

        binding.btnBrowserLogin.setOnClickListener {
            vahanRetryJob?.cancel()
            vahanMainFrameRetryCount = 0
            switchPortalInternal(PortalTab.VAHAN)
            val curUrl = binding.vahanWebView.url.orEmpty()
            if (curUrl.contains("welcome.xhtml", ignoreCase = true) && UrlValidator.isTrustedVahanUrl(curUrl)) {
                if (prefs.hasVahanLogin()) {
                    autoFillVahanLoginOnPage(showToast = true)
                } else {
                    showQuickSaveVahanLoginDialog()
                }
            } else {
                clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
                binding.vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
            }
        }
        binding.btnBrowserReload.setOnClickListener {
            if (activePortal == PortalTab.VAHAN) {
                vahanRetryJob?.cancel()
                vahanMainFrameRetryCount = 0
                val curUrl = binding.vahanWebView.url.orEmpty()
                if (vahanMainFrameErrorPending || curUrl.isBlank() || AutomationEngine.isVahanSessionExpiredUrl(curUrl)) {
                    clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
                }
                if (curUrl.isBlank() ||
                    curUrl.equals("about:blank", ignoreCase = true) ||
                    curUrl.contains("sessionExpire", ignoreCase = true)
                ) {
                    binding.vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
                } else {
                    binding.vahanWebView.reload()
                }
            } else {
                gpsBullRetryJob?.cancel()
                gpsBullMainFrameRetryCount = 0
                val curUrl = binding.gpsBullWebView.url.orEmpty()
                if (curUrl.isBlank() || curUrl.equals("about:blank", ignoreCase = true)) {
                    binding.gpsBullWebView.loadUrl(VahanConstants.GPSBULL_OTA_SEND_URL)
                } else {
                    binding.gpsBullWebView.reload()
                }
            }
        }
        binding.btnBrowserShot.setOnClickListener {
            capturePortalScreenshot(activePortal)
        }
        binding.btnBackToAutomation.setOnClickListener {
            if (currentJob?.isActive != true && activePortal != PortalTab.VAHAN) {
                switchPortalInternal(PortalTab.VAHAN)
            }
            showMainTab(MainTab.AUTOMATION, syncBottomNav = true)
        }
    }

    private fun autoFillVahanLoginOnPage(showToast: Boolean) {
        if (!prefs.hasVahanLogin()) return
        val curUrl = binding.vahanWebView.url.orEmpty()
        if (!UrlValidator.isTrustedVahanUrl(curUrl) || !curUrl.contains("welcome.xhtml", ignoreCase = true)) {
            return
        }
        binding.vahanWebView.evaluateJavascript(
            AutomationScripts.vahanAutoFillLoginJs(prefs.vahanUsername, prefs.vahanPassword)
        ) { raw ->
            val res = AutomationEngine.unquoteEvalResult(raw)
            runUiIfAlive {
                if (res == "FILLED" || res == "ALREADY_FILLED") {
                    binding.tvBrowserStatus.text = "Vahan: ID & Password filled — enter CAPTCHA & tap Login."
                    if (showToast) {
                        Toast.makeText(
                            this,
                            "User ID & Password auto-filled! Enter CAPTCHA & tap Login.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun showQuickSaveVahanLoginDialog() {
        val dlgBinding = DialogVahanLoginBinding.inflate(layoutInflater)
        dlgBinding.etDialogVahanUser.setText(prefs.vahanUsername)
        val dlg = MaterialAlertDialogBuilder(this)
            .setView(dlgBinding.root)
            .setPositiveButton("Save & Auto-Fill") { _, _ ->
                val user = dlgBinding.etDialogVahanUser.text?.toString().orEmpty().trim()
                val pass = dlgBinding.etDialogVahanPass.text?.toString().orEmpty()
                if (user.isBlank() || pass.isBlank()) {
                    Toast.makeText(this, "Enter both Vahan User ID and Password", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                prefs.vahanUsername = user
                prefs.vahanPassword = pass
                binding.etVahanUser.setText(user)
                binding.etVahanPass.setText("")
                updateVahanLoginStatus()
                logActivity("Saved Vahan portal login (encrypted).")
                autoFillVahanLoginOnPage(showToast = true)
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dlg)
    }

    // ==================== TAB 3: SETTINGS, UPDATES & ACTIVITY LOG ====================

    private fun setupSettingsTab() {
        binding.tvAppVersion.text = "App Updates (v${BuildConfig.VERSION_NAME} • Build ${BuildConfig.VERSION_CODE})"

        // Never pre-populate stored secret tokens/passwords into EditTexts
        binding.etGithubToken.setText("")
        updateGithubTokenUi()

        binding.btnClearGithubToken.setOnClickListener {
            prefs.clearGithubToken()
            binding.etGithubToken.setText("")
            updateGithubTokenUi()
            logActivity("Cleared stored GitHub update token.")
            Toast.makeText(this, "GitHub token cleared", Toast.LENGTH_SHORT).show()
        }

        binding.switchAutoCheckUpdates.isChecked = prefs.autoCheckUpdates
        binding.switchAutoCheckUpdates.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoCheckUpdates = isChecked
        }

        binding.btnCheckUpdates.setOnClickListener {
            persistEnteredGithubTokenIfProvided()
            checkForAppUpdates(manual = true)
        }
        binding.btnOpenReleases.setOnClickListener {
            openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
        }

        binding.etVahanUser.setText(prefs.vahanUsername)
        binding.etVahanPass.setText("")
        updateVahanLoginStatus()

        binding.btnSaveVahanLogin.setOnClickListener {
            val user = binding.etVahanUser.text?.toString().orEmpty().trim()
            val enteredPass = binding.etVahanPass.text?.toString().orEmpty()
            if (user.isBlank()) {
                Toast.makeText(this, "Enter Vahan User ID first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (enteredPass.isBlank() && prefs.vahanPassword.isBlank()) {
                Toast.makeText(this, "Enter Vahan Password first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.vahanUsername = user
            if (enteredPass.isNotBlank()) {
                prefs.vahanPassword = enteredPass
                binding.etVahanPass.setText("")
            }
            updateVahanLoginStatus()
            logActivity("Saved Vahan portal login (encrypted).")
            Toast.makeText(this, "Vahan login saved securely (auto-fills on Login page)", Toast.LENGTH_SHORT).show()
            if (binding.vahanWebView.url.orEmpty().contains("welcome.xhtml", ignoreCase = true)) {
                autoFillVahanLoginOnPage(showToast = false)
            }
        }

        binding.btnClearVahanLogin.setOnClickListener {
            prefs.clearVahanLogin()
            binding.etVahanUser.setText("")
            binding.etVahanPass.setText("")
            updateVahanLoginStatus()
            logActivity("Cleared stored Vahan login.")
            Toast.makeText(this, "Vahan login cleared", Toast.LENGTH_SHORT).show()
        }

        binding.etGpsBullUser.setText(prefs.gpsBullUsername)
        binding.etGpsBullPass.setText("")
        updateGpsBullLoginStatus()

        binding.btnSaveGpsBullLogin.setOnClickListener {
            val user = binding.etGpsBullUser.text?.toString().orEmpty().trim()
            val enteredPass = binding.etGpsBullPass.text?.toString().orEmpty()
            if (user.isBlank()) {
                Toast.makeText(this, "Enter GPSBull username first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (enteredPass.isBlank() && prefs.gpsBullPassword.isBlank()) {
                Toast.makeText(this, "Enter GPSBull password first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.gpsBullUsername = user
            if (enteredPass.isNotBlank()) {
                prefs.gpsBullPassword = enteredPass
                binding.etGpsBullPass.setText("")
            }
            updateGpsBullLoginStatus()
            logActivity("Saved GPSBull OTA credentials (encrypted).")
            Toast.makeText(this, "GPSBull login saved securely", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearGpsBullLogin.setOnClickListener {
            prefs.clearGpsBullLogin()
            binding.etGpsBullUser.setText("")
            binding.etGpsBullPass.setText("")
            updateGpsBullLoginStatus()
            logActivity("Cleared stored GPSBull login.")
            Toast.makeText(this, "GPSBull login cleared", Toast.LENGTH_SHORT).show()
        }

        binding.etOtaState.setText(prefs.otaState)
        binding.etPollSeconds.setText(prefs.pollIntervalSeconds.toString())
        binding.switchKeepAlive.isChecked = prefs.keepAliveEnabled
        binding.switchKeepAlive.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepAliveEnabled = isChecked
            if (isChecked) {
                if (isVahanLoggedInUrl(binding.vahanWebView.url.orEmpty()) || VahanKeepAliveClient.hasSessionCookie()) {
                    ensureKeepAliveServiceRunning()
                }
                logActivity("Enabled all-day Vahan background Keep-Alive.")
            } else {
                VahanSessionKeepAliveService.stop(applicationContext)
                logActivity("Disabled Vahan background Keep-Alive.")
            }
            renderKeepAliveStatus(VahanSessionKeepAliveState.snapshot)
        }

        binding.btnBatteryOptimization.setOnClickListener {
            openBatteryOptimizationSettings()
        }
        updateBatteryOptimizationButton()
        renderKeepAliveStatus(VahanSessionKeepAliveState.snapshot)

        binding.btnSaveWorkflowSettings.setOnClickListener {
            prefs.otaState = binding.etOtaState.text?.toString().orEmpty()
            prefs.pollIntervalSeconds = binding.etPollSeconds.text?.toString()?.toIntOrNull() ?: 5
            prefs.keepAliveEnabled = binding.switchKeepAlive.isChecked
            persistEnteredGithubTokenIfProvided()

            // Reflect clamped/defaulted values back into EditTexts
            binding.etOtaState.setText(prefs.otaState)
            binding.etPollSeconds.setText(prefs.pollIntervalSeconds.toString())

            if (prefs.keepAliveEnabled) {
                if (isVahanLoggedInUrl(binding.vahanWebView.url.orEmpty()) || VahanKeepAliveClient.hasSessionCookie()) {
                    ensureKeepAliveServiceRunning()
                }
            } else {
                VahanSessionKeepAliveService.stop(applicationContext)
            }

            logActivity("Updated workflow settings (OTA State=${prefs.otaState}, Poll=${prefs.pollIntervalSeconds}s).")
            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnOpenSavedFiles.setOnClickListener { showSavedFilesDialog() }

        binding.btnClearDrafts.setOnClickListener {
            clearAllFormDrafts()
            Toast.makeText(this, "All saved form drafts cleared", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            prefs.clearAuditLogs()
            renderAuditLogs()
        }
    }

    private fun persistEnteredGithubTokenIfProvided() {
        val entered = binding.etGithubToken.text?.toString()?.trim().orEmpty()
        if (entered.isNotBlank()) {
            prefs.githubUpdateToken = entered
            binding.etGithubToken.setText("")
            updateGithubTokenUi()
        }
    }

    private fun updateGithubTokenUi() {
        val hasToken = prefs.hasGithubToken()
        findTextInputLayout(binding.etGithubToken)?.hint = if (hasToken) {
            "GitHub Token saved (enter new value to replace)"
        } else {
            getString(R.string.hint_github_token)
        }
        binding.btnClearGithubToken.isEnabled = hasToken
        binding.btnClearGithubToken.alpha = if (hasToken) 1f else 0.45f
    }

    private fun updateVahanLoginStatus() {
        val saved = prefs.hasVahanLogin()
        findTextInputLayout(binding.etVahanPass)?.hint = if (prefs.vahanPassword.isNotBlank()) {
            "Password saved (enter new value to replace)"
        } else {
            getString(R.string.hint_vahan_pass)
        }
        binding.btnClearVahanLogin.isEnabled = saved || prefs.vahanUsername.isNotBlank()
        binding.btnClearVahanLogin.alpha = if (binding.btnClearVahanLogin.isEnabled) 1f else 0.45f
        binding.tvVahanLoginStatus.text = if (saved) {
            if (prefs.isSecureStorageAvailable) {
                "Saved for user: ${prefs.vahanUsername} (encrypted on device • auto-fills on Login page)"
            } else {
                "Saved for user: ${prefs.vahanUsername} (session memory only)"
            }
        } else {
            "Not saved yet — save once so ID & Password auto-fill every time."
        }
        binding.tvVahanLoginStatus.setTextColor(
            ContextCompat.getColor(this, if (saved) R.color.vltd_success else R.color.vltd_muted)
        )
    }

    private fun updateGpsBullLoginStatus() {
        val saved = prefs.hasGpsBullLogin()
        findTextInputLayout(binding.etGpsBullPass)?.hint = if (prefs.gpsBullPassword.isNotBlank()) {
            "Password saved (enter new value to replace)"
        } else {
            getString(R.string.hint_gpsbull_pass)
        }
        binding.btnClearGpsBullLogin.isEnabled = saved || prefs.gpsBullUsername.isNotBlank()
        binding.btnClearGpsBullLogin.alpha = if (binding.btnClearGpsBullLogin.isEnabled) 1f else 0.45f
        binding.tvGpsBullLoginStatus.text = if (saved) {
            if (prefs.isSecureStorageAvailable) {
                "Saved for user: ${prefs.gpsBullUsername} (encrypted on device)"
            } else {
                "Saved for user: ${prefs.gpsBullUsername} (session memory only)"
            }
        } else {
            "Not saved yet (optional — GPSBull JWT persists after first login)."
        }
        binding.tvGpsBullLoginStatus.setTextColor(
            ContextCompat.getColor(this, if (saved) R.color.vltd_success else R.color.vltd_muted)
        )
    }

    private fun clearAllFormDrafts() {
        prefs.clearAllDrafts()
        uiDraftPrefs.edit().clear().apply()
        selectedPdfFile = null
        lastKnownVahanSerial = ""
        selectedStateCode = VahanConstants.DEFAULT_VAHAN_STATE_CODE
        selectedStateLabel = VahanConstants.DEFAULT_VAHAN_STATE_LABEL
        selectedRtoCode = ""
        selectedRtoLabel = ""
        withProgrammaticUpdate {
            binding.etRawDetails.setText("")
            binding.etVahanSerial.setText("")
            binding.etOldRegNo.setText("")
            binding.etChassisNo.setText("")
            binding.etEngineLast5.setText("")
            binding.regTypeToggleGroup.check(R.id.btnOldVehicle)
            binding.actvState.setText(VahanConstants.DEFAULT_VAHAN_STATE_LABEL, false)
            bindRtoAdapterForState(selectedStateCode, resetSelection = true)
            binding.etActVehicleNo.setText("")
            binding.etReceiptVehicleNo.setText("")
            binding.etActImei.setText("")
            binding.etActvCode.setText("")
            binding.etCustomerName.setText("")
            binding.etCustomerMobile.setText("")
            binding.tvSelectedPdf.text = getString(R.string.selected_pdf_default)
        }
        updateParsedPreview()
        logActivity("Cleared all saved form drafts.")
    }

    private fun findTextInputLayout(view: View): TextInputLayout? {
        var parent = view.parent
        var depth = 0
        while (parent != null && depth < 4) {
            if (parent is TextInputLayout) return parent
            parent = parent.parent
            depth++
        }
        return null
    }

    private fun logActivity(message: String) {
        val time = SimpleDateFormat("dd-MM HH:mm:ss", Locale.US).format(Date())
        prefs.appendAuditLog("[$time] $message")
        runUiIfAlive { renderAuditLogs() }
    }

    private fun renderAuditLogs() {
        val logs = prefs.getAuditLogs()
        binding.tvAuditLogs.text = logs.ifBlank { getString(R.string.audit_logs_empty) }
    }

    // ==================== SINGLE-FLIGHT CANCELLABLE UPDATE CHECKER ====================

    private fun checkForAppUpdates(manual: Boolean) {
        if (updateCheckJob?.isActive == true) {
            if (manual) {
                Toast.makeText(this, "Already checking for updates...", Toast.LENGTH_SHORT).show()
            }
            return
        }

        persistEnteredGithubTokenIfProvided()
        val token = prefs.githubUpdateToken

        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.text = "Checking GitHub (${AppUpdateChecker.GITHUB_OWNER}/${AppUpdateChecker.GITHUB_REPO})..."
        binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))

        if (manual && binding.tabSettings.visibility != View.VISIBLE) {
            Toast.makeText(this, "Checking GitHub for updates...", Toast.LENGTH_SHORT).show()
            binding.tvLastStatus.text = "Checking GitHub for app updates..."
        }

        updateCheckJob = lifecycleScope.launch {
            val result = try {
                AppUpdateChecker.checkForUpdate(
                    currentVersionName = BuildConfig.VERSION_NAME,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    githubToken = token
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                UpdateCheckResult.Error(ex.message ?: "Update check failed")
            }

            if (isFinishing || isDestroyed) return@launch
            binding.btnCheckUpdates.isEnabled = true

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    binding.tvUpdateStatus.text = "Update v${result.info.versionName} available!"
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vltd_success))
                    logActivity("Update available: v${result.info.versionName} (installed v${BuildConfig.VERSION_NAME})")
                    showUpdateAvailableDialog(result.info, token)
                }
                is UpdateCheckResult.UpToDate -> {
                    binding.tvUpdateStatus.text = "You are on the latest version (v${result.currentVersion})."
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vltd_success))
                    if (manual) {
                        val dlg = MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Up to Date")
                            .setMessage("You already have the latest version (v${result.currentVersion}).")
                            .setPositiveButton("OK", null)
                            .setNeutralButton("GitHub Releases") { _, _ ->
                                openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
                            }
                            .create()
                        trackAndShowDialog(dlg)
                    }
                }
                is UpdateCheckResult.PrivateRepoAuthRequired -> {
                    binding.tvUpdateStatus.text = "Private repo — add a GitHub token in Settings or open Releases."
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vltd_warning))
                    if (manual) {
                        val dlg = MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Private Repository")
                            .setMessage(
                                "Repo (${AppUpdateChecker.GITHUB_OWNER}/${AppUpdateChecker.GITHUB_REPO}) is currently private.\n\n" +
                                    "To enable 1-tap updates:\n" +
                                    "• Make the repo Public on GitHub, OR\n" +
                                    "• Paste a read-only GitHub token in Settings → App Updates."
                            )
                            .setPositiveButton("Open Settings") { _, _ -> showMainTab(MainTab.SETTINGS) }
                            .setNeutralButton("GitHub Releases") { _, _ -> openExternalUrl(result.repoUrl) }
                            .setNegativeButton("Close", null)
                            .create()
                        trackAndShowDialog(dlg)
                    }
                }
                is UpdateCheckResult.Error -> {
                    binding.tvUpdateStatus.text = result.message
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vltd_error))
                    if (manual) {
                        val dlg = MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Update Check Failed")
                            .setMessage(result.message)
                            .setPositiveButton("Retry") { _, _ -> checkForAppUpdates(manual = true) }
                            .setNeutralButton("GitHub Releases") { _, _ ->
                                openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
                            }
                            .setNegativeButton("Close", null)
                            .create()
                        trackAndShowDialog(dlg)
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(info: AppUpdateInfo, token: String) {
        if (isFinishing || isDestroyed) return

        val dlgBinding = DialogUpdateAvailableBinding.inflate(LayoutInflater.from(this))
        dlgBinding.tvUpdateDialogTitle.text = getString(R.string.dialog_update_title)
        dlgBinding.tvUpdateDialogVersions.text =
            "v${info.versionName} available (current v${BuildConfig.VERSION_NAME})"
        dlgBinding.tvUpdateDialogSource.text = "Ready to download from ${info.source}."
        dlgBinding.tvUpdateDialogNotes.text = info.changelog
            .trim()
            .ifEmpty { "Bug fixes, speed improvements, and stability updates." }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dlgBinding.root)
            .setCancelable(true)
            .create()

        fun launchOrRequestInstall(apkFile: File) {
            if (!AppUpdateChecker.canInstallPackages(this@MainActivity)) {
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dlgBinding.tvUpdateDialogProgress.text =
                    "Enable 'Allow from this source', then tap Update Now to install (APK ready)."
                AppUpdateChecker.openInstallPermissionSettings(this@MainActivity)
                return
            }
            runCatching {
                AppUpdateChecker.launchApkInstaller(this@MainActivity, apkFile)
                dialog.dismiss()
            }.onFailure { ex ->
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dlgBinding.tvUpdateDialogProgress.text = "Installer error: ${ex.message}"
            }
        }

        dlgBinding.btnUpdateClose.setOnClickListener {
            if (updateDownloadJob?.isActive == true) {
                updateDownloadJob?.cancel()
                updateDownloadJob = null
                dlgBinding.btnUpdateNow.isEnabled = true
                dlgBinding.btnUpdateClose.text = getString(R.string.btn_close)
                dlgBinding.pbUpdateDownload.visibility = View.GONE
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dlgBinding.tvUpdateDialogProgress.text = "Download cancelled."
                dialog.setCancelable(true)
            } else {
                dialog.dismiss()
            }
        }

        dlgBinding.btnUpdateNow.setOnClickListener {
            if (updateDownloadJob?.isActive == true) return@setOnClickListener

            // Reuse already downloaded & verified APK across install-permission roundtrip
            val cached = cachedDownloadedApk
            if (cached != null && cachedDownloadedVersion == info.versionName && cached.exists()) {
                launchOrRequestInstall(cached)
                return@setOnClickListener
            }

            if (info.apkDownloadUrl.isBlank() && info.apiAssetUrl.isBlank()) {
                openExternalUrl(info.releaseHtmlUrl)
                dialog.dismiss()
                return@setOnClickListener
            }

            dlgBinding.btnUpdateNow.isEnabled = false
            dlgBinding.btnUpdateClose.isEnabled = true
            dlgBinding.btnUpdateClose.text = "Cancel"
            dlgBinding.pbUpdateDownload.visibility = View.VISIBLE
            dlgBinding.pbUpdateDownload.isIndeterminate = false
            dlgBinding.pbUpdateDownload.progress = 0
            dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
            dlgBinding.tvUpdateDialogProgress.text = "Starting download... 0%"
            dialog.setCancelable(false)

            updateDownloadJob = lifecycleScope.launch {
                val res = try {
                    AppUpdateChecker.downloadUpdateApk(
                        context = applicationContext,
                        info = info,
                        githubToken = token
                    ) { pct ->
                        runUiIfAlive {
                            if (!dialog.isShowing) return@runUiIfAlive
                            if (pct < 0) {
                                dlgBinding.pbUpdateDownload.isIndeterminate = true
                                dlgBinding.tvUpdateDialogProgress.text = "Downloading v${info.versionName}..."
                            } else {
                                dlgBinding.pbUpdateDownload.isIndeterminate = false
                                dlgBinding.pbUpdateDownload.progress = pct
                                dlgBinding.tvUpdateDialogProgress.text = "Downloading v${info.versionName}... $pct%"
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    Result.failure(ex)
                }

                if (isFinishing || isDestroyed || !dialog.isShowing) return@launch

                dlgBinding.btnUpdateClose.text = getString(R.string.btn_close)
                dlgBinding.btnUpdateClose.isEnabled = true
                dlgBinding.btnUpdateNow.isEnabled = true
                dlgBinding.pbUpdateDownload.isIndeterminate = false
                dialog.setCancelable(true)

                res.onSuccess { apkFile ->
                    cachedDownloadedApk = apkFile
                    cachedDownloadedVersion = info.versionName
                    dlgBinding.tvUpdateDialogProgress.text = "Verified! Opening Android installer..."
                    launchOrRequestInstall(apkFile)
                }.onFailure { ex ->
                    dlgBinding.tvUpdateDialogProgress.text = "Failed: ${ex.message}"
                    logActivity("Update download failed: ${ex.message}")
                }
            }
        }

        trackAndShowDialog(dialog) {
            updateDownloadJob?.cancel()
            updateDownloadJob = null
        }
    }

    // ==================== SAVED FILES DIALOG ====================

    private fun showSavedFilesDialog() {
        lifecycleScope.launch {
            val initialEntries = withContext(Dispatchers.IO) { storage.listSavedFiles() }
            runUiIfAlive {
                val dlgBinding = DialogFilesBinding.inflate(layoutInflater)
                var currentEntries = initialEntries

                val dialog = MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Saved Screenshots & Receipts (${currentEntries.size})")
                    .setView(dlgBinding.root)
                    .setPositiveButton(getString(R.string.btn_close), null)
                    .create()

                fun bindEntries(entries: List<SavedFileEntry>) {
                    currentEntries = entries
                    dialog.setTitle("Saved Screenshots & Receipts (${entries.size})")
                    if (entries.isEmpty()) {
                        dlgBinding.lvSavedFiles.visibility = View.GONE
                        dlgBinding.tvEmptyFiles.visibility = View.VISIBLE
                    } else {
                        dlgBinding.lvSavedFiles.visibility = View.VISIBLE
                        dlgBinding.tvEmptyFiles.visibility = View.GONE
                        val fmt = SimpleDateFormat("dd-MM HH:mm", Locale.US)
                        val labels = entries.map { e ->
                            val tag = if (e.displayName.endsWith(".pdf", ignoreCase = true)) "PDF" else "ERR"
                            "[$tag] ${e.displayName}\n${e.publicLocation} • ${formatFileSize(e.sizeBytes)} • ${fmt.format(Date(e.modifiedMs))}"
                        }
                        dlgBinding.lvSavedFiles.adapter =
                            ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, labels)
                    }
                }

                dlgBinding.lvSavedFiles.setOnItemClickListener { _, _, position, _ ->
                    val entry = currentEntries.getOrNull(position) ?: return@setOnItemClickListener
                    showFileActionsDialog(
                        entry = entry,
                        parentDialog = dialog,
                        onRefreshList = {
                            lifecycleScope.launch {
                                val refreshed = withContext(Dispatchers.IO) { storage.listSavedFiles() }
                                runUiIfAlive {
                                    if (dialog.isShowing) bindEntries(refreshed)
                                }
                            }
                        }
                    )
                }

                bindEntries(currentEntries)
                trackAndShowDialog(dialog)
            }
        }
    }

    private fun showFileActionsDialog(
        entry: SavedFileEntry,
        parentDialog: AlertDialog,
        onRefreshList: () -> Unit
    ) {
        val isPdf = entry.displayName.endsWith(".pdf", ignoreCase = true)
        val actions = if (isPdf) {
            arrayOf("Open PDF", "Share", "Select for Fitment Letter Upload", "Delete")
        } else {
            arrayOf("View Screenshot", "Share", "Delete")
        }
        val actionDlg = MaterialAlertDialogBuilder(this)
            .setTitle(entry.displayName)
            .setItems(actions) { _, which ->
                when {
                    which == 0 -> openSavedFile(entry, isPdf)
                    which == 1 -> shareSavedFile(entry, isPdf)
                    isPdf && which == 2 -> {
                        lifecycleScope.launch {
                            val valid = withContext(Dispatchers.IO) { storage.isValidReceiptFile(entry.file) }
                            runUiIfAlive {
                                if (!valid) {
                                    Toast.makeText(this@MainActivity, "Selected PDF file is no longer available.", Toast.LENGTH_SHORT).show()
                                    onRefreshList()
                                    return@runUiIfAlive
                                }
                                selectedPdfFile = entry.file
                                prefs.lastPdfPath = entry.file.absolutePath
                                binding.tvSelectedPdf.text = "PDF: ${entry.displayName}"
                                binding.toggleWorkflowMode.check(R.id.btnModeReceipt)
                                showMainTab(MainTab.AUTOMATION)
                                if (parentDialog.isShowing) parentDialog.dismiss()
                            }
                        }
                    }
                    else -> {
                        lifecycleScope.launch {
                            val deleted = withContext(Dispatchers.IO) { storage.deleteSavedFile(entry.file) }
                            runUiIfAlive {
                                if (deleted) {
                                    if (selectedPdfFile?.absolutePath == entry.file.absolutePath) {
                                        selectedPdfFile = null
                                        prefs.lastPdfPath = ""
                                        binding.tvSelectedPdf.text = getString(R.string.selected_pdf_default)
                                    }
                                    Toast.makeText(this@MainActivity, "Deleted ${entry.displayName}", Toast.LENGTH_SHORT).show()
                                    onRefreshList()
                                } else {
                                    Toast.makeText(this@MainActivity, "Could not delete ${entry.displayName}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(actionDlg)
    }

    private fun openSavedFile(entry: SavedFileEntry, isPdf: Boolean) {
        if (!entry.file.exists()) {
            Toast.makeText(this, "File no longer exists", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val uri = storage.getShareableUri(entry.file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (isPdf) "application/pdf" else "image/png")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Open ${entry.displayName}"))
        }.onFailure {
            Toast.makeText(this, "No app found to open this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareSavedFile(entry: SavedFileEntry, isPdf: Boolean) {
        if (!entry.file.exists()) {
            Toast.makeText(this, "File no longer exists", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val uri = storage.getShareableUri(entry.file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = if (isPdf) "application/pdf" else "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(entry.displayName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share ${entry.displayName}"))
        }.onFailure { ex ->
            Toast.makeText(this, "Could not share file: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatFileSize(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    // ==================== DIALOG & PERMISSION HELPERS ====================

    private fun trackAndShowDialog(dialog: AlertDialog, onDismiss: (() -> Unit)? = null) {
        if (isFinishing || isDestroyed) return
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            onDismiss?.invoke()
        }
        if (!dialog.isShowing) {
            dialog.show()
        }
    }

    private fun dismissActiveDialogs() {
        activeDialogs.toList().forEach { dlg ->
            runCatching { if (dlg.isShowing) dlg.dismiss() }
        }
        activeDialogs.clear()
    }

    private fun ensureLegacyStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted && !legacyStoragePermissionRequested) {
            legacyStoragePermissionRequested = true
            legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    // ==================== HELPERS, SERIALIZED JOBS & DRAFT PERSISTENCE ====================

    private fun syncVehicleNoAcrossTabs(vehNo: String) {
        withProgrammaticUpdate {
            if (binding.etActVehicleNo.text?.toString()?.trim().orEmpty() != vehNo) {
                binding.etActVehicleNo.setText(vehNo)
            }
            if (binding.etReceiptVehicleNo.text?.toString()?.trim().orEmpty() != vehNo) {
                binding.etReceiptVehicleNo.setText(vehNo)
            }
        }
    }

    private fun currentPrimaryVehicleNo(): String {
        val tab1Veh = if (binding.btnNewVehicle.isChecked) {
            binding.etChassisNo.text?.toString().orEmpty()
        } else {
            binding.etOldRegNo.text?.toString().orEmpty()
        }
        return tab1Veh.ifBlank { binding.etActVehicleNo.text?.toString().orEmpty() }.trim().uppercase()
    }

    private fun updateBatteryOptimizationButton() {
        if (!::binding.isInitialized) return
        val ignoring = isIgnoringBatteryOptimizations()
        binding.btnBatteryOptimization.text = if (ignoring) {
            "Battery: Unrestricted ✓ (All-Day Ready)"
        } else {
            getString(R.string.btn_battery_unrestricted)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
    }

    private fun openBatteryOptimizationSettings() {
        val opened = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (!opened) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = "package:$packageName".toUri()
                    }
                )
            }.onFailure {
                Toast.makeText(this, "Open Android Settings → Apps → VLTD Automation → Battery → Unrestricted", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun runExclusiveJob(block: suspend () -> Unit) {
        val prev = currentJob
        currentJob = lifecycleScope.launch {
            prev?.cancelAndJoin()
            VahanSessionKeepAliveState.isAutomationBusy = true
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                onStatus(
                    "Unexpected error: ${ex.message ?: ex.javaClass.simpleName}",
                    BannerSeverity.ERROR,
                    isRunning = false
                )
            } finally {
                if (currentJob === coroutineContext[Job]) {
                    VahanSessionKeepAliveState.isAutomationBusy = false
                    runUiIfAlive { setRunningButtonsVisible(false) }
                }
            }
        }
    }

    private fun startVahanKeepAliveLoop() {
        // In-process fallback loop (works alongside VahanSessionKeepAliveService even if an OEM delays alarms)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    delay(60_000L)
                    if (!isActive || !prefs.keepAliveEnabled) continue
                    if (currentJob?.isActive == true) continue
                    val vahanUrl = binding.vahanWebView.url.orEmpty()
                    if (!isVahanLoggedInUrl(vahanUrl)) continue
                    val lastOk = maxOf(lastKeepAliveMs, VahanSessionKeepAliveState.snapshot.lastPingOkMs)
                    val elapsed = System.currentTimeMillis() - lastOk
                    if (elapsed >= KEEP_ALIVE_INTERVAL_MS) {
                        triggerImmediateNativeKeepAlive(quiet = true)
                    }
                }
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.tabBrowser.visibility == View.VISIBLE) {
                    val activeWv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
                    if (activePortal == PortalTab.GPSBULL && activeWv.canGoBack()) {
                        activeWv.goBack()
                    } else {
                        showMainTab(MainTab.AUTOMATION)
                    }
                    return
                }
                if (binding.tabSettings.visibility == View.VISIBLE) {
                    showMainTab(MainTab.AUTOMATION)
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(
                        this@MainActivity,
                        "Press Back again to exit (sessions remain saved)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    private fun restoreDraftInputs() {
        withProgrammaticUpdate {
            if (prefs.lastRawDetails.isNotBlank()) binding.etRawDetails.setText(prefs.lastRawDetails)
            if (prefs.lastVahanSerial.isNotBlank()) {
                binding.etVahanSerial.setText(prefs.lastVahanSerial)
                lastKnownVahanSerial = prefs.lastVahanSerial.trim().uppercase()
            }

            if (prefs.lastRegType == RegistrationType.NEW_VEHICLE) {
                binding.regTypeToggleGroup.check(R.id.btnNewVehicle)
            } else {
                binding.regTypeToggleGroup.check(R.id.btnOldVehicle)
            }

            binding.etOldRegNo.setText(prefs.lastOldRegNo)
            binding.etChassisNo.setText(prefs.lastChassisNo)
            binding.etEngineLast5.setText(prefs.lastEngineLast5)

            selectedStateCode = prefs.lastStateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
            val stateOpt = VahanConstants.INDIAN_STATES.firstOrNull { it.code == selectedStateCode }
            selectedStateLabel = stateOpt?.label ?: ""
            if (stateOpt != null) binding.actvState.setText(stateOpt.label, false)

            bindRtoAdapterForState(selectedStateCode, resetSelection = false)
            if (selectedStateCode == "GJ") {
                selectedRtoCode = prefs.lastRtoCode
                val rtoOpt = VahanConstants.GUJARAT_RTOS.firstOrNull {
                    it.code == selectedRtoCode && it.code.isNotBlank()
                }
                selectedRtoLabel = rtoOpt?.label ?: ""
                binding.actvRto.setText(selectedRtoLabel, false)
            } else {
                selectedRtoCode = ""
                selectedRtoLabel = ""
                binding.actvRto.setText("", false)
            }

            binding.etActVehicleNo.setText(prefs.lastActVehicleNo)
            val savedReceiptVeh = uiDraftPrefs.getString(KEY_UI_RECEIPT_VEH, "").orEmpty()
                .ifBlank { prefs.lastActVehicleNo }
            binding.etReceiptVehicleNo.setText(savedReceiptVeh)

            binding.etActImei.setText(prefs.lastImei.take(15))

            binding.etActvCode.setText(prefs.lastActvCode)
            binding.etCustomerName.setText(prefs.lastCustomerName)
            binding.etCustomerMobile.setText(prefs.lastCustomerMobile)
        }

        val savedPath = prefs.lastPdfPath
        if (savedPath.isNotBlank()) {
            lifecycleScope.launch {
                val validFile = withContext(Dispatchers.IO) {
                    val f = File(savedPath)
                    if (storage.isValidReceiptFile(f)) f else null
                }
                runUiIfAlive {
                    if (validFile != null) {
                        selectedPdfFile = validFile
                        binding.tvSelectedPdf.text = "PDF: ${validFile.name}"
                    } else {
                        selectedPdfFile = null
                        prefs.lastPdfPath = ""
                        binding.tvSelectedPdf.text = getString(R.string.selected_pdf_default)
                    }
                }
            }
        }
    }

    private fun saveDraftInputs() {
        prefs.lastRawDetails = binding.etRawDetails.text?.toString().orEmpty()
        prefs.lastVahanSerial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase()
        prefs.lastRegType = if (binding.btnNewVehicle.isChecked) {
            RegistrationType.NEW_VEHICLE
        } else {
            RegistrationType.OLD_VEHICLE
        }
        prefs.lastOldRegNo = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase()
        prefs.lastChassisNo = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase()
        prefs.lastEngineLast5 = binding.etEngineLast5.text?.toString().orEmpty().trim().uppercase()
        prefs.lastStateCode = selectedStateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
        prefs.lastRtoCode = if (prefs.lastStateCode == "GJ") selectedRtoCode else ""

        val actVeh = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase()
        val receiptVeh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase()
        prefs.lastActVehicleNo = actVeh

        val actImei = binding.etActImei.text?.toString().orEmpty().trim()
        prefs.lastImei = actImei

        prefs.lastActvCode = binding.etActvCode.text?.toString().orEmpty().trim()
        prefs.lastCustomerName = binding.etCustomerName.text?.toString().orEmpty().trim()
        prefs.lastCustomerMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
        prefs.lastPdfPath = selectedPdfFile?.absolutePath.orEmpty()

        uiDraftPrefs.edit()
            .putString(KEY_UI_RECEIPT_VEH, receiptVeh)
            .apply()
    }

    private fun openExternalUrl(url: String) {
        if (!UrlValidator.isSafeExternalHttpsUrl(url)) {
            Toast.makeText(this, "Blocked unsafe external URL", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "No browser app found", Toast.LENGTH_SHORT).show()
        }
    }

    private inline fun withProgrammaticUpdate(block: () -> Unit) {
        val prev = isProgrammaticUpdate
        isProgrammaticUpdate = true
        try {
            block()
        } finally {
            isProgrammaticUpdate = prev
        }
    }

    private fun runUiIfAlive(block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                block()
            }
        }
    }

    // ==================== AUTOMATION ENGINE CALLBACKS ====================

    override fun onPrepareAutoUpload(file: File) {
        val uri = runCatching { storage.getShareableUri(file) }.getOrNull()
        pendingAutoUploadUri = uri
        pendingAutoUploadExpiryMs = if (uri != null) {
            System.currentTimeMillis() + AUTO_UPLOAD_TTL_MS
        } else {
            0L
        }
    }

    override fun onClearAutoUpload() {
        pendingAutoUploadUri = null
        pendingAutoUploadExpiryMs = 0L
    }

    override fun onRequestScreenshotWindow(): Window? =
        if (!isFinishing && !isDestroyed) window else null

    override fun onStatus(message: String, severity: BannerSeverity, isRunning: Boolean) {
        runUiIfAlive {
            binding.tvLastStatus.text = message
            setRunningButtonsVisible(isRunning)
            val colorRes = when (severity) {
                BannerSeverity.SUCCESS -> R.color.vltd_success
                BannerSeverity.WARNING -> R.color.vltd_warning
                BannerSeverity.ERROR -> R.color.vltd_error
                BannerSeverity.INFO, BannerSeverity.RUNNING -> R.color.vltd_text
            }
            binding.tvLastStatus.setTextColor(ContextCompat.getColor(this, colorRes))

            if (severity == BannerSeverity.ERROR) {
                showPersistentAlert("Error Notification", message, isError = true)
            } else if (severity == BannerSeverity.WARNING && !isRunning) {
                showPersistentAlert("Action Required", message, isError = false)
            }

            if (!isRunning) {
                logActivity("${severity.name}: $message")
            }
        }
    }

    override fun onSwitchPortal(tab: PortalTab) {
        runUiIfAlive { switchPortalInternal(tab) }
    }

    override fun onCollapsePanel(collapse: Boolean) {
        runUiIfAlive {
            if (collapse) {
                showMainTab(MainTab.BROWSER)
            } else {
                showMainTab(MainTab.AUTOMATION)
            }
        }
    }

    override fun onImeiIccidCaptured(imei: String, iccid: String) {
        runUiIfAlive {
            if (imei.isNotBlank()) {
                withProgrammaticUpdate {
                    binding.etActImei.setText(imei.take(15))
                }
            }
            logActivity(
                "Verified IMEI=${UrlValidator.maskIdentifier(imei)} ICCID=${UrlValidator.maskIdentifier(iccid)}"
            )
            updateParsedPreview()
            saveDraftInputs()
        }
    }

    override fun onActivationStatusUpdated(result: ActivationStatusResult) {
        runUiIfAlive {
            withProgrammaticUpdate {
                if (result.imei.isNotBlank()) {
                    binding.etActImei.setText(result.imei.take(15))
                }
                if (result.actvCode.isNotBlank()) {
                    binding.etActvCode.setText(result.actvCode)
                }
            }

            styleCheckChip(binding.chipLogin, "Login", result.loginPassed)
            styleCheckChip(binding.chipPvt, "PVT", result.pvtPassed)
            styleCheckChip(binding.chipHealth, "Health", result.healthPassed)
            styleCheckChip(binding.chipEmrOn, "EMR ON", result.emrOnPassed)
            styleCheckChip(binding.chipEmrOff, "EMR OFF", result.emrOffPassed)
            styleCheckChip(binding.chipEsim, "E-SIM", result.esimPassed)
            styleCheckChip(binding.chipActvSms, "ACTV SMS", result.actvSmsPassed)

            val parts = mutableListOf("${result.passedCount}/7 Green")
            if (result.esimValidity.isNotBlank()) parts.add("eSIM: ${result.esimValidity}")
            if (result.actvCode.isNotBlank()) parts.add("ACTV: ${result.actvCode}")
            if (result.imei.isNotBlank()) parts.add("IMEI: ${result.imei}")
            binding.tvActivationDetail.text = parts.joinToString("  |  ")
            saveDraftInputs()
        }
    }

    private fun resetActivationStatusChips() {
        val idleBg = ContextCompat.getColor(this, R.color.vltd_idle_bg)
        val idleFg = ContextCompat.getColor(this, R.color.vltd_idle_fg)
        listOf(
            binding.chipLogin to getString(R.string.chip_login),
            binding.chipPvt to getString(R.string.chip_pvt),
            binding.chipHealth to getString(R.string.chip_health),
            binding.chipEmrOn to getString(R.string.chip_emr_on),
            binding.chipEmrOff to getString(R.string.chip_emr_off),
            binding.chipEsim to getString(R.string.chip_esim),
            binding.chipActvSms to getString(R.string.chip_actv_sms)
        ).forEach { (tv, label) ->
            val drawable = (ContextCompat.getDrawable(this, R.drawable.bg_status_chip)?.mutate() as? GradientDrawable)
                ?: GradientDrawable().apply { cornerRadius = 12f }
            drawable.setColor(idleBg)
            tv.background = drawable
            tv.setTextColor(idleFg)
            tv.text = label
        }
        binding.tvActivationDetail.text = getString(R.string.activation_detail_default)
    }

    private fun styleCheckChip(tv: TextView, label: String, passed: Boolean) {
        val bg = ContextCompat.getColor(
            this,
            if (passed) R.color.vltd_success_bg else R.color.vltd_error_bg
        )
        val fg = ContextCompat.getColor(
            this,
            if (passed) R.color.vltd_success else R.color.vltd_error
        )
        val drawable = (ContextCompat.getDrawable(this, R.drawable.bg_status_chip)?.mutate() as? GradientDrawable)
            ?: GradientDrawable().apply { cornerRadius = 12f }
        drawable.setColor(bg)
        tv.background = drawable
        tv.setTextColor(fg)
        tv.text = if (passed) "✓ $label" else "✕ $label"
        tv.contentDescription = "$label: ${if (passed) "passed" else "pending"}"
    }

    override fun onErrorScreenshotSaved(entry: SavedFileEntry, reason: String) {
        runUiIfAlive {
            showPersistentAlert("Error Screenshot Saved", "${entry.publicLocation}\n$reason", isError = true)
            logActivity("Screenshot saved: ${entry.displayName} ($reason)")
            Toast.makeText(this, "Error screenshot saved: ${entry.publicLocation}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onReceiptPdfSaved(entry: SavedFileEntry) {
        runUiIfAlive {
            selectedPdfFile = entry.file
            prefs.lastPdfPath = entry.file.absolutePath
            binding.tvSelectedPdf.text = "PDF: ${entry.displayName}"
            logActivity("Receipt PDF saved: ${entry.displayName}")
            Toast.makeText(this, "Saved Receipt: ${entry.publicLocation}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSessionExpired(portal: PortalTab, url: String) {
        runUiIfAlive {
            if (portal == PortalTab.VAHAN) {
                updateVahanSessionBadge(url)
                showPersistentAlert(
                    "Vahan Session Expired",
                    "Please log in & solve CAPTCHA in the Browser tab. All your entered form details are saved.",
                    isError = false
                )
            }
        }
    }

    // ==================== VAHAN-ONLY JAVASCRIPT BRIDGE ====================

    private fun clearReceiptChunkBuffer() {
        activeReceiptTransferId = ""
        receiptTransferOverflowed = false
        receiptChunkBuffer.setLength(0)
        receiptChunkBuffer.trimToSize()
    }

    private inner class AndroidJsBridge {
        @JavascriptInterface
        fun onKeepAliveResult(alive: Boolean, url: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                val safeUrl = url.orEmpty()
                if (alive && (safeUrl.startsWith("transient_http_") || safeUrl == "network_skip")) {
                    // Temporary 5xx/network hiccup during background keep-alive — preserve session cleanly
                    return@runUiIfAlive
                }
                if (!alive) {
                    updateVahanSessionBadge(safeUrl)
                    showPersistentAlert(
                        "Vahan Session Expired",
                        "Please log in & solve CAPTCHA in Browser tab (your form data is saved).",
                        isError = false
                    )
                } else if (UrlValidator.isTrustedVahanUrl(safeUrl)) {
                    lastKeepAliveMs = System.currentTimeMillis()
                    updateVahanSessionBadge(safeUrl)
                }
            }
        }

        @JavascriptInterface
        fun onVahanAjaxError(statusCode: Int, source: String?, detail: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                handleVahanAjaxTransportError(
                    statusCode = statusCode,
                    source = source?.trim().orEmpty().ifBlank { "ajax" },
                    detail = detail?.trim().orEmpty()
                )
            }
        }

        @JavascriptInterface
        fun onReceiptPrintRequested(url: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                if (::engine.isInitialized) {
                    engine.notifyReceiptPrintRequested(url?.trim().orEmpty().ifBlank { binding.vahanWebView.url.orEmpty() })
                }
            }
        }

        @JavascriptInterface
        fun onReceiptPopupUrl(url: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                val raw = url?.trim().orEmpty()
                if (raw.isBlank()) return@runUiIfAlive
                val resolved = UrlValidator.resolveAgainst(binding.vahanWebView.url, raw)
                when {
                    UrlValidator.isTrustedVahanDownloadUrl(resolved) -> {
                        handleDetectedReceiptUrl(resolved)
                    }
                    resolved.startsWith("blob:", ignoreCase = true) ||
                        resolved.startsWith("data:", ignoreCase = true) -> {
                        if (::engine.isInitialized) {
                            engine.tryConsumeReceiptDownload(resolved)
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun onReceiptChunkStart(transferId: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                val tid = transferId?.trim().orEmpty()
                if (tid.isBlank()) return@runUiIfAlive
                clearReceiptChunkBuffer()
                activeReceiptTransferId = tid
                receiptTransferOverflowed = false
            }
        }

        @JavascriptInterface
        fun onReceiptChunk(transferId: String?, base64Chunk: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                val tid = transferId?.trim().orEmpty()
                val chunk = base64Chunk.orEmpty()
                if (tid.isBlank() || tid != activeReceiptTransferId || receiptTransferOverflowed) return@runUiIfAlive
                if (receiptChunkBuffer.length + chunk.length > MAX_RECEIPT_BASE64_CHARS) {
                    receiptTransferOverflowed = true
                    receiptChunkBuffer.setLength(0)
                    receiptChunkBuffer.trimToSize()
                    if (::engine.isInitialized) {
                        engine.onReceiptTransferFailed("PDF exceeds 15 MB limit.")
                    }
                    return@runUiIfAlive
                }
                receiptChunkBuffer.append(chunk)
            }
        }

        @JavascriptInterface
        fun onReceiptChunkEnd(transferId: String?, success: Boolean, errorMsg: String?) {
            runUiIfAlive {
                if (!UrlValidator.isTrustedVahanUrl(binding.vahanWebView.url)) return@runUiIfAlive
                val tid = transferId?.trim().orEmpty()
                if (!success) {
                    if (tid == activeReceiptTransferId) clearReceiptChunkBuffer()
                    if (::engine.isInitialized) {
                        engine.onReceiptTransferFailed(errorMsg?.trim().orEmpty().ifBlank { "PDF transfer failed" })
                    }
                    return@runUiIfAlive
                }
                if (tid.isBlank() || tid != activeReceiptTransferId) return@runUiIfAlive
                if (receiptTransferOverflowed) {
                    clearReceiptChunkBuffer()
                    return@runUiIfAlive
                }
                val payload = receiptChunkBuffer.toString()
                clearReceiptChunkBuffer()
                if (payload.isBlank()) {
                    if (::engine.isInitialized) {
                        engine.onReceiptTransferFailed("Empty PDF payload received.")
                    }
                    return@runUiIfAlive
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val decodedRes = runCatching {
                        val bytes = Base64.decode(payload, Base64.DEFAULT)
                        if (bytes.isEmpty()) error("Decoded PDF is empty.")
                        if (bytes.size > MAX_RECEIPT_BYTES) error("PDF exceeds 15 MB limit.")
                        bytes
                    }
                    if (::engine.isInitialized) {
                        decodedRes.onSuccess { bytes ->
                            engine.onReceiptBytesReceived(bytes)
                        }.onFailure { ex ->
                            engine.onReceiptTransferFailed(ex.message ?: "Base64 decode failed")
                        }
                    }
                }
            }
        }
    }

    // ==================== SUBSTRING-FILTERING DROPDOWN ADAPTER ====================

    private class SubstringSelectAdapter(
        context: Context,
        private val allItems: List<SelectOption>,
        private val currentSelectedTextProvider: () -> String
    ) : ArrayAdapter<SelectOption>(context, android.R.layout.simple_dropdown_item_1line, ArrayList(allItems)) {

        private val filtered = ArrayList<SelectOption>(allItems)

        override fun getCount(): Int = filtered.size

        override fun getItem(position: Int): SelectOption? = filtered.getOrNull(position)

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getFilter(): Filter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults {
                val query = constraint?.toString()?.trim().orEmpty()
                val selectedText = currentSelectedTextProvider().trim()
                val matches = if (query.isEmpty() || (selectedText.isNotEmpty() && query.equals(selectedText, ignoreCase = true))) {
                    allItems
                } else {
                    allItems.filter { opt ->
                        opt.label.contains(query, ignoreCase = true) ||
                            opt.code.equals(query, ignoreCase = true)
                    }
                }
                return FilterResults().apply {
                    values = matches
                    count = matches.size
                }
            }

            @Suppress("UNCHECKED_CAST")
            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                filtered.clear()
                val list = results?.values as? List<SelectOption>
                if (list != null) {
                    filtered.addAll(list)
                } else {
                    filtered.addAll(allItems)
                }
                notifyDataSetChanged()
            }

            override fun convertResultToString(resultValue: Any?): CharSequence =
                (resultValue as? SelectOption)?.label ?: super.convertResultToString(resultValue)
        }
    }

    private fun simpleAfterTextChanged(onChanged: (String) -> Unit): TextWatcher =
        object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                onChanged(s?.toString().orEmpty())
            }
        }

    companion object {
        private const val JS_BRIDGE_NAME = "AndroidBridge"
        private const val UI_DRAFT_PREFS_NAME = "vltd_ui_drafts"
        private const val KEY_UI_RECEIPT_VEH = "draft_receipt_veh"
        private const val KEEP_ALIVE_INTERVAL_MS = 150_000L // 2.5 min
        private const val KEEP_ALIVE_RESUME_THRESHOLD_MS = 90_000L // 90s resume catch-up (matches CGM)
        private const val AUTO_UPLOAD_TTL_MS = 5_000L
        private const val POPUP_CAPTURE_TIMEOUT_MS = 15_000L
        private const val MAX_MAIN_FRAME_RETRIES = 3
        private const val AJAX_ERROR_DEBOUNCE_MS = 1_200L
        private const val SESSION_EXPIRE_REDIRECT_COOLDOWN_MS = 4_000L
        private const val MAX_RECEIPT_BYTES = 15 * 1024 * 1024
        private const val MAX_RECEIPT_BASE64_CHARS = 21 * 1024 * 1024
    }
}
