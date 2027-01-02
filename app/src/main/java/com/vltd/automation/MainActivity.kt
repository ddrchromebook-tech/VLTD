package com.vltd.automation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.method.ScrollingMovementMethod
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
import android.widget.AutoCompleteTextView
import android.widget.Filter
import android.widget.FrameLayout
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
import androidx.core.view.WindowInsetsControllerCompat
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
import com.vltd.automation.model.VahanLoginProfile
import com.vltd.automation.network.KeepAliveOutcome
import com.vltd.automation.network.VahanKeepAliveClient
import com.vltd.automation.parser.WhatsAppDetailsParser
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.service.KeepAliveSnapshot
import com.vltd.automation.service.VahanSessionKeepAliveService
import com.vltd.automation.service.VahanSessionKeepAliveState
import com.vltd.automation.simulator.GeoLinkParser
import com.vltd.automation.simulator.RtoCoordinates
import com.vltd.automation.simulator.RtoLocation
import com.vltd.automation.simulator.SimulatorRunStatus
import com.vltd.automation.simulator.VltdPacketBuilder
import com.vltd.automation.simulator.VltdPacketConfig
import com.vltd.automation.simulator.VltdPacketType
import com.vltd.automation.simulator.VltdSimulatorService
import com.vltd.automation.simulator.VltdSimulatorSnapshot
import com.vltd.automation.simulator.VltdSimulatorState
import com.vltd.automation.simulator.VltdTcpClient
import com.vltd.automation.simulator.VltdTcpEndpoint
import com.vltd.automation.storage.LocalMediaStorage
import com.vltd.automation.update.AppUpdateChecker
import com.vltd.automation.update.AppUpdateInfo
import com.vltd.automation.update.UpdateCheckResult
import com.vltd.automation.util.CrashGuard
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
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), AutomationEngine.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var vahanWebView: WebView
    private lateinit var gpsBullWebView: WebView
    private lateinit var prefs: AppPreferences
    private lateinit var storage: LocalMediaStorage
    private lateinit var engine: AutomationEngine

    private var activePortal: PortalTab = PortalTab.VAHAN
    private var currentJob: Job? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var vahanRetryJob: Job? = null
    private var gpsBullRetryJob: Job? = null
    private var vahanAutoFillJob: Job? = null
    private var standaloneDownloadJob: Job? = null
    private var simPushJob: Job? = null
    private var selectedPdfFile: File? = null

    private var vahanMainFrameErrorPending: Boolean = false
    private var gpsBullMainFrameErrorPending: Boolean = false
    private var vahanMainFrameRetryCount: Int = 0
    private var gpsBullMainFrameRetryCount: Int = 0
    private var lastVahanAjaxNoticeMs: Long = 0L
    private var vahanViewExpiredReloadCount: Int = 0
    private var lastVahanViewExpiredReloadMs: Long = 0L
    private var lastSessionExpireRedirectMs: Long = 0L
    private var lastStandaloneDownloadUrl: String = ""
    private var lastStandaloneDownloadMs: Long = 0L
    private var lastStandalonePrintMs: Long = 0L
    private var isImeVisible: Boolean = false
    private var hasActiveStatusMessage: Boolean = false
    private var alertAutoDismissRunnable: Runnable? = null

    private var selectedStateCode: String = VahanConstants.DEFAULT_VAHAN_STATE_CODE
    @Volatile
    private var selectedStateLabel: String = VahanConstants.DEFAULT_VAHAN_STATE_LABEL
    private var selectedRtoCode: String = ""
    @Volatile
    private var selectedRtoLabel: String = ""
    private var currentRtoAdapter: SubstringSelectAdapter? = null
    private var selectedSimRtoCode: String = VahanConstants.DEFAULT_SIM_RTO_CODE
    @Volatile
    private var selectedSimRtoLabel: String = ""
    private var simRtoAdapter: SubstringSelectAdapter? = null
    private var simCoordsManuallyPinned: Boolean = false
    private var simFieldsDirty: Boolean = false
    private var gpsBullLoadedOnce: Boolean = false
    private var lastRenderedSimRunning: Boolean? = null
    private var lastRenderedSimPushBusy: Boolean? = null
    private var lastRenderedSimLogsRef: List<String>? = null

    private var isProgrammaticUpdate: Boolean = false
    private var isSyncingBottomNav: Boolean = false
    private var lastKnownVahanSerial: String = ""
    private var detectedDeviceMobile1: String = ""
    private var detectedDeviceMobile2: String = ""
    private var lastBackPressMs: Long = 0L
    private var legacyStoragePermissionRequested: Boolean = false
    private var notificationPermissionRequested: Boolean = false
    private var isSavedFilesDialogOpen: Boolean = false
    private var manualUpdateRequested: Boolean = false
    private var pdfDraftRestoreCompleted: Boolean = true
    private var lastSavedDraft: DraftSnapshot? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastKeepAliveMs: Long = 0L

    private val keepAliveStateListener: (KeepAliveSnapshot) -> Unit = { snap ->
        runUiIfAlive { renderKeepAliveStatus(snap) }
    }

    private val simulatorStateListener: (VltdSimulatorSnapshot) -> Unit = { snap ->
        runUiIfAlive { renderSimulatorState(snap) }
    }

    private data class PendingAutoUpload(val uri: Uri, val expiryMs: Long)

    private data class DraftSnapshot(
        val rawDetails: String,
        val vahanSerial: String,
        val regType: RegistrationType,
        val oldRegNo: String,
        val chassisNo: String,
        val engineLast5: String,
        val stateCode: String,
        val rtoCode: String,
        val actVehicleNo: String,
        val receiptVehicleNo: String,
        val imei: String,
        val actvCode: String,
        val deviceMobile1: String,
        val deviceMobile2: String,
        val customerName: String,
        val customerMobile: String,
        val pdfPath: String
    )

    @Volatile
    private var pendingAutoUpload: PendingAutoUpload? = null

    @Volatile
    private var lastAutoUploadClearedAtMs: Long = 0L

    private var webFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val activePopupDestroyers = LinkedHashMap<WebView, () -> Unit>()
    private val activeDialogs = mutableSetOf<AlertDialog>()
    private var activeUpdateDialog: AlertDialog? = null
    private var cachedDownloadedApk: File? = null
    private var cachedDownloadedVersion: String = ""
    private var pendingInstallAfterPermission: Boolean = false

    // Chunked receipt transfer buffer (accessed strictly on Main thread via runUiIfAlive)
    @Volatile
    private var expectedReceiptTransferId: String = ""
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
            val parsed = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            if (!parsed.isNullOrEmpty()) parsed else extractUrisFromIntentData(result.data)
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
            val typedReceiptVeh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim()
            val veh = typedReceiptVeh
                .ifBlank { currentPrimaryVehicleNo() }
                .ifBlank { "VEHICLE" }
            lifecycleScope.launch {
                onStatus("Importing PDF for $veh...", BannerSeverity.RUNNING, currentJob?.isActive == true)
                val res = storage.importPickedPdf(uri, veh)
                runUiIfAlive {
                    val running = currentJob?.isActive == true
                    res.onSuccess { entry ->
                        if (typedReceiptVeh.isBlank() && veh != "VEHICLE") {
                            val cleanVeh = veh.uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
                            if (cleanVeh.isNotBlank()) {
                                withProgrammaticUpdate { binding.etReceiptVehicleNo.setText(cleanVeh) }
                            }
                        }
                        onReceiptPdfSaved(entry)
                        saveDraftInputs()
                        onStatus("PDF ready for upload: ${entry.displayName}", BannerSeverity.SUCCESS, running)
                    }.onFailure { ex ->
                        onStatus("Could not import PDF: ${ex.message}", BannerSeverity.ERROR, running)
                    }
                }
            }
        }
    }

    private fun extractUrisFromIntentData(data: Intent?): Array<Uri>? {
        if (data == null) return null
        val collected = mutableListOf<Uri>()
        data.data?.let { collected.add(it) }
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uri ->
                    if (uri !in collected) collected.add(uri)
                }
            }
        }
        return collected.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)
        runCatching { WebView.enableSlowWholeDocumentDraw() }

        val toolbarColor = ContextCompat.getColor(this, R.color.vltd_toolbar)
        val cardColor = ContextCompat.getColor(this, R.color.vltd_card)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(toolbarColor),
            navigationBarStyle = SystemBarStyle.light(cardColor, toolbarColor)
        )

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        vahanWebView = binding.vahanWebView
        gpsBullWebView = binding.gpsBullWebView
        setupWindowInsets()

        prefs = AppPreferences(applicationContext)
        storage = LocalMediaStorage(applicationContext)

        binding.tvPersistentAlertBody.movementMethod = ScrollingMovementMethod()
        setupSwipeToDismissAlert()

        setupWebViews()
        VahanSessionKeepAliveState.cachedUserAgent =
            NetworkResilience.sanitizeWebViewUserAgent(vahanWebView.settings.userAgentString)
        VahanSessionKeepAliveState.addListener(keepAliveStateListener)
        VltdSimulatorState.addListener(simulatorStateListener)

        engine = AutomationEngine(
            vahanWebViewProvider = { vahanWebView },
            gpsBullWebViewProvider = { gpsBullWebView },
            prefs = prefs,
            storage = storage,
            listener = this
        )

        setupToolbarAndNavigation()
        setupSessionCard()
        setupAddVltdSection()
        setupActivationSection()
        setupSimulatorSection()
        setupReceiptSection()
        setupBrowserControls()
        setupSettingsTab()
        restoreDraftInputs()
        updateParsedPreview()
        renderAuditLogs()
        setupBackNavigation()
        if (savedInstanceState == null &&
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
        ) {
            handleIncomingGeoIntent(intent)
        }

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
            runCatching { storage.cleanupOldFiles(14) }
            runCatching { AppUpdateChecker.cleanupStaleUpdates(applicationContext) }
            val lastCrash = runCatching { CrashGuard.consumeLastCrashSummary(applicationContext) }.getOrNull()
            if (!lastCrash.isNullOrBlank()) {
                runUiIfAlive {
                    logActivity("Previous crash recovered: ${CrashGuard.formatSingleLineSummary(lastCrash)}")
                    showPersistentAlert(
                        "Previous Crash Recovered",
                        "App closed unexpectedly last time. Your saved drafts are safe.\n\n$lastCrash",
                        isError = false
                    )
                }
            }
        }

        // Open Vahan login panel directly by default unless an existing session cookie is already present.
        // GPSBull OTA WebView is loaded lazily ONLY when GPSBull OTA is enabled or opened, keeping startup light & fast.
        val initialVahanUrl = if (VahanKeepAliveClient.hasSessionCookie()) {
            VahanConstants.VAHAN_HOME_URL
        } else {
            VahanConstants.VAHAN_LOGIN_URL
        }
        vahanWebView.loadUrl(initialVahanUrl)
        if (prefs.gpsBullOtaEnabled) {
            ensureGpsBullWebViewLoaded()
        }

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
        if (::binding.isInitialized && ::vahanWebView.isInitialized && ::gpsBullWebView.isInitialized) {
            if (pendingInstallAfterPermission && AppUpdateChecker.canInstallPackages(this)) {
                pendingInstallAfterPermission = false
                val readyApk = cachedDownloadedApk
                if (readyApk != null && readyApk.exists() && readyApk.isFile) {
                    runCatching {
                        AppUpdateChecker.launchApkInstaller(this, readyApk)
                        safeDismiss(activeUpdateDialog)
                    }
                }
            }
            vahanWebView.onResume()
            vahanWebView.resumeTimers()
            gpsBullWebView.onResume()
            gpsBullWebView.resumeTimers()
            updateBatteryOptimizationButton()
            val snap = VahanSessionKeepAliveState.snapshot
            renderKeepAliveStatus(snap)

            val vahanUrl = vahanWebView.url.orEmpty()
            val loggedIn = isVahanLoggedInUrl(vahanUrl)
            val confirmedExpired = isConfirmedSessionExpired(snap)
            if (loggedIn && confirmedExpired) {
                updateVahanSessionBadge(VahanConstants.VAHAN_LOGIN_URL)
                if (currentJob?.isActive != true) {
                    vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
                }
            } else if (loggedIn && prefs.keepAliveEnabled) {
                val elapsed = System.currentTimeMillis() - snap.lastPingOkMs
                if (currentJob?.isActive != true && elapsed > KEEP_ALIVE_RESUME_THRESHOLD_MS) {
                    // triggerImmediateNativeKeepAlive ensures the service is started upon ALIVE (no double ACTION_START + ping)
                    triggerImmediateNativeKeepAlive(quiet = true)
                } else if (!snap.running) {
                    ensureKeepAliveServiceRunning()
                }
            }
        }
    }

    override fun onPause() {
        if (::binding.isInitialized) {
            if (simFieldsDirty) {
                persistSimulatorInputsFromUi(onlyIfValidPorts = true)
            }
            saveDraftInputs()
            runCatching { CookieManager.getInstance().flush() }
            if (::vahanWebView.isInitialized) vahanWebView.onPause()
            if (::gpsBullWebView.isInitialized) gpsBullWebView.onPause()
        }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingGeoIntent(intent)
    }

    override fun onDestroy() {
        VahanSessionKeepAliveState.removeListener(keepAliveStateListener)
        VltdSimulatorState.removeListener(simulatorStateListener)
        VahanSessionKeepAliveState.isAutomationBusy = false
        cancelAlertAutoDismiss()
        currentJob?.cancel()
        updateCheckJob?.cancel()
        updateDownloadJob?.cancel()
        vahanRetryJob?.cancel()
        gpsBullRetryJob?.cancel()
        vahanAutoFillJob?.cancel()
        standaloneDownloadJob?.cancel()
        simPushJob?.cancel()

        dismissActiveDialogs()

        webFileChooserCallback?.onReceiveValue(null)
        webFileChooserCallback = null
        pendingAutoUpload = null
        lastAutoUploadClearedAtMs = 0L
        expectedReceiptTransferId = ""
        clearReceiptChunkBuffer()

        activePopupDestroyers.values.toList().forEach { destroyPopup ->
            runCatching { destroyPopup() }
        }
        activePopupDestroyers.clear()

        if (::vahanWebView.isInitialized) {
            destroyWebView(vahanWebView, removeBridge = true)
        }
        if (::gpsBullWebView.isInitialized) {
            destroyWebView(gpsBullWebView, removeBridge = false)
        }
        if (::binding.isInitialized) {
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

        val bannerLp = binding.persistentAlertBanner.layoutParams as? ViewGroup.MarginLayoutParams
        val bannerInitLeftMargin = bannerLp?.leftMargin ?: 0
        val bannerInitRightMargin = bannerLp?.rightMargin ?: 0

        val contentInitLeft = binding.contentContainer.paddingLeft
        val contentInitTop = binding.contentContainer.paddingTop
        val contentInitRight = binding.contentContainer.paddingRight
        val contentInitBottom = binding.contentContainer.paddingBottom

        val statusInitLeft = binding.tvLastStatus.paddingLeft
        val statusInitTop = binding.tvLastStatus.paddingTop
        val statusInitRight = binding.tvLastStatus.paddingRight
        val statusInitBottom = binding.tvLastStatus.paddingBottom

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

            // Full-bleed dark toolbar & white bottomNav horizontally; pad inner content clear of display cutouts
            binding.toolbar.setPadding(
                toolbarInitLeft + sysAndCutout.left,
                toolbarInitTop + sysAndCutout.top,
                toolbarInitRight + sysAndCutout.right,
                toolbarInitBottom
            )

            (binding.persistentAlertBanner.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val newLeft = bannerInitLeftMargin + sysAndCutout.left
                val newRight = bannerInitRightMargin + sysAndCutout.right
                if (lp.leftMargin != newLeft || lp.rightMargin != newRight) {
                    lp.leftMargin = newLeft
                    lp.rightMargin = newRight
                    binding.persistentAlertBanner.layoutParams = lp
                }
            }

            binding.contentContainer.setPadding(
                contentInitLeft + sysAndCutout.left,
                contentInitTop,
                contentInitRight + sysAndCutout.right,
                contentInitBottom
            )

            binding.tvLastStatus.setPadding(
                statusInitLeft + sysAndCutout.left,
                statusInitTop,
                statusInitRight + sysAndCutout.right,
                statusInitBottom
            )

            binding.mainContentRoot.setPadding(
                0,
                0,
                0,
                if (imeVisible) rootInitBottom + ime.bottom else rootInitBottom
            )

            binding.bottomNav.setPadding(
                bottomNavInitLeft + sysAndCutout.left,
                bottomNavInitTop,
                bottomNavInitRight + sysAndCutout.right,
                if (imeVisible) bottomNavInitBottom else bottomNavInitBottom + sysAndCutout.bottom
            )

            updateImeFocusMode(imeVisible)

            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    /**
     * When the soft keyboard opens on any tab, hide BottomNavigationView so it never floats above
     * the keyboard. On the Browser tab (e.g., OTP or CAPTCHA entry), also collapse the status strip
     * and browser status header so PrimeFaces dialogs fit cleanly above the keyboard.
     */
    private fun updateImeFocusMode(imeVisible: Boolean) {
        if (!::binding.isInitialized) return
        val compactBrowser = imeVisible && binding.tabBrowser.visibility == View.VISIBLE
        binding.bottomNav.visibility = if (imeVisible) View.GONE else View.VISIBLE
        val statusVis = if (!compactBrowser && hasActiveStatusMessage) View.VISIBLE else View.GONE
        binding.tvLastStatus.visibility = statusVis
        binding.dividerStatusTop.visibility = statusVis
        binding.dividerStatusBottom.visibility = if (imeVisible) View.GONE else View.VISIBLE
        binding.tvBrowserStatus.visibility = if (compactBrowser) View.GONE else View.VISIBLE
    }

    private fun hideSoftKeyboard() {
        currentFocus?.clearFocus()
        if (::binding.isInitialized) {
            WindowInsetsControllerCompat(window, binding.root).hide(WindowInsetsCompat.Type.ime())
        }
    }

    // ==================== DUAL PERSISTENT WEBVIEWS ====================

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebViews() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        configureWebView(vahanWebView, PortalTab.VAHAN, cookieManager)
        configureWebView(gpsBullWebView, PortalTab.GPSBULL, cookieManager)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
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
                if (portal == PortalTab.VAHAN) {
                    vahanRetryJob?.cancel()
                    vahanAutoFillJob?.cancel()
                    clearReceiptChunkBuffer(failPending = true, reason = "Page navigated during PDF transfer.")
                } else {
                    gpsBullRetryJob?.cancel()
                }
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
                        view?.evaluateJavascript(AutomationScripts.installReceiptInterceptorJs(), null)
                        if (UrlValidator.isTrustedVahanLoginUrl(safeUrl) && prefs.hasVahanLogin()) {
                            vahanAutoFillJob?.cancel()
                            vahanAutoFillJob = lifecycleScope.launch {
                                delay(120L)
                                if (!isFinishing && !isDestroyed) {
                                    autoFillVahanLoginOnPage(showToast = false, forceRefill = false)
                                }
                            }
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
                if (currentJob?.isActive != true &&
                    NetworkResilience.isTransientWebViewError(errorCode, desc) &&
                    tryScheduleMainFrameAutoRetry(portal, failedUrl, desc)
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
                    if (currentJob?.isActive != true &&
                        NetworkResilience.isTransientHttpStatus(statusCode) &&
                        tryScheduleMainFrameAutoRetry(portal, failedUrl, desc)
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
                    recreateWebViewAfterRendererGone(portal, view, reason)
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

                // Tier-1 zero-OOM auto-upload strictly scoped to Vahan Upload Fitment Letter page
                if (portal == PortalTab.VAHAN) {
                    val pending = pendingAutoUpload
                    if (pending != null) {
                        pendingAutoUpload = null
                        val now = System.currentTimeMillis()
                        if (now <= pending.expiryMs && UrlValidator.isTrustedVahanUploadUrl(webView?.url)) {
                            filePathCallback.onReceiveValue(arrayOf(pending.uri))
                            if (::engine.isInitialized) {
                                engine.notifyAutoUploadFileConsumed()
                            }
                            return true
                        }
                        // Expired or non-upload page during programmatic trigger: cancel cleanly
                        filePathCallback.onReceiveValue(null)
                        return true
                    }
                    val recentlyCleared =
                        (System.currentTimeMillis() - lastAutoUploadClearedAtMs) < AUTO_UPLOAD_SUPPRESS_MS
                    if (recentlyCleared || currentJob?.isActive == true) {
                        filePathCallback.onReceiveValue(null)
                        return true
                    }
                }

                webFileChooserCallback = filePathCallback
                return runCatching {
                    val primaryIntent = fileChooserParams?.createIntent()
                    val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    val launched = primaryIntent != null && runCatching {
                        webFileChooserLauncher.launch(primaryIntent)
                        true
                    }.getOrDefault(false)
                    if (!launched) {
                        webFileChooserLauncher.launch(fallbackIntent)
                    }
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
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                    settings.apply {
                        javaScriptEnabled = false
                        allowFileAccess = false
                        allowContentAccess = false
                        setGeolocationEnabled(false)
                        @Suppress("DEPRECATION")
                        allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        allowUniversalAccessFromFileURLs = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            safeBrowsingEnabled = true
                        }
                        userAgentString = NetworkResilience.sanitizeWebViewUserAgent(userAgentString)
                    }
                }
                val handled = AtomicBoolean(false)
                val destroyed = AtomicBoolean(false)

                fun destroyPopupNow() {
                    if (!destroyed.compareAndSet(false, true)) return
                    activePopupDestroyers.remove(popupCapture)
                    runCatching {
                        popupCapture.stopLoading()
                        popupCapture.webViewClient = WebViewClient()
                        popupCapture.setDownloadListener(null)
                        popupCapture.destroy()
                    }
                }

                fun destroyPopupAsync() {
                    runCatching { popupCapture.stopLoading() }
                    mainHandler.post { destroyPopupNow() }
                }

                activePopupDestroyers[popupCapture] = { destroyPopupNow() }

                fun capturePopupUrl(
                    candidateUrl: String?,
                    mimeType: String? = null,
                    contentDisposition: String? = null
                ) {
                    val raw = candidateUrl?.trim().orEmpty()
                    if (raw.isBlank() || raw.equals("about:blank", ignoreCase = true)) return
                    if (!handled.compareAndSet(false, true)) return
                    val resolved = UrlValidator.resolveAgainst(vahanWebView.url, raw)
                    destroyPopupAsync()
                    when {
                        UrlValidator.isTrustedVahanDownloadUrl(resolved) -> {
                            handleDetectedReceiptUrl(resolved, mimeType, contentDisposition)
                        }
                        UrlValidator.isTrustedVahanBlobUrl(resolved) || UrlValidator.isPdfDataUrl(resolved) -> {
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
                        val target = request?.url?.toString()?.trim().orEmpty()
                        if (target.equals("about:blank", ignoreCase = true)) return false
                        capturePopupUrl(target)
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val target = request?.url?.toString().orEmpty()
                        if (target.isBlank() ||
                            target.equals("about:blank", ignoreCase = true) ||
                            UrlValidator.isTrustedVahanUrl(target) ||
                            UrlValidator.isTrustedVahanBlobUrl(target) ||
                            UrlValidator.isPdfDataUrl(target)
                        ) {
                            return super.shouldInterceptRequest(view, request)
                        }
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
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

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        handled.set(true)
                        destroyPopupAsync()
                        return true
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
                val resolved = UrlValidator.resolveAgainst(vahanWebView.url, url)
                if (::engine.isInitialized &&
                    engine.tryConsumeReceiptDownload(resolved, mimeType, contentDisposition)
                ) {
                    return@setDownloadListener
                }
                handleStandaloneReceiptDownload(resolved, userAgent)
            }
        }
    }

    private fun recreateWebViewAfterRendererGone(portal: PortalTab, deadView: WebView?, reason: String) {
        if (isFinishing || isDestroyed) return
        val currentRef = if (portal == PortalTab.VAHAN) vahanWebView else gpsBullWebView
        if (deadView != null && deadView !== currentRef) return

        if (portal == PortalTab.VAHAN) {
            vahanRetryJob?.cancel()
            vahanAutoFillJob?.cancel()
            clearReceiptChunkBuffer(failPending = true, reason = "Browser renderer restarted during PDF transfer.")
        } else {
            gpsBullRetryJob?.cancel()
        }
        if (currentJob?.isActive == true) {
            currentJob?.cancel()
        }

        val oldVisibility = currentRef.visibility
        val oldContentDesc = currentRef.contentDescription
        destroyWebView(currentRef, removeBridge = (portal == PortalTab.VAHAN))

        val replacement = runCatching {
            WebView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility = oldVisibility
                contentDescription = oldContentDesc
            }
        }.getOrElse { ex ->
            CrashGuard.recordHandledThrowable(applicationContext, "recreateWebView", ex)
            onStatus(
                "Could not restart browser view (${ex.message ?: ex.javaClass.simpleName}). Please reopen the app.",
                BannerSeverity.ERROR,
                isRunning = false
            )
            return
        }
        binding.webViewContainer.addView(replacement)
        runCatching { configureWebView(replacement, portal, CookieManager.getInstance()) }
            .onFailure { ex ->
                CrashGuard.recordHandledThrowable(applicationContext, "configureWebView", ex)
                onStatus(
                    "Browser setup warning: ${ex.message ?: ex.javaClass.simpleName}",
                    BannerSeverity.WARNING,
                    isRunning = false
                )
            }
        if (portal == PortalTab.VAHAN) {
            vahanWebView = replacement
        } else {
            gpsBullWebView = replacement
        }

        val reloadUrl = if (portal == PortalTab.VAHAN) {
            if (VahanKeepAliveClient.hasSessionCookie()) {
                VahanConstants.VAHAN_HOME_URL
            } else {
                VahanConstants.VAHAN_LOGIN_URL
            }
        } else {
            VahanConstants.GPSBULL_OTA_SEND_URL
        }
        replacement.loadUrl(reloadUrl)
        onStatus(
            "$reason (${portal.name}) — browser recovered and reloading.",
            BannerSeverity.WARNING,
            isRunning = false
        )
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
            if (isFinishing || isDestroyed || currentJob?.isActive == true) return@launch
            val targetWv = if (portal == PortalTab.VAHAN) vahanWebView else gpsBullWebView
            runCatching { targetWv.loadUrl(retryTarget) }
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
        val checkUrl = urlHint?.trim().orEmpty().ifBlank { vahanWebView.url.orEmpty() }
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
                    cm.setCookie(VahanConstants.VAHAN_ORIGIN, "$name=; Max-Age=0; Path=/; Secure")
                    cm.setCookie("${VahanConstants.VAHAN_ORIGIN}/vltdmaker", "$name=; Max-Age=0; Path=/vltdmaker; Secure")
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

        val curUrl = vahanWebView.url.orEmpty()
        val isUnauthPage = curUrl.isBlank() || AutomationEngine.isVahanSessionExpiredUrl(curUrl)
        if (NetworkResilience.isViewExpiredAlert(detail)) {
            if (now - lastVahanViewExpiredReloadMs > 30_000L) {
                vahanViewExpiredReloadCount = 0
            }
            if (vahanViewExpiredReloadCount < 2) {
                vahanViewExpiredReloadCount++
                lastVahanViewExpiredReloadMs = now
                if (isUnauthPage) {
                    clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
                    Toast.makeText(
                        this,
                        "Vahan login token expired — refreshing page automatically...",
                        Toast.LENGTH_SHORT
                    ).show()
                    vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
                } else if (UrlValidator.isTrustedVahanUrl(curUrl)) {
                    Toast.makeText(
                        this,
                        "Vahan page state expired — reloading current page...",
                        Toast.LENGTH_SHORT
                    ).show()
                    vahanWebView.loadUrl(curUrl)
                }
                return
            }
        }

        if (isUnauthPage) {
            clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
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
        val resolved = UrlValidator.resolveAgainst(vahanWebView.url, popupUrl)
        if (::engine.isInitialized &&
            engine.tryConsumeReceiptDownload(resolved, mimeType, contentDisposition)
        ) {
            return
        }
        handleStandaloneReceiptDownload(resolved, vahanWebView.settings.userAgentString)
    }

    private fun handleStandalonePrintReceipt() {
        if (currentJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if ((now - lastStandalonePrintMs) < STANDALONE_DOWNLOAD_DEDUP_MS) return
        if (standaloneDownloadJob?.isActive == true) {
            Toast.makeText(this, "A receipt PDF capture is already in progress.", Toast.LENGTH_SHORT).show()
            return
        }
        lastStandalonePrintMs = now
        ensureLegacyStoragePermissionIfNeeded()

        val fallbackVeh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
            .ifBlank { currentPrimaryVehicleNo() }
            .ifBlank { "VEHICLE" }

        standaloneDownloadJob = lifecycleScope.launch {
            onStatus("Saving single-page A4 Fitment Receipt PDF...", BannerSeverity.RUNNING, currentJob?.isActive == true)
            val res = engine.captureCurrentPrintableReceipt(
                fallbackVehicleNo = fallbackVeh,
                preferHint = true
            )
            runUiIfAlive {
                val running = currentJob?.isActive == true
                res.onSuccess { entry ->
                    val resolvedVeh = LocalMediaStorage.extractVehicleFromReceiptFileName(entry.displayName)
                    if (!resolvedVeh.isNullOrBlank()) {
                        withProgrammaticUpdate { binding.etReceiptVehicleNo.setText(resolvedVeh) }
                    }
                    onReceiptPdfSaved(entry)
                    saveDraftInputs()
                    val sizeKb = ((entry.sizeBytes + 1023L) / 1024L).coerceAtLeast(1L)
                    onStatus(
                        "Saved A4 PDF ($sizeKb KB): ${entry.publicLocation}",
                        BannerSeverity.SUCCESS,
                        running
                    )
                }.onFailure { ex ->
                    onStatus("Could not save receipt PDF: ${ex.message}", BannerSeverity.ERROR, running)
                }
            }
        }
    }

    private fun handleStandaloneReceiptDownload(resolvedUrl: String, userAgent: String?) {
        // Never hijack or cancel a running automation workflow with a standalone download trigger
        if (currentJob?.isActive == true) return
        val isDirectUrl = UrlValidator.isTrustedVahanDownloadUrl(resolvedUrl)
        val isBlobOrData = UrlValidator.isTrustedVahanBlobUrl(resolvedUrl) ||
            UrlValidator.isPdfDataUrl(resolvedUrl)
        if (!isDirectUrl && !isBlobOrData) {
            onStatus(
                "Blocked untrusted receipt download URL.",
                BannerSeverity.WARNING,
                isRunning = false
            )
            return
        }
        // Vahan's Fitment Certificate is an HTML printable page (printFitmentReceipt.xhtml), NOT a raw PDF file!
        // Open it directly inside vahanWebView so the user sees the certificate and can tap Print to save A4 PDF.
        val looksHtmlReceiptPage = isDirectUrl && (
            resolvedUrl.contains("printFitmentReceipt", ignoreCase = true) ||
                (resolvedUrl.contains(".xhtml", ignoreCase = true) &&
                    !resolvedUrl.contains("dynamiccontent", ignoreCase = true) &&
                    !resolvedUrl.contains("pfdrid", ignoreCase = true))
            )
        if (looksHtmlReceiptPage) {
            vahanWebView.loadUrl(resolvedUrl)
            onStatus(
                "Opened Fitment Certificate — tap Print on page to save single-page A4 PDF.",
                BannerSeverity.INFO,
                isRunning = false
            )
            return
        }
        val now = System.currentTimeMillis()
        if (resolvedUrl == lastStandaloneDownloadUrl &&
            (now - lastStandaloneDownloadMs) < STANDALONE_DOWNLOAD_DEDUP_MS
        ) {
            return
        }
        if (standaloneDownloadJob?.isActive == true) {
            Toast.makeText(this, "A receipt download is already in progress.", Toast.LENGTH_SHORT).show()
            return
        }
        lastStandaloneDownloadUrl = resolvedUrl
        lastStandaloneDownloadMs = now

        ensureLegacyStoragePermissionIfNeeded()
        val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
            .ifBlank { currentPrimaryVehicleNo() }
            .ifBlank { "VEHICLE" }
        val referer = vahanWebView.url
        standaloneDownloadJob = lifecycleScope.launch {
            onStatus("Downloading receipt PDF for $veh...", BannerSeverity.RUNNING, currentJob?.isActive == true)
            val res = if (isBlobOrData) {
                engine.fetchStandaloneReceiptViaBridge(resolvedUrl, veh)
            } else {
                storage.downloadAndRenameReceiptPdf(resolvedUrl, userAgent, veh, refererUrl = referer)
            }
            runUiIfAlive {
                val running = currentJob?.isActive == true
                res.onSuccess { entry ->
                    onReceiptPdfSaved(entry)
                    onStatus("Saved: ${entry.publicLocation}", BannerSeverity.SUCCESS, running)
                }.onFailure { ex ->
                    val isHtmlResp = ex.message?.contains("HTML instead of PDF", ignoreCase = true) == true
                    if (isHtmlResp && isDirectUrl && UrlValidator.isTrustedVahanUrl(resolvedUrl)) {
                        // Load HTML response cleanly in Browser tab instead of failing with HTML-instead-of-PDF error
                        vahanWebView.loadUrl(resolvedUrl)
                        onStatus(
                            "Opened page in Browser — tap Print on certificate (or log in if expired).",
                            BannerSeverity.INFO,
                            running
                        )
                    } else {
                        onStatus("Download failed: ${ex.message}", BannerSeverity.ERROR, running)
                    }
                }
            }
        }
    }

    private fun isConfirmedSessionExpired(snap: KeepAliveSnapshot): Boolean =
        !snap.sessionAlive && !snap.running &&
            (snap.lastPingOkMs > 0L || snap.lastDetail.isNotBlank())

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
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (VahanSessionKeepAliveState.snapshot.running) return
        requestNotificationPermissionIfNeeded()
        val ua = if (::vahanWebView.isInitialized) {
            NetworkResilience.sanitizeWebViewUserAgent(vahanWebView.settings.userAgentString)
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
            runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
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

        val curUrl = if (::vahanWebView.isInitialized) vahanWebView.url.orEmpty() else ""
        if (isConfirmedSessionExpired(snap)) {
            binding.tvSessionBadge.text = getString(R.string.session_badge_default)
            binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_warning))
        } else if (isVahanLoggedInUrl(curUrl) && snap.sessionAlive) {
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
        val ua = runCatching {
            NetworkResilience.sanitizeWebViewUserAgent(vahanWebView.settings.userAgentString)
        }.getOrDefault(VahanSessionKeepAliveState.cachedUserAgent)
        lifecycleScope.launch {
            val res = try {
                withContext(Dispatchers.IO) { VahanKeepAliveClient.pingAsync(ua) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                CrashGuard.recordHandledThrowable(applicationContext, "triggerImmediateNativeKeepAlive", ex)
                return@launch
            }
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
                        updateVahanSessionBadge(vahanWebView.url.orEmpty())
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
            PortalTab.GPSBULL -> when {
                url.contains("/ota/remote", true) -> "GPSBull OTA • Remote Access / Live Console"
                url.contains("/ota/send", true) -> "GPSBull OTA • Send Command ready"
                else -> "GPSBull OTA Portal ready"
            }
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
            dismissAlertBannerNow()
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
            binding.sectionSimulator.visibility = if (checkedId == R.id.btnModeSimulator) View.VISIBLE else View.GONE
            binding.sectionReceipt.visibility = if (checkedId == R.id.btnModeReceipt) View.VISIBLE else View.GONE
        }
    }

    private enum class MainTab { AUTOMATION, BROWSER, SETTINGS }

    private fun showMainTab(tab: MainTab, syncBottomNav: Boolean = true) {
        val prevTab = when {
            binding.tabBrowser.visibility == View.VISIBLE -> MainTab.BROWSER
            binding.tabSettings.visibility == View.VISIBLE -> MainTab.SETTINGS
            else -> MainTab.AUTOMATION
        }
        if (prevTab != tab && isImeVisible) {
            hideSoftKeyboard()
        }
        // Keep Browser tab INVISIBLE (not GONE) so WebViews stay live and measurable for screenshots
        binding.tabAutomation.visibility = if (tab == MainTab.AUTOMATION) View.VISIBLE else View.GONE
        binding.tabBrowser.visibility = if (tab == MainTab.BROWSER) View.VISIBLE else View.INVISIBLE
        binding.tabSettings.visibility = if (tab == MainTab.SETTINGS) View.VISIBLE else View.GONE
        updateImeFocusMode(isImeVisible)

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

    private fun ensureGpsBullWebViewLoaded() {
        if (gpsBullLoadedOnce || !::gpsBullWebView.isInitialized) return
        gpsBullLoadedOnce = true
        gpsBullWebView.loadUrl(VahanConstants.GPSBULL_OTA_SEND_URL)
    }

    private fun switchPortalInternal(tab: PortalTab) {
        activePortal = tab
        if (tab == PortalTab.GPSBULL) {
            ensureGpsBullWebViewLoaded()
        }
        vahanWebView.visibility = if (tab == PortalTab.VAHAN) View.VISIBLE else View.INVISIBLE
        gpsBullWebView.visibility = if (tab == PortalTab.GPSBULL) View.VISIBLE else View.INVISIBLE

        val activeWv = if (tab == PortalTab.VAHAN) vahanWebView else gpsBullWebView
        val prog = activeWv.progress
        binding.webProgressBar.progress = prog
        binding.webProgressBar.visibility = if (prog in 1..99) View.VISIBLE else View.GONE

        updateBrowserStatusText(tab, activeWv.url.orEmpty())
    }

    private fun cancelAlertAutoDismiss() {
        alertAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        alertAutoDismissRunnable = null
    }

    private fun dismissAlertBannerNow() {
        cancelAlertAutoDismiss()
        if (!::binding.isInitialized) return
        binding.persistentAlertBanner.animate().cancel()
        binding.persistentAlertBanner.translationX = 0f
        binding.persistentAlertBanner.alpha = 1f
        binding.persistentAlertBanner.visibility = View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSwipeToDismissAlert() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        var swiping = false
        val swipeListener = View.OnTouchListener { _, event ->
            val card = binding.persistentAlertBanner
            if (card.visibility != View.VISIBLE) return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    swiping = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!swiping && kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.2f) {
                        swiping = true
                        cancelAlertAutoDismiss()
                    }
                    if (swiping) {
                        card.translationX = dx
                        val width = card.width.coerceAtLeast(300).toFloat()
                        card.alpha = (1f - (kotlin.math.abs(dx) / (width * 0.85f))).coerceIn(0.15f, 1f)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!swiping) return@OnTouchListener false
                    val dx = event.rawX - downX
                    val threshold = (card.width * 0.25f).coerceAtLeast(80f * resources.displayMetrics.density)
                    if (kotlin.math.abs(dx) >= threshold) {
                        val targetX = if (dx >= 0f) card.width.toFloat() else -card.width.toFloat()
                        card.animate()
                            .translationX(targetX)
                            .alpha(0f)
                            .setDuration(180L)
                            .withEndAction { dismissAlertBannerNow() }
                            .start()
                    } else {
                        card.animate()
                            .translationX(0f)
                            .alpha(1f)
                            .setDuration(150L)
                            .start()
                        scheduleAlertAutoDismiss()
                    }
                    swiping = false
                    true
                }
                else -> false
            }
        }
        binding.persistentAlertBanner.setOnTouchListener(swipeListener)
        binding.tvPersistentAlertBody.setOnTouchListener(swipeListener)
    }

    private fun scheduleAlertAutoDismiss() {
        cancelAlertAutoDismiss()
        val runnable = Runnable {
            if (!isFinishing && !isDestroyed && ::binding.isInitialized &&
                binding.persistentAlertBanner.visibility == View.VISIBLE
            ) {
                binding.persistentAlertBanner.animate()
                    .alpha(0f)
                    .setDuration(220L)
                    .withEndAction { dismissAlertBannerNow() }
                    .start()
            }
        }
        alertAutoDismissRunnable = runnable
        mainHandler.postDelayed(runnable, ALERT_AUTO_DISMISS_MS)
    }

    private fun showPersistentAlert(title: String, body: String, isError: Boolean = true) {
        val strokeColor = ContextCompat.getColor(this, if (isError) R.color.vltd_error else R.color.vltd_warning)
        val bgColor = ContextCompat.getColor(this, if (isError) R.color.vltd_error_bg else R.color.vltd_warning_bg)
        binding.persistentAlertBanner.animate().cancel()
        binding.persistentAlertBanner.translationX = 0f
        binding.persistentAlertBanner.alpha = 1f
        binding.persistentAlertBanner.setCardBackgroundColor(bgColor)
        binding.persistentAlertBanner.strokeColor = strokeColor
        binding.tvPersistentAlertTitle.setTextColor(strokeColor)
        binding.btnDismissAlert.setTextColor(strokeColor)
        binding.tvPersistentAlertTitle.text = title
        binding.tvPersistentAlertBody.text = body
        binding.tvPersistentAlertBody.scrollTo(0, 0)
        binding.persistentAlertBanner.visibility = View.VISIBLE
        scheduleAlertAutoDismiss()
    }

    // ==================== PORTAL SESSION CARD ====================

    private fun setupSessionCard() {
        // Always open Vahan when user taps Open Browser
        binding.btnOpenLoginBrowser.setOnClickListener { openBrowserPortal(PortalTab.VAHAN) }

        binding.btnClearAllTabs.setOnClickListener {
            clearAddVltdAndActivationFields()
        }

        // Sync Bull / Traxsmart Vahan login profile toggle inside Portal Sessions
        withProgrammaticUpdate {
            val activeId = if (prefs.activeVahanProfile == VahanLoginProfile.TRAXSMART) {
                R.id.btnProfileTraxsmart
            } else {
                R.id.btnProfileBull
            }
            binding.toggleVahanProfile.check(activeId)
        }
        binding.toggleVahanProfile.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isProgrammaticUpdate) return@addOnButtonCheckedListener
            val profile = if (checkedId == R.id.btnProfileTraxsmart) {
                VahanLoginProfile.TRAXSMART
            } else {
                VahanLoginProfile.BULL
            }
            applyActiveVahanProfile(profile, showToast = true)
        }

        binding.btnVerifySession.setOnClickListener {
            val url = vahanWebView.url.orEmpty()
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
        vahanRetryJob?.cancel()
        gpsBullRetryJob?.cancel()
        simPushJob?.cancel()
        clearReceiptChunkBuffer()
        // Keep cancelling Job in currentJob so finally resets isAutomationBusy and any next job awaits cancelAndJoin()
        currentJob?.cancel()
        setRunningButtonsVisible(false)
        onStatus("Automation stopped by user.", BannerSeverity.WARNING, isRunning = false)
    }

    private fun setRunningButtonsVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.btnStopAutomation.visibility = vis
        binding.btnBrowserStop.visibility = vis
    }

    // ==================== SECTION 1: ADD NEW VLTD ====================

    private fun readClipboardTextSafe(): String = runCatching {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        if (!clipboard.hasPrimaryClip()) return ""
        val clip = clipboard.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        clip.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
    }.getOrDefault("")

    @SuppressLint("ClickableViewAccessibility")
    private fun enableInnerScroll(view: View) {
        view.setOnTouchListener { v, event ->
            if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                val disallow = event.actionMasked != MotionEvent.ACTION_UP &&
                    event.actionMasked != MotionEvent.ACTION_CANCEL
                v.parent?.requestDisallowInterceptTouchEvent(disallow)
            }
            false
        }
    }

    private fun showDropdownSafely(
        view: AutoCompleteTextView,
        adapter: SubstringSelectAdapter
    ) {
        view.post {
            if (!isFinishing && !isDestroyed && view.isAttachedToWindow && view.isShown && view.windowToken != null) {
                adapter.resetFilter()
                runCatching { view.showDropDown() }
            }
        }
    }

    private fun attachDropdownFocusHelper(
        view: AutoCompleteTextView,
        adapterProvider: () -> SubstringSelectAdapter?
    ) {
        val existingListener = view.onFocusChangeListener
        view.setOnFocusChangeListener { v, hasFocus ->
            existingListener?.onFocusChange(v, hasFocus)
            if (hasFocus) {
                adapterProvider()?.let { showDropdownSafely(view, it) }
            }
        }
    }

    private fun setupAddVltdSection() {
        val stateAdapter = SubstringSelectAdapter(this, VahanConstants.INDIAN_STATES) { selectedStateLabel }
        binding.actvState.threshold = 1
        binding.actvState.setAdapter(stateAdapter)
        withProgrammaticUpdate {
            binding.actvState.setText(VahanConstants.DEFAULT_VAHAN_STATE_LABEL, false)
        }
        attachDropdownFocusHelper(binding.actvState) { stateAdapter }
        binding.actvState.setOnItemClickListener { _, _, position, _ ->
            val opt = stateAdapter.getItem(position) ?: return@setOnItemClickListener
            selectedStateCode = opt.code
            selectedStateLabel = opt.label
            withProgrammaticUpdate {
                binding.actvState.setText(opt.label, false)
            }
            stateAdapter.resetFilter()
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
                if (selectedRtoCode.isNotEmpty() || selectedRtoLabel.isNotEmpty() || !binding.actvRto.text.isNullOrEmpty()) {
                    bindRtoAdapterForState("", resetSelection = true)
                }
            }
            updateParsedPreview()
        })

        attachDropdownFocusHelper(binding.actvRto) { currentRtoAdapter }
        bindRtoAdapterForState(selectedStateCode, resetSelection = false)
        enableInnerScroll(binding.etRawDetails)

        binding.btnPasteDetails.setOnClickListener {
            val clip = readClipboardTextSafe()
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
                        binding.etSimImei.setText("")
                        binding.etActvCode.setText("")
                    }
                    lastKnownVahanSerial = directSerial
                }
                updateSimulatorFilterSummary()
                updateParsedPreview()
            }
        }

        binding.btnClearDetails.setOnClickListener {
            lastKnownVahanSerial = ""
            withProgrammaticUpdate {
                binding.etRawDetails.setText("")
                binding.etVahanSerial.setText("")
                binding.etActImei.setText("")
                binding.etSimImei.setText("")
                binding.etActvCode.setText("")
            }
            updateSimulatorFilterSummary()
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
                        binding.etVahanSerial.setSelection(binding.etVahanSerial.text?.length ?: 0)
                        if (parsed.imei.isNotBlank()) {
                            val imei15 = parsed.imei.take(15)
                            binding.etActImei.setText(imei15)
                            binding.etSimImei.setText(imei15)
                        }
                        if (lastKnownVahanSerial.isNotBlank() && clean != lastKnownVahanSerial) {
                            binding.etActvCode.setText("")
                        }
                    }
                    lastKnownVahanSerial = clean
                    updateSimulatorFilterSummary()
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
                        binding.etSimImei.setText("")
                    }
                }
                updateSimulatorFilterSummary()
            }
            lastKnownVahanSerial = cleaned
            updateParsedPreview()
        })

        binding.btnVehiclePaste.setOnClickListener {
            val clip = readClipboardTextSafe()
            val cleaned = clip.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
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
            simCoordsManuallyPinned = false
            withProgrammaticUpdate {
                binding.etOldRegNo.setText("")
                binding.etChassisNo.setText("")
                binding.etEngineLast5.setText("")
                binding.etActVehicleNo.setText("")
                binding.etReceiptVehicleNo.setText("")
                binding.etSimVehicleReg.setText("")
            }
            updateSimulatorFilterSummary()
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
                syncVehicleNoAcrossTabs(txt.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), ""))
            }
            updateParsedPreview()
        })
        binding.etChassisNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            if (binding.btnNewVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), ""))
            }
            updateParsedPreview()
        })
        binding.etEngineLast5.addTextChangedListener(simpleAfterTextChanged {
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            updateParsedPreview()
        })
        binding.etEngineLast5.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !isProgrammaticUpdate) {
                val raw = binding.etEngineLast5.text?.toString().orEmpty()
                val last5 = WhatsAppDetailsParser.extractEngineLast5(raw)
                if (raw.trim().uppercase(Locale.US) != last5 && last5.isNotEmpty()) {
                    withProgrammaticUpdate { binding.etEngineLast5.setText(last5) }
                    updateParsedPreview()
                }
            }
        }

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
            val rawEng = binding.etEngineLast5.text?.toString().orEmpty()
            val eng5 = WhatsAppDetailsParser.extractEngineLast5(rawEng)
            if (isNew && eng5.isNotEmpty() && rawEng.trim().uppercase(Locale.US) != eng5) {
                withProgrammaticUpdate { binding.etEngineLast5.setText(eng5) }
                updateParsedPreview()
            }
            val input = AddVltdInput(
                vahanSerial = serial,
                regType = if (isNew) RegistrationType.NEW_VEHICLE else RegistrationType.OLD_VEHICLE,
                oldRegNo = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase(Locale.US),
                chassisNo = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase(Locale.US),
                engineLast5 = eng5,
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
        val wv = if (portal == PortalTab.VAHAN) vahanWebView else gpsBullWebView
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
        val isGujarat = stateCode == "GJ"
        val items = if (isGujarat) {
            VahanConstants.GUJARAT_RTOS
        } else {
            listOf(SelectOption("", "-- Select RTO on Vahan page --"))
        }
        findTextInputLayout(binding.actvRto)?.hint = getString(
            if (isGujarat) R.string.hint_select_rto else R.string.hint_select_rto_other
        )
        if (resetSelection) {
            selectedRtoCode = ""
            selectedRtoLabel = ""
            withProgrammaticUpdate {
                binding.actvRto.setText("", false)
            }
        }
        val rtoAdapter = SubstringSelectAdapter(this, items) { selectedRtoLabel }
        currentRtoAdapter = rtoAdapter
        binding.actvRto.threshold = 1
        binding.actvRto.setAdapter(rtoAdapter)
        binding.actvRto.setOnItemClickListener { _, _, position, _ ->
            val opt = rtoAdapter.getItem(position) ?: return@setOnItemClickListener
            selectedRtoCode = opt.code
            selectedRtoLabel = if (opt.code.isNotBlank()) opt.label else ""
            withProgrammaticUpdate {
                binding.actvRto.setText(if (opt.code.isNotBlank()) opt.label else "", false)
            }
            rtoAdapter.resetFilter()
            if (!simCoordsManuallyPinned && opt.code.isNotBlank()) {
                RtoCoordinates.getByCode(opt.code)?.let { applySimulatorRto(it, persist = true) }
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
        val prevSerial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase(Locale.US)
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
                    val imei15 = parsed.imei.take(15)
                    binding.etActImei.setText(imei15)
                    binding.etSimImei.setText(imei15)
                }
            }
            if (serialChanged || imeiChanged) {
                binding.etActvCode.setText("")
                detectedDeviceMobile1 = ""
                detectedDeviceMobile2 = ""
            }
            if (parsed.phone1.isNotBlank()) {
                detectedDeviceMobile1 = parsed.phone1
                detectedDeviceMobile2 = parsed.phone2
            }
        }
        refreshManualActvCommandUi()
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
        if (parsedMatchesSerial && parsed.phone1.isNotBlank()) {
            val phones = listOf(parsed.phone1, parsed.phone2).filter { it.isNotBlank() }.joinToString(" / ")
            lines.add("SIM Nos  : $phones")
        }
        if (isNew) {
            val ch = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase(Locale.US)
            val eng = WhatsAppDetailsParser.extractEngineLast5(binding.etEngineLast5.text?.toString().orEmpty())
            lines.add("Vehicle  : New | Chassis: ${ch.ifBlank { "-" }} | Eng5: ${eng.ifBlank { "-" }}")
            lines.add("State/RTO: $stateDisplay / $rtoLabel")
        } else {
            val reg = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase(Locale.US)
            lines.add("Vehicle  : Old | Reg: ${reg.ifBlank { "(enter Reg No)" }}")
        }
        binding.tvParsedPreview.text = lines.joinToString("\n")
    }

    // ==================== SECTION 2: VLTD ACTIVATION & OTA ====================

    private fun setupActivationSection() {
        binding.switchAutoSimulate.isChecked = prefs.autoSimulatePackets
        binding.switchEnableGpsBullOta.isChecked = prefs.gpsBullOtaEnabled
        updateActivationRunButtonLabel()

        binding.switchAutoSimulate.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            prefs.autoSimulatePackets = isChecked
            withProgrammaticUpdate {
                binding.switchSettingsAutoSimulate.isChecked = isChecked
            }
            updateActivationRunButtonLabel()
        }

        binding.switchEnableGpsBullOta.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            prefs.gpsBullOtaEnabled = isChecked
            if (isChecked) ensureGpsBullWebViewLoaded()
            withProgrammaticUpdate {
                binding.switchSettingsGpsBullOta.isChecked = isChecked
            }
            updateActivationRunButtonLabel()
        }

        binding.btnActVehiclePaste.setOnClickListener {
            val clip = readClipboardTextSafe()
            val cleaned = clip.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
            if (cleaned.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val veh = cleaned.take(30)
            withProgrammaticUpdate {
                binding.etActVehicleNo.setText(veh)
                binding.etReceiptVehicleNo.setText(veh)
                binding.etSimVehicleReg.setText(veh)
            }
            autoMatchSimulatorRtoFromVehicleReg(veh)
            saveDraftInputs()
        }

        binding.btnActClearAll.setOnClickListener {
            simCoordsManuallyPinned = false
            detectedDeviceMobile1 = ""
            detectedDeviceMobile2 = ""
            VltdSimulatorState.clearActivationChecks()
            withProgrammaticUpdate {
                binding.etActVehicleNo.setText("")
                binding.etActImei.setText("")
                binding.etActvCode.setText("")
                binding.etCustomerName.setText("")
                binding.etCustomerMobile.setText("")
                binding.etSimVehicleReg.setText("")
                binding.etSimImei.setText("")
            }
            resetActivationStatusChips()
            refreshManualActvCommandUi()
            updateSimulatorFilterSummary()
            saveDraftInputs()
        }

        binding.etActVehicleNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val cleaned = txt.trim().uppercase(Locale.US)
            withProgrammaticUpdate {
                if (binding.etReceiptVehicleNo.text?.toString()?.trim().orEmpty() != cleaned) {
                    binding.etReceiptVehicleNo.setText(cleaned)
                }
                if (binding.etSimVehicleReg.text?.toString()?.trim().orEmpty() != cleaned) {
                    binding.etSimVehicleReg.setText(cleaned)
                }
            }
            if (cleaned.isNotBlank()) {
                autoMatchSimulatorRtoFromVehicleReg(cleaned)
            }
            updateSimulatorFilterSummary()
        })

        binding.etActImei.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val cleaned = txt.trim()
            if (binding.etSimImei.text?.toString()?.trim().orEmpty() != cleaned) {
                withProgrammaticUpdate {
                    binding.etSimImei.setText(cleaned)
                }
            }
            updateSimulatorFilterSummary()
        })

        binding.etActvCode.addTextChangedListener(simpleAfterTextChanged { _ ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            refreshManualActvCommandUi()
        })

        binding.btnCopyActvCommand.setOnClickListener {
            val code6 = binding.etActvCode.text?.toString().orEmpty().trim()
            val cmd = WhatsAppDetailsParser.buildManualActvCommand(
                actvCode = code6,
                fallbackTarget = prefs.manualActvTargetNumber
            )
            if (cmd.isBlank()) {
                Toast.makeText(this, "6-digit ACTV code not detected yet — tap Check Status first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyTextToClipboard("VLTD ACTV Command", cmd)
            Toast.makeText(this, "Copied: $cmd", Toast.LENGTH_SHORT).show()
        }

        binding.btnCopyDeviceMobile1.setOnClickListener {
            val num = detectedDeviceMobile1.trim()
            if (num.isBlank()) {
                Toast.makeText(this, "Mobile 1 not detected yet — tap Check Status or paste *Details*.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyTextToClipboard("VLTD Device Mobile 1", num)
            Toast.makeText(this, "Copied Mobile 1: $num", Toast.LENGTH_SHORT).show()
        }

        binding.btnCopyDeviceMobile2.setOnClickListener {
            val num = detectedDeviceMobile2.trim()
            if (num.isBlank()) {
                Toast.makeText(this, "Mobile 2 not detected yet — tap Check Status or paste *Details*.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            copyTextToClipboard("VLTD Device Mobile 2", num)
            Toast.makeText(this, "Copied Mobile 2: $num", Toast.LENGTH_SHORT).show()
        }

        binding.btnCopyBothDeviceMobiles.setOnClickListener {
            val nums = listOf(detectedDeviceMobile1.trim(), detectedDeviceMobile2.trim()).filter { it.isNotBlank() }
            if (nums.isEmpty()) return@setOnClickListener
            val joined = nums.joinToString("\n")
            copyTextToClipboard("VLTD Device Mobiles", joined)
            Toast.makeText(this, "Copied both numbers: ${nums.joinToString(", ")}", Toast.LENGTH_SHORT).show()
        }
        refreshManualActvCommandUi()

        binding.btnCheckStatus.setOnClickListener {
            val veh = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase(Locale.US)
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            saveDraftInputs()
            runExclusiveJob { engine.checkActivationStatus(veh) }
        }

        binding.btnRunEsimOta.setOnClickListener {
            val veh = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase(Locale.US)
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            val imei = binding.etActImei.text?.toString().orEmpty().trim()
            val actv = binding.etActvCode.text?.toString().orEmpty().trim()
            val custName = binding.etCustomerName.text?.toString().orEmpty().trim()
            val custMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
            val autoPoll = binding.switchAutoMonitor.isChecked
            val autoSim = binding.switchAutoSimulate.isChecked
            val activeProfile = prefs.activeVahanProfile
            val enableOta = activeProfile == VahanLoginProfile.BULL && binding.switchEnableGpsBullOta.isChecked
            persistSimulatorInputsFromUi()
            saveDraftInputs()
            val endpoint = readSimulatorEndpointFromUi()
            val (lat, lon) = readSimulatorLatLonFromUi()
            runExclusiveJob {
                engine.runEsimAndOtaFlow(
                    vehicleNo = veh,
                    overrideImei = imei,
                    overrideActvCode = actv,
                    customerName = custName,
                    customerMobile = custMobile,
                    autoPollForSevenGreen = autoPoll,
                    autoSimulatePackets = autoSim,
                    enableGpsBullOta = enableOta,
                    activeProfile = activeProfile,
                    simulatorEndpoint = endpoint,
                    simulatorLat = lat,
                    simulatorLon = lon
                )
            }
        }

        binding.btnActPushFivePackets.setOnClickListener {
            val veh = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase(Locale.US)
            val imei = binding.etActImei.text?.toString().orEmpty().trim()
            val custMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
            if (veh.isBlank() && imei.isBlank()) {
                onStatus("Enter Vehicle Reg No or Target IMEI first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            persistSimulatorInputsFromUi()
            saveDraftInputs()
            val endpoint = readSimulatorEndpointFromUi()
            val (lat, lon) = readSimulatorLatLonFromUi()
            runExclusiveJob {
                engine.pushAllFivePacketsAndRefresh(
                    vehicleNo = veh,
                    overrideImei = imei,
                    customerMobile = custMobile,
                    simulatorEndpoint = endpoint,
                    simulatorLat = lat,
                    simulatorLon = lon
                )
            }
        }

        binding.btnFillFinalActivation.setOnClickListener {
            val custName = binding.etCustomerName.text?.toString().orEmpty().trim()
            val custMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
            saveDraftInputs()
            runExclusiveJob { engine.fillFinalActivationDetails(custName, custMobile) }
        }
    }

    private fun updateActivationRunButtonLabel() {
        val isTraxsmart = prefs.activeVahanProfile == VahanLoginProfile.TRAXSMART
        binding.switchEnableGpsBullOta.isEnabled = !isTraxsmart
        binding.switchEnableGpsBullOta.alpha = if (isTraxsmart) 0.45f else 1f
        val autoSim = binding.switchAutoSimulate.isChecked
        val enableOta = !isTraxsmart && binding.switchEnableGpsBullOta.isChecked
        val resId = when {
            isTraxsmart -> R.string.btn_run_traxsmart_manual_actv
            enableOta && autoSim -> R.string.btn_run_esim_ota_with_gpsbull
            enableOta -> R.string.btn_run_esim_ota_only
            autoSim -> R.string.btn_run_esim_ota
            else -> R.string.btn_run_monitor_only
        }
        binding.btnRunEsimOta.setText(resId)
        refreshManualActvCommandUi()
    }

    private fun copyTextToClipboard(label: String, text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
        }
    }

    private fun refreshManualActvCommandUi(detectedCommand: String = "") {
        if (!::binding.isInitialized) return
        val isTraxsmart = prefs.activeVahanProfile == VahanLoginProfile.TRAXSMART
        val code6 = binding.etActvCode.text?.toString().orEmpty().trim()
        val cmd = detectedCommand.trim().ifBlank {
            WhatsAppDetailsParser.buildManualActvCommand(
                actvCode = code6,
                fallbackTarget = prefs.manualActvTargetNumber
            )
        }
        val m1 = detectedDeviceMobile1.trim()
        val m2 = detectedDeviceMobile2.trim()
        val hasAnyMobile = m1.isNotBlank() || m2.isNotBlank()
        val shouldShow = isTraxsmart || cmd.isNotBlank() || hasAnyMobile
        binding.layoutManualActvCommand.visibility = if (shouldShow) View.VISIBLE else View.GONE
        binding.tvManualActvCommand.text = cmd.ifBlank {
            "ACTV,______,${prefs.manualActvTargetNumber}"
        }
        binding.btnCopyActvCommand.isEnabled = cmd.isNotBlank()
        binding.btnCopyActvCommand.alpha = if (cmd.isNotBlank()) 1f else 0.45f

        val showMobilesSection = isTraxsmart || hasAnyMobile
        binding.dividerDeviceMobiles.visibility = if (showMobilesSection) View.VISIBLE else View.GONE
        binding.layoutDeviceMobilesSection.visibility = if (showMobilesSection) View.VISIBLE else View.GONE
        binding.tvDeviceMobile1.text = m1.ifBlank { getString(R.string.device_mobile_placeholder) }
        binding.btnCopyDeviceMobile1.isEnabled = m1.isNotBlank()
        binding.btnCopyDeviceMobile1.alpha = if (m1.isNotBlank()) 1f else 0.45f
        binding.tvDeviceMobile2.text = m2.ifBlank { getString(R.string.device_mobile_placeholder) }
        binding.btnCopyDeviceMobile2.isEnabled = m2.isNotBlank()
        binding.btnCopyDeviceMobile2.alpha = if (m2.isNotBlank()) 1f else 0.45f
        binding.btnCopyBothDeviceMobiles.visibility =
            if (m1.isNotBlank() && m2.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun applyActiveVahanProfile(profile: VahanLoginProfile, showToast: Boolean) {
        prefs.activeVahanProfile = profile
        withProgrammaticUpdate {
            binding.toggleVahanProfile.check(
                if (profile == VahanLoginProfile.TRAXSMART) R.id.btnProfileTraxsmart else R.id.btnProfileBull
            )
            binding.toggleSettingsVahanProfile.check(
                if (profile == VahanLoginProfile.TRAXSMART) R.id.btnSettingsProfileTraxsmart else R.id.btnSettingsProfileBull
            )
            binding.etVahanUser.setText(prefs.getVahanUsername(profile))
            binding.etVahanPass.setText("")
        }
        updateVahanLoginStatus()
        updateActivationRunButtonLabel()
        if (UrlValidator.isTrustedVahanLoginUrl(vahanWebView.url) && prefs.hasVahanLogin(profile)) {
            autoFillVahanLoginOnPage(showToast = false, forceRefill = true)
        }
        if (showToast) {
            val modeHint = if (profile == VahanLoginProfile.TRAXSMART) {
                "Switched to Traxsmart (Manual ACTV mode)"
            } else {
                "Switched to Bull (Auto GPSBull OTA available)"
            }
            Toast.makeText(this, modeHint, Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearAddVltdAndActivationFields() {
        simCoordsManuallyPinned = false
        lastKnownVahanSerial = ""
        detectedDeviceMobile1 = ""
        detectedDeviceMobile2 = ""
        selectedRtoCode = ""
        selectedRtoLabel = ""
        VltdSimulatorState.clearActivationChecks()
        withProgrammaticUpdate {
            binding.etRawDetails.setText("")
            binding.etVahanSerial.setText("")
            binding.etOldRegNo.setText("")
            binding.etChassisNo.setText("")
            binding.etEngineLast5.setText("")
            binding.actvRto.setText("", false)
            binding.etActVehicleNo.setText("")
            binding.etActImei.setText("")
            binding.etActvCode.setText("")
            binding.etCustomerName.setText("")
            binding.etCustomerMobile.setText("")
            binding.etSimVehicleReg.setText("")
            binding.etSimImei.setText("")
        }
        resetActivationStatusChips()
        refreshManualActvCommandUi()
        updateParsedPreview()
        updateSimulatorFilterSummary()
        saveDraftInputs()
        if (currentJob?.isActive != true) {
            hasActiveStatusMessage = false
            binding.tvLastStatus.text = ""
            binding.tvLastStatus.visibility = View.GONE
            binding.dividerStatusTop.visibility = View.GONE
        }
        Toast.makeText(this, "Cleared Add VLTD & Activation fields", Toast.LENGTH_SHORT).show()
    }

    // ==================== SECTION 2.5: VLTD PACKET SIMULATOR ====================

    private fun setupSimulatorSection() {
        binding.tvSimLogs.movementMethod = ScrollingMovementMethod()
        enableInnerScroll(binding.tvSimLogs)

        val rtoOptions = RtoCoordinates.RTO_LIST.map { SelectOption(it.code, it.toString()) }
        val adapter = SubstringSelectAdapter(this, rtoOptions) { selectedSimRtoLabel }
        simRtoAdapter = adapter
        binding.actvSimRto.threshold = 1
        binding.actvSimRto.setAdapter(adapter)
        attachDropdownFocusHelper(binding.actvSimRto) { simRtoAdapter }

        binding.actvSimRto.setOnItemClickListener { _, _, position, _ ->
            val opt = adapter.getItem(position) ?: return@setOnItemClickListener
            val rto = RtoCoordinates.getByCode(opt.code) ?: return@setOnItemClickListener
            simCoordsManuallyPinned = false
            applySimulatorRto(rto, persist = true)
            adapter.resetFilter()
        }
        binding.actvSimRto.addTextChangedListener(simpleAfterTextChanged { raw ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val trimmed = raw.trim()
            if (trimmed.equals(selectedSimRtoLabel, ignoreCase = true)) return@simpleAfterTextChanged
            val matched = RtoCoordinates.getByCode(trimmed)
                ?: RtoCoordinates.RTO_LIST.firstOrNull { it.toString().equals(trimmed, ignoreCase = true) }
            if (matched != null) {
                simCoordsManuallyPinned = false
                applySimulatorRto(matched, persist = true)
            }
        })

        loadSimulatorFieldsFromPrefs()

        val targetWatcher = simpleAfterTextChanged {
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            simFieldsDirty = true
            updateSimulatorTargetBanner()
        }
        binding.etSimHost.addTextChangedListener(targetWatcher)
        binding.etSimPrimaryPort.addTextChangedListener(targetWatcher)
        binding.etSimEmergencyPort.addTextChangedListener(targetWatcher)
        val simMetaWatcher = simpleAfterTextChanged {
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            simFieldsDirty = true
        }
        binding.etSimInterval.addTextChangedListener(simMetaWatcher)
        binding.etSimVendor.addTextChangedListener(simMetaWatcher)
        binding.etSimFirmware.addTextChangedListener(simMetaWatcher)

        binding.etSimImei.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val cleaned = txt.trim()
            if (binding.etActImei.text?.toString()?.trim().orEmpty() != cleaned) {
                withProgrammaticUpdate { binding.etActImei.setText(cleaned) }
            }
            updateSimulatorFilterSummary()
        })

        binding.etSimVehicleReg.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            val cleaned = txt.trim().uppercase(Locale.US)
            withProgrammaticUpdate {
                if (binding.etActVehicleNo.text?.toString()?.trim().orEmpty() != cleaned) {
                    binding.etActVehicleNo.setText(cleaned)
                }
                if (binding.etReceiptVehicleNo.text?.toString()?.trim().orEmpty() != cleaned) {
                    binding.etReceiptVehicleNo.setText(cleaned)
                }
            }
            if (cleaned.isNotBlank()) {
                autoMatchSimulatorRtoFromVehicleReg(cleaned)
            }
            updateSimulatorFilterSummary()
        })

        val coordWatcher = simpleAfterTextChanged {
            if (isProgrammaticUpdate) return@simpleAfterTextChanged
            simFieldsDirty = true
            val lat = binding.etSimLat.text?.toString()?.toDoubleOrNull()
            val lon = binding.etSimLon.text?.toString()?.toDoubleOrNull()
            if (lat != null && lon != null && lat.isFinite() && lon.isFinite() &&
                lat in -90.0..90.0 && lon in -180.0..180.0
            ) {
                simCoordsManuallyPinned = true
                val nearest = RtoCoordinates.findNearestRto(lat, lon)
                binding.tvSimRtoCoords.text = String.format(
                    Locale.US,
                    "GPS Target: %.6f°N, %.6f°E (Nearest: %s)",
                    lat,
                    lon,
                    nearest.name
                )
            }
        }
        binding.etSimLat.addTextChangedListener(coordWatcher)
        binding.etSimLon.addTextChangedListener(coordWatcher)

        binding.btnSimPasteExtractLink.setOnClickListener {
            var raw = binding.etSimLocationLink.text?.toString().orEmpty().trim()
            if (raw.isEmpty()) {
                val clip = readClipboardTextSafe().trim()
                if (clip.isNotEmpty()) {
                    raw = clip
                    binding.etSimLocationLink.setText(clip)
                }
            }
            if (raw.isEmpty()) {
                binding.tvSimLinkStatus.visibility = View.VISIBLE
                binding.tvSimLinkStatus.text = "Paste a Google Maps / WhatsApp link or coordinates first."
                binding.tvSimLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_warning))
                return@setOnClickListener
            }
            val coords = GeoLinkParser.extractCoordinates(raw)
            if (coords != null) {
                applyExtractedGeoCoordinates(coords.first, coords.second, sourceLabel = "Location link")
                binding.tvSimLinkStatus.visibility = View.VISIBLE
                binding.tvSimLinkStatus.text = String.format(
                    Locale.US,
                    "Extracted: %.6f°N, %.6f°E",
                    coords.first,
                    coords.second
                )
                binding.tvSimLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_success))
            } else {
                binding.tvSimLinkStatus.visibility = View.VISIBLE
                binding.tvSimLinkStatus.text = "Could not extract coordinates from that link."
                binding.tvSimLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_error))
            }
        }

        binding.btnSimStartStop.setOnClickListener {
            if (VltdSimulatorState.snapshot.running) {
                VltdSimulatorService.stop(applicationContext)
                logActivity("Stopped continuous VLTD packet simulator.")
                return@setOnClickListener
            }
            val config = buildSimulatorPacketConfigFromUi()
            if (config == null) {
                onStatus("Enter a valid Device IMEI before starting the simulator.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            val (pendingTypes, skippedGreen) = VltdSimulatorState.pendingAndSkippedFor(
                config.vehicleReg,
                config.imei
            )
            if (pendingTypes.isEmpty()) {
                onStatus(
                    "All 5/5 VLTD checks already GREEN (${skippedGreen.joinToString(",") { it.code }}) — no packets needed!",
                    BannerSeverity.SUCCESS,
                    isRunning = currentJob?.isActive == true
                )
                return@setOnClickListener
            }
            persistSimulatorInputsFromUi()
            saveDraftInputs()
            requestNotificationPermissionIfNeeded()
            val endpoint = readSimulatorEndpointFromUi()
            val intervalSec = binding.etSimInterval.text?.toString()?.toIntOrNull()?.coerceIn(2, 300)
                ?: prefs.simIntervalSeconds
            val started = VltdSimulatorService.start(applicationContext, endpoint, config, intervalSec)
            if (started) {
                // Cancel any in-flight manual push so two sockets never race on :9031
                simPushJob?.cancel()
                binding.btnSimPushAllFive.isEnabled = false
                endpoint.portMismatchWarning()?.let { warn ->
                    VltdSimulatorState.appendLog("WARNING: $warn")
                }
                logActivity(
                    "Started VLTD simulator (RED: ${pendingTypes.joinToString(",") { it.code }}, skipped GREEN: ${skippedGreen.size}) -> ${endpoint.summary()}."
                )
                onStatus(
                    "VLTD Simulator running (${pendingTypes.size} RED left, ${skippedGreen.size} GREEN skipped) -> ${endpoint.host}:${endpoint.primaryPort}/:${endpoint.emergencyPort}",
                    BannerSeverity.SUCCESS,
                    isRunning = currentJob?.isActive == true
                )
            } else {
                onStatus("Could not start simulator service.", BannerSeverity.ERROR, false)
            }
        }

        binding.btnSimPushAllFive.setOnClickListener {
            pushSimulatorSequenceOnce()
        }

        binding.btnSimPushLgn.setOnClickListener { pushSingleSimulatorPacket(VltdPacketType.LGN) }
        binding.btnSimPushHel.setOnClickListener { pushSingleSimulatorPacket(VltdPacketType.HEL) }
        binding.btnSimPushPvt.setOnClickListener { pushSingleSimulatorPacket(VltdPacketType.PVT) }
        binding.btnSimPushEmr.setOnClickListener { pushSingleSimulatorPacket(VltdPacketType.EMR) }
        binding.btnSimPushSem.setOnClickListener { pushSingleSimulatorPacket(VltdPacketType.SEM) }

        binding.btnSimClearLogs.setOnClickListener {
            VltdSimulatorState.clearLogs()
        }

        renderSimulatorState(VltdSimulatorState.snapshot)
    }

    private fun loadSimulatorFieldsFromPrefs() {
        withProgrammaticUpdate {
            binding.etSimHost.setText(prefs.simHost)
            binding.etSimPrimaryPort.setText(prefs.simPrimaryPort.toString())
            binding.etSimEmergencyPort.setText(prefs.simEmergencyPort.toString())
            binding.etSimInterval.setText(prefs.simIntervalSeconds.toString())
            binding.etSimVendor.setText(prefs.simVendor)
            binding.etSimFirmware.setText(prefs.simFirmware)

            val savedRto = RtoCoordinates.getByCode(prefs.simRtoCode) ?: RtoCoordinates.defaultRto()
            selectedSimRtoCode = savedRto.code
            selectedSimRtoLabel = savedRto.toString()
            binding.actvSimRto.setText(selectedSimRtoLabel, false)
            binding.etSimLat.setText(String.format(Locale.US, "%.6f", prefs.simLatitude))
            binding.etSimLon.setText(String.format(Locale.US, "%.6f", prefs.simLongitude))
            binding.tvSimRtoCoords.text = String.format(
                Locale.US,
                "GPS Target: %.6f°N, %.6f°E (%s)",
                prefs.simLatitude,
                prefs.simLongitude,
                savedRto.name
            )
        }
        updateSimulatorTargetBanner()
    }

    private fun applySimulatorRto(rto: RtoLocation, persist: Boolean) {
        selectedSimRtoCode = rto.code
        selectedSimRtoLabel = rto.toString()
        withProgrammaticUpdate {
            binding.actvSimRto.setText(rto.toString(), false)
            binding.etSimLat.setText(String.format(Locale.US, "%.6f", rto.lat))
            binding.etSimLon.setText(String.format(Locale.US, "%.6f", rto.lon))
            binding.tvSimRtoCoords.text = String.format(
                Locale.US,
                "GPS Target: %.6f°N, %.6f°E (%s)",
                rto.lat,
                rto.lon,
                rto.name
            )
        }
        if (persist) {
            prefs.simRtoCode = rto.code
            prefs.simLatitude = rto.lat
            prefs.simLongitude = rto.lon
        }
    }

    private fun applyExtractedGeoCoordinates(lat: Double, lon: Double, sourceLabel: String) {
        simCoordsManuallyPinned = true
        val nearest = RtoCoordinates.findNearestRto(lat, lon)
        selectedSimRtoCode = nearest.code
        selectedSimRtoLabel = nearest.toString()
        withProgrammaticUpdate {
            binding.actvSimRto.setText(nearest.toString(), false)
            binding.etSimLat.setText(String.format(Locale.US, "%.6f", lat))
            binding.etSimLon.setText(String.format(Locale.US, "%.6f", lon))
            binding.tvSimRtoCoords.text = String.format(
                Locale.US,
                "GPS Target: %.6f°N, %.6f°E (Nearest: %s)",
                lat,
                lon,
                nearest.name
            )
        }
        prefs.simRtoCode = nearest.code
        prefs.simLatitude = lat
        prefs.simLongitude = lon
        VltdSimulatorState.appendLog(
            "[GEO] Loaded coordinates from $sourceLabel: ${String.format(Locale.US, "%.6f, %.6f", lat, lon)} (${nearest.code})"
        )
    }

    private fun autoMatchSimulatorRtoFromVehicleReg(vehicleReg: String) {
        if (simCoordsManuallyPinned) return
        val matched = RtoCoordinates.findByVehicleReg(vehicleReg) ?: return
        if (!matched.code.equals(selectedSimRtoCode, ignoreCase = true)) {
            applySimulatorRto(matched, persist = true)
        }
    }

    private fun readSimulatorEndpointFromUi(): VltdTcpEndpoint {
        val host = binding.etSimHost.text?.toString().orEmpty().ifBlank { prefs.simHost }
        val pPort = binding.etSimPrimaryPort.text?.toString()?.toIntOrNull() ?: prefs.simPrimaryPort
        val ePort = binding.etSimEmergencyPort.text?.toString()?.toIntOrNull() ?: prefs.simEmergencyPort
        return VltdTcpEndpoint(host = host, primaryPort = pPort, emergencyPort = ePort).normalized()
    }

    private fun readSimulatorLatLonFromUi(): Pair<Double, Double> {
        val lat = binding.etSimLat.text?.toString()?.toDoubleOrNull()
            ?.takeIf { it in -90.0..90.0 } ?: prefs.simLatitude
        val lon = binding.etSimLon.text?.toString()?.toDoubleOrNull()
            ?.takeIf { it in -180.0..180.0 } ?: prefs.simLongitude
        return lat to lon
    }

    private fun buildSimulatorPacketConfigFromUi(): VltdPacketConfig? {
        val rawImei = binding.etSimImei.text?.toString().orEmpty().trim()
            .ifBlank { binding.etActImei.text?.toString().orEmpty().trim() }
        val imei = VltdPacketBuilder.normalizeImei(rawImei)
        if (!VltdPacketBuilder.isValidImei(imei)) return null
        val vreg = binding.etSimVehicleReg.text?.toString().orEmpty().trim()
            .ifBlank { currentPrimaryVehicleNo() }
            .ifBlank { VltdPacketConfig.DEFAULT_VEHICLE_REG }
        val (lat, lon) = readSimulatorLatLonFromUi()
        val vendor = binding.etSimVendor.text?.toString().orEmpty().trim()
            .ifBlank { prefs.simVendor }
        val firmware = binding.etSimFirmware.text?.toString().orEmpty().trim()
            .ifBlank { prefs.simFirmware }
        val mobile = VltdPacketBuilder.normalizeMobile(
            binding.etCustomerMobile.text?.toString().orEmpty()
        )
        return VltdPacketConfig(
            imei = imei,
            vehicleReg = vreg,
            latitude = lat,
            longitude = lon,
            vendor = vendor,
            firmware = firmware,
            mobile = mobile
        )
    }

    private fun persistSimulatorInputsFromUi(onlyIfValidPorts: Boolean = false) {
        val rawPrimary = binding.etSimPrimaryPort.text?.toString()?.trim().orEmpty()
        val rawEmergency = binding.etSimEmergencyPort.text?.toString()?.trim().orEmpty()
        if (onlyIfValidPorts) {
            val p = rawPrimary.toIntOrNull()
            val e = rawEmergency.toIntOrNull()
            if (p == null || p !in 1..65535 || e == null || e !in 1..65535) {
                return
            }
        }
        val ep = readSimulatorEndpointFromUi()
        val (lat, lon) = readSimulatorLatLonFromUi()
        val intervalSec = binding.etSimInterval.text?.toString()?.toIntOrNull()?.coerceIn(2, 300)
            ?: prefs.simIntervalSeconds
        val vendor = VltdPacketBuilder.sanitizeProtocolToken(
            binding.etSimVendor.text?.toString().orEmpty(),
            VahanConstants.DEFAULT_SIM_VENDOR
        )
        val firmware = VltdPacketBuilder.sanitizeProtocolToken(
            binding.etSimFirmware.text?.toString().orEmpty(),
            VahanConstants.DEFAULT_SIM_FIRMWARE,
            maxLen = 20
        )

        prefs.simHost = ep.host
        prefs.simPrimaryPort = ep.primaryPort
        prefs.simEmergencyPort = ep.emergencyPort
        prefs.simIntervalSeconds = intervalSec
        prefs.simRtoCode = selectedSimRtoCode
        prefs.simLatitude = lat
        prefs.simLongitude = lon
        prefs.simVendor = vendor
        prefs.simFirmware = firmware
        simFieldsDirty = false

        withProgrammaticUpdate {
            binding.etSettingsSimHost.setText(ep.host)
            binding.etSettingsSimPrimaryPort.setText(ep.primaryPort.toString())
            binding.etSettingsSimEmergencyPort.setText(ep.emergencyPort.toString())
            binding.etSettingsSimInterval.setText(intervalSec.toString())
        }
        updateSimulatorTargetBanner()
    }

    private fun updateSimulatorTargetBanner() {
        val ep = readSimulatorEndpointFromUi()
        val warning = ep.portMismatchWarning()
        if (warning != null) {
            binding.tvSimTargetBanner.text = "Target: ${ep.summary()}\n⚠ $warning"
            binding.tvSimTargetBanner.setTextColor(ContextCompat.getColor(this, R.color.vltd_warning))
        } else {
            binding.tvSimTargetBanner.text = "Target: ${ep.summary()}"
            binding.tvSimTargetBanner.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))
        }
    }

    private fun setSinglePushButtonsEnabled(enabled: Boolean) {
        if (!::binding.isInitialized) return
        binding.btnSimPushLgn.isEnabled = enabled
        binding.btnSimPushHel.isEnabled = enabled
        binding.btnSimPushPvt.isEnabled = enabled
        binding.btnSimPushEmr.isEnabled = enabled
        binding.btnSimPushSem.isEnabled = enabled
    }

    private fun pushSingleSimulatorPacket(type: VltdPacketType) {
        if (simPushJob?.isActive == true) {
            return
        }
        val config = buildSimulatorPacketConfigFromUi()
        if (config == null) {
            onStatus("Enter a valid 10–15 digit Device IMEI first to push ${type.code}.", BannerSeverity.WARNING, false)
            return
        }
        persistSimulatorInputsFromUi()
        saveDraftInputs()
        val endpoint = readSimulatorEndpointFromUi()
        endpoint.portMismatchWarning()?.let { warn ->
            VltdSimulatorState.appendLog("WARNING: $warn")
        }
        simPushJob = lifecycleScope.launch {
            runUiIfAlive {
                setSinglePushButtonsEnabled(false)
                binding.btnSimPushAllFive.isEnabled = false
            }
            try {
                val (_, skippedGreen) = VltdSimulatorState.pendingAndSkippedFor(config.vehicleReg, config.imei)
                if (type in skippedGreen) {
                    VltdSimulatorState.appendLog("Manual override: pushing ${type.code} (already GREEN on portal).")
                }
                val seq = VltdSimulatorState.nextSequenceNumber()
                val res = try {
                    VltdTcpClient.sendPacket(endpoint, config.copy(seqNum = seq), type)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    CrashGuard.recordHandledThrowable(applicationContext, "pushSingleSimulatorPacket", ex)
                    runUiIfAlive {
                        onStatus(
                            "Failed ${type.code}: ${ex.message ?: ex.javaClass.simpleName}",
                            BannerSeverity.ERROR,
                            isRunning = currentJob?.isActive == true
                        )
                    }
                    return@launch
                }
                VltdSimulatorState.recordPacketResult(res, keepCurrentStatus = true)
                runUiIfAlive {
                    if (res.success) {
                        onStatus(
                            "Sent ${type.sequenceLabel} -> ${res.host}:${res.port}",
                            BannerSeverity.SUCCESS,
                            isRunning = currentJob?.isActive == true
                        )
                    } else {
                        onStatus(
                            "Failed ${type.code} (${res.host}:${res.port}): ${res.errorMessage}",
                            BannerSeverity.ERROR,
                            isRunning = currentJob?.isActive == true
                        )
                    }
                }
            } finally {
                runUiIfAlive {
                    setSinglePushButtonsEnabled(true)
                    binding.btnSimPushAllFive.isEnabled = !VltdSimulatorState.snapshot.running
                }
            }
        }
    }

    private fun pushSimulatorSequenceOnce() {
        if (VltdSimulatorState.snapshot.running) {
            onStatus(
                "Continuous simulator is already running — tap Stop Simulator before manual batch push.",
                BannerSeverity.INFO,
                isRunning = currentJob?.isActive == true
            )
            return
        }
        if (simPushJob?.isActive == true) return
        val config = buildSimulatorPacketConfigFromUi()
        if (config == null) {
            onStatus("Enter a valid 10–15 digit Device IMEI first to push missing VLTD packets.", BannerSeverity.WARNING, false)
            return
        }
        val (pendingTypes, skippedGreen) = VltdSimulatorState.pendingAndSkippedFor(
            config.vehicleReg,
            config.imei
        )
        if (pendingTypes.isEmpty()) {
            onStatus(
                "All 5/5 VLTD checks already GREEN (${skippedGreen.joinToString(",") { it.code }}) — skipped duplicate push!",
                BannerSeverity.SUCCESS,
                isRunning = currentJob?.isActive == true
            )
            return
        }
        persistSimulatorInputsFromUi()
        saveDraftInputs()
        val endpoint = readSimulatorEndpointFromUi()
        endpoint.portMismatchWarning()?.let { warn ->
            VltdSimulatorState.appendLog("WARNING: $warn")
        }
        val prev = simPushJob
        simPushJob = lifecycleScope.launch {
            prev?.cancelAndJoin()
            runUiIfAlive {
                setSinglePushButtonsEnabled(false)
                binding.btnSimPushAllFive.isEnabled = false
            }
            try {
                val skippedNote = if (skippedGreen.isNotEmpty()) {
                    " | Skipped GREEN: ${skippedGreen.joinToString(",") { it.code }}"
                } else {
                    ""
                }
                VltdSimulatorState.appendLog(
                    "--- Pushing ONLY RED [${pendingTypes.joinToString(",") { it.code }}]$skippedNote -> ${endpoint.summary()} ---"
                )
                var okCount = 0
                var firstErr = ""
                VltdTcpClient.sendSequence(
                    endpoint = endpoint,
                    baseConfig = config,
                    types = pendingTypes,
                    stepDelayMs = VltdTcpEndpoint.DEFAULT_STEP_DELAY_MS,
                    seqNumProvider = VltdSimulatorState::nextSequenceNumber
                ) { idx, total, res ->
                    VltdSimulatorState.recordPacketResult(res, keepCurrentStatus = true)
                    if (res.success) okCount++ else if (firstErr.isEmpty()) firstErr = res.errorMessage
                    runUiIfAlive {
                        hasActiveStatusMessage = true
                        binding.tvLastStatus.text = "Simulator: RED ${res.packetType.label} ($idx/$total) -> :${res.port}"
                        if (!(isImeVisible && binding.tabBrowser.visibility == View.VISIBLE)) {
                            binding.tvLastStatus.visibility = View.VISIBLE
                            binding.dividerStatusTop.visibility = View.VISIBLE
                        }
                    }
                }
                runUiIfAlive {
                    val skipSuffix = if (skippedGreen.isNotEmpty()) " (skipped ${skippedGreen.size} GREEN)" else ""
                    if (okCount == pendingTypes.size) {
                        onStatus(
                            "Sent $okCount/${pendingTypes.size} RED packets$skipSuffix to ${endpoint.host}:${endpoint.primaryPort}/:${endpoint.emergencyPort}!",
                            BannerSeverity.SUCCESS,
                            isRunning = currentJob?.isActive == true
                        )
                    } else if (okCount > 0) {
                        onStatus(
                            "Sent $okCount/${pendingTypes.size} RED packets$skipSuffix (error: $firstErr)",
                            BannerSeverity.WARNING,
                            isRunning = currentJob?.isActive == true
                        )
                    } else {
                        onStatus(
                            "All ${pendingTypes.size} RED packets failed (${endpoint.host}:${endpoint.primaryPort}/:${endpoint.emergencyPort}): $firstErr",
                            BannerSeverity.ERROR,
                            isRunning = currentJob?.isActive == true
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                CrashGuard.recordHandledThrowable(applicationContext, "pushSimulatorSequenceOnce", ex)
                runUiIfAlive {
                    onStatus(
                        "Simulator push error: ${ex.message ?: ex.javaClass.simpleName}",
                        BannerSeverity.ERROR,
                        isRunning = currentJob?.isActive == true
                    )
                }
            } finally {
                runUiIfAlive {
                    setSinglePushButtonsEnabled(true)
                    binding.btnSimPushAllFive.isEnabled = !VltdSimulatorState.snapshot.running
                }
            }
        }
    }

    private fun updateSimulatorFilterSummary() {
        if (!::binding.isInitialized) return
        val vreg = binding.etSimVehicleReg.text?.toString().orEmpty().trim()
            .ifBlank { binding.etActVehicleNo.text?.toString().orEmpty().trim() }
        val imei = binding.etSimImei.text?.toString().orEmpty().trim()
            .ifBlank { binding.etActImei.text?.toString().orEmpty().trim() }
        val (pending, skipped) = VltdSimulatorState.pendingAndSkippedFor(vreg, imei)

        when {
            pending.isEmpty() -> {
                binding.tvSimFilterSummary.text =
                    "Red-Only Filter: All 5/5 GREEN ✓ (${skipped.joinToString(", ") { it.code }} skipped)"
                binding.tvSimFilterSummary.setTextColor(ContextCompat.getColor(this, R.color.vltd_success))
            }
            skipped.isNotEmpty() -> {
                binding.tvSimFilterSummary.text =
                    "Skip GREEN [${skipped.joinToString(", ") { it.code }}] • Push RED [${pending.joinToString(", ") { it.code }}]"
                binding.tvSimFilterSummary.setTextColor(ContextCompat.getColor(this, R.color.vltd_warning))
            }
            else -> {
                binding.tvSimFilterSummary.text =
                    "Red-Only Filter: Pending [${pending.joinToString(", ") { it.code }}]"
                binding.tvSimFilterSummary.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))
            }
        }
    }

    private fun renderSimulatorState(snap: VltdSimulatorSnapshot) {
        if (!::binding.isInitialized) return
        binding.tvSimStatusBadge.text = snap.status.label
        binding.tvSimTxCount.text = "TX: ${snap.packetsSent}"
        binding.tvSimLastDetail.text = snap.lastDetail
        updateSimulatorFilterSummary()

        val (bgRes, fgRes) = when (snap.status) {
            SimulatorRunStatus.SENDING -> R.color.vltd_success_bg to R.color.vltd_success
            SimulatorRunStatus.CONNECTING -> R.color.vltd_warning_bg to R.color.vltd_warning
            SimulatorRunStatus.ERROR -> R.color.vltd_error_bg to R.color.vltd_error
            SimulatorRunStatus.STOPPED -> R.color.vltd_idle_bg to R.color.vltd_idle_fg
        }
        ViewCompat.setBackgroundTintList(
            binding.tvSimStatusBadge,
            ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        )
        binding.tvSimStatusBadge.setTextColor(ContextCompat.getColor(this, fgRes))

        val pushBusy = simPushJob?.isActive == true
        if (lastRenderedSimRunning != snap.running || lastRenderedSimPushBusy != pushBusy) {
            lastRenderedSimRunning = snap.running
            lastRenderedSimPushBusy = pushBusy
            if (snap.running) {
                binding.btnSimStartStop.setText(R.string.btn_sim_stop)
                binding.btnSimStartStop.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vltd_error))
            } else {
                binding.btnSimStartStop.setText(R.string.btn_sim_start)
                binding.btnSimStartStop.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.vltd_primary))
            }

            val editable = !snap.running
            binding.etSimImei.isEnabled = editable
            binding.etSimVehicleReg.isEnabled = editable
            binding.etSimHost.isEnabled = editable
            binding.etSimPrimaryPort.isEnabled = editable
            binding.etSimEmergencyPort.isEnabled = editable
            binding.etSimInterval.isEnabled = editable
            binding.etSimVendor.isEnabled = editable
            binding.etSimFirmware.isEnabled = editable
            binding.actvSimRto.isEnabled = editable
            binding.etSimLat.isEnabled = editable
            binding.etSimLon.isEnabled = editable
            binding.etSimLocationLink.isEnabled = editable
            binding.btnSimPasteExtractLink.isEnabled = editable
            binding.btnSimPushAllFive.isEnabled = editable && !pushBusy
            setSinglePushButtonsEnabled(!pushBusy)
        }

        if (lastRenderedSimLogsRef !== snap.logs) {
            lastRenderedSimLogsRef = snap.logs
            binding.tvSimLogs.text = if (snap.logs.isEmpty()) {
                getString(R.string.sim_logs_empty)
            } else {
                snap.logs.joinToString("\n")
            }
        }
    }

    private fun handleIncomingGeoIntent(intent: Intent?) {
        if (intent == null || !::binding.isInitialized) return
        val rawText = runCatching {
            when {
                Intent.ACTION_VIEW == intent.action -> intent.dataString
                Intent.ACTION_SEND == intent.action && intent.type == "text/plain" ->
                    intent.getStringExtra(Intent.EXTRA_TEXT)
                else -> null
            }
        }.getOrNull() ?: return

        val coords = GeoLinkParser.extractCoordinates(rawText) ?: return
        val safeDisplay = rawText.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(250)
        applyExtractedGeoCoordinates(coords.first, coords.second, sourceLabel = "Shared link")
        binding.etSimLocationLink.setText(safeDisplay)
        binding.tvSimLinkStatus.visibility = View.VISIBLE
        binding.tvSimLinkStatus.text = String.format(
            Locale.US,
            "Loaded from shared link: %.6f°N, %.6f°E",
            coords.first,
            coords.second
        )
        binding.tvSimLinkStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_success))
        binding.toggleWorkflowMode.check(R.id.btnModeSimulator)
        showMainTab(MainTab.AUTOMATION)
        Toast.makeText(
            this,
            String.format(Locale.US, "GPS Loaded: %.5f, %.5f", coords.first, coords.second),
            Toast.LENGTH_SHORT
        ).show()
    }

    // ==================== SECTION 3: RECEIPT & UPLOAD LETTER ====================

    private fun setupReceiptSection() {
        binding.btnPickPdf.setOnClickListener {
            ensureLegacyStoragePermissionIfNeeded()
            runCatching {
                pickPdfLauncher.launch(arrayOf("application/pdf"))
            }.onFailure { ex ->
                onStatus(
                    "No PDF picker app available: ${ex.message ?: ex.javaClass.simpleName}",
                    BannerSeverity.ERROR,
                    isRunning = currentJob?.isActive == true
                )
            }
        }

        binding.btnOpenFilesFromReceipt.setOnClickListener { showSavedFilesDialog() }

        binding.btnDownloadReceipt.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                .trim()
                .uppercase(Locale.US)
                .replace(Regex("[^A-Z0-9]"), "")
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            withProgrammaticUpdate { binding.etReceiptVehicleNo.setText(veh) }
            ensureLegacyStoragePermissionIfNeeded()
            saveDraftInputs()
            runExclusiveJob { engine.downloadAndRenameFitmentReceipt(veh) }
        }

        binding.btnUploadLetter.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                .trim()
                .uppercase(Locale.US)
                .replace(Regex("[^A-Z0-9]"), "")
            val pdf = selectedPdfFile
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            if (pdf == null) {
                onStatus("Download Fitment Receipt or tap Pick PDF first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            withProgrammaticUpdate { binding.etReceiptVehicleNo.setText(veh) }
            saveDraftInputs()

            fun startUpload() {
                runExclusiveJob {
                    val valid = withContext(Dispatchers.IO) { storage.isValidReceiptFile(pdf) }
                    if (!valid) {
                        onStatus("Selected PDF is missing or invalid. Download Receipt or tap Pick PDF.", BannerSeverity.WARNING, false)
                        return@runExclusiveJob
                    }
                    engine.uploadFitmentLetter(veh, pdf)
                }
            }

            // Guard against accidentally uploading Vehicle A's receipt PDF onto Vehicle B
            val pdfVeh = LocalMediaStorage.extractVehicleFromReceiptFileName(pdf.name)
            if (pdfVeh != null && pdfVeh != veh) {
                val dlg = MaterialAlertDialogBuilder(this)
                    .setTitle("Vehicle Mismatch Warning")
                    .setMessage(
                        "Selected PDF (${pdf.name}) appears to be for vehicle $pdfVeh, " +
                            "but upload target is $veh.\n\nUpload this PDF anyway?"
                    )
                    .setPositiveButton("Upload Anyway") { _, _ -> startUpload() }
                    .setNegativeButton("Cancel", null)
                    .create()
                trackAndShowDialog(dlg)
            } else {
                startUpload()
            }
        }

        binding.btnFullReceiptAndUpload.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                .trim()
                .uppercase(Locale.US)
                .replace(Regex("[^A-Z0-9]"), "")
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            withProgrammaticUpdate { binding.etReceiptVehicleNo.setText(veh) }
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
            val curUrl = vahanWebView.url.orEmpty()
            if (UrlValidator.isTrustedVahanLoginUrl(curUrl)) {
                if (prefs.hasVahanLogin()) {
                    autoFillVahanLoginOnPage(showToast = true, forceRefill = true)
                } else {
                    showQuickSaveVahanLoginDialog()
                }
            } else {
                clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
                vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
            }
        }
        binding.btnBrowserReload.setOnClickListener {
            if (activePortal == PortalTab.VAHAN) {
                vahanRetryJob?.cancel()
                vahanMainFrameRetryCount = 0
                val curUrl = vahanWebView.url.orEmpty()
                if (vahanMainFrameErrorPending || curUrl.isBlank() || AutomationEngine.isVahanSessionExpiredUrl(curUrl)) {
                    clearStaleVahanNodeCookiesIfUnauthenticated(curUrl)
                }
                if (curUrl.isBlank() ||
                    curUrl.equals("about:blank", ignoreCase = true) ||
                    curUrl.contains("sessionExpire", ignoreCase = true)
                ) {
                    vahanWebView.loadUrl(VahanConstants.VAHAN_LOGIN_URL)
                } else {
                    vahanWebView.reload()
                }
            } else {
                gpsBullRetryJob?.cancel()
                gpsBullMainFrameRetryCount = 0
                val curUrl = gpsBullWebView.url.orEmpty()
                if (curUrl.isBlank() || curUrl.equals("about:blank", ignoreCase = true)) {
                    gpsBullWebView.loadUrl(VahanConstants.GPSBULL_OTA_SEND_URL)
                } else {
                    gpsBullWebView.reload()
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

    private fun autoFillVahanLoginOnPage(showToast: Boolean, forceRefill: Boolean = false) {
        val profile = prefs.activeVahanProfile
        if (!prefs.hasVahanLogin(profile)) return
        val curUrl = vahanWebView.url.orEmpty()
        if (!UrlValidator.isTrustedVahanLoginUrl(curUrl)) {
            return
        }
        vahanWebView.evaluateJavascript(
            AutomationScripts.vahanAutoFillLoginJs(
                prefs.getVahanUsername(profile),
                prefs.getVahanPassword(profile),
                forceRefill = forceRefill
            )
        ) { raw ->
            val res = AutomationEngine.unquoteEvalResult(raw)
            runUiIfAlive {
                if (res == "FILLED" || res == "ALREADY_FILLED") {
                    binding.tvBrowserStatus.text =
                        "Vahan (${profile.displayName}): ID & Password filled — enter CAPTCHA & tap Login."
                    if (showToast) {
                        Toast.makeText(
                            this,
                            "${profile.displayName} ID & Password auto-filled! Enter CAPTCHA & tap Login.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun showQuickSaveVahanLoginDialog() {
        val dlgBinding = runCatching {
            DialogVahanLoginBinding.inflate(layoutInflater)
        }.getOrElse { ex ->
            CrashGuard.recordHandledThrowable(applicationContext, "inflateVahanLoginDialog", ex)
            onStatus(
                "Could not open Vahan Login dialog: ${ex.message ?: ex.javaClass.simpleName}",
                BannerSeverity.ERROR,
                false
            )
            return
        }
        var dialogProfile = prefs.activeVahanProfile
        dlgBinding.toggleDialogVahanProfile.check(
            if (dialogProfile == VahanLoginProfile.TRAXSMART) R.id.btnDialogProfileTraxsmart else R.id.btnDialogProfileBull
        )
        dlgBinding.etDialogVahanUser.setText(prefs.getVahanUsername(dialogProfile))
        dlgBinding.toggleDialogVahanProfile.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            dialogProfile = if (checkedId == R.id.btnDialogProfileTraxsmart) {
                VahanLoginProfile.TRAXSMART
            } else {
                VahanLoginProfile.BULL
            }
            dlgBinding.etDialogVahanUser.setText(prefs.getVahanUsername(dialogProfile))
            dlgBinding.etDialogVahanPass.setText("")
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setView(dlgBinding.root)
            .setPositiveButton("Save & Auto-Fill", null)
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dlg)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val user = dlgBinding.etDialogVahanUser.text?.toString().orEmpty().trim()
            val pass = dlgBinding.etDialogVahanPass.text?.toString().orEmpty()
            if (user.isBlank() || (pass.isBlank() && prefs.getVahanPassword(dialogProfile).isBlank())) {
                Toast.makeText(this, "Enter both Vahan User ID and Password", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val persisted = prefs.saveVahanLogin(user, pass.takeIf { it.isNotBlank() }, dialogProfile)
            applyActiveVahanProfile(dialogProfile, showToast = false)
            logActivity("Saved Vahan (${dialogProfile.displayName}) portal login (encrypted).")
            if (!persisted) {
                Toast.makeText(
                    this,
                    "Keystore unavailable — login kept in memory for this session only.",
                    Toast.LENGTH_LONG
                ).show()
            }
            safeDismiss(dlg)
            autoFillVahanLoginOnPage(showToast = persisted, forceRefill = true)
        }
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

        withProgrammaticUpdate {
            binding.toggleSettingsVahanProfile.check(
                if (prefs.activeVahanProfile == VahanLoginProfile.TRAXSMART) {
                    R.id.btnSettingsProfileTraxsmart
                } else {
                    R.id.btnSettingsProfileBull
                }
            )
            binding.etVahanUser.setText(prefs.vahanUsername)
            binding.etVahanPass.setText("")
        }
        updateVahanLoginStatus()

        binding.toggleSettingsVahanProfile.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isProgrammaticUpdate) return@addOnButtonCheckedListener
            val profile = if (checkedId == R.id.btnSettingsProfileTraxsmart) {
                VahanLoginProfile.TRAXSMART
            } else {
                VahanLoginProfile.BULL
            }
            applyActiveVahanProfile(profile, showToast = false)
        }

        binding.btnSaveVahanLogin.setOnClickListener {
            val profile = prefs.activeVahanProfile
            val user = binding.etVahanUser.text?.toString().orEmpty().trim()
            val enteredPass = binding.etVahanPass.text?.toString().orEmpty()
            if (user.isBlank()) {
                Toast.makeText(this, "Enter ${profile.displayName} Vahan User ID first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (enteredPass.isBlank() && prefs.getVahanPassword(profile).isBlank()) {
                Toast.makeText(this, "Enter ${profile.displayName} Vahan Password first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val persisted = prefs.saveVahanLogin(user, enteredPass.takeIf { it.isNotBlank() }, profile)
            if (enteredPass.isNotBlank()) {
                binding.etVahanPass.setText("")
            }
            updateVahanLoginStatus()
            logActivity("Saved Vahan (${profile.displayName}) portal login (encrypted).")
            Toast.makeText(
                this,
                if (persisted) {
                    "${profile.displayName} Vahan login saved securely"
                } else {
                    "Keystore error — login kept in memory for this session only."
                },
                if (persisted) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()
            if (UrlValidator.isTrustedVahanLoginUrl(vahanWebView.url)) {
                autoFillVahanLoginOnPage(showToast = false, forceRefill = true)
            }
        }

        binding.btnClearVahanLogin.setOnClickListener {
            val profile = prefs.activeVahanProfile
            prefs.clearVahanLogin(profile)
            binding.etVahanUser.setText("")
            binding.etVahanPass.setText("")
            updateVahanLoginStatus()
            logActivity("Cleared stored Vahan (${profile.displayName}) login.")
            Toast.makeText(this, "${profile.displayName} Vahan login cleared", Toast.LENGTH_SHORT).show()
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
            val persisted = prefs.saveGpsBullLogin(user, enteredPass.takeIf { it.isNotBlank() })
            if (enteredPass.isNotBlank()) {
                binding.etGpsBullPass.setText("")
            }
            updateGpsBullLoginStatus()
            logActivity("Saved GPSBull OTA credentials (encrypted).")
            Toast.makeText(
                this,
                if (persisted) {
                    "GPSBull login saved securely"
                } else {
                    "Keystore error — GPSBull login kept in memory for this session only."
                },
                if (persisted) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()
        }

        binding.btnClearGpsBullLogin.setOnClickListener {
            prefs.clearGpsBullLogin()
            binding.etGpsBullUser.setText("")
            binding.etGpsBullPass.setText("")
            updateGpsBullLoginStatus()
            logActivity("Cleared stored GPSBull login.")
            Toast.makeText(this, "GPSBull login cleared", Toast.LENGTH_SHORT).show()
        }

        binding.etSettingsSimHost.setText(prefs.simHost)
        binding.etSettingsSimPrimaryPort.setText(prefs.simPrimaryPort.toString())
        binding.etSettingsSimEmergencyPort.setText(prefs.simEmergencyPort.toString())
        binding.etSettingsSimInterval.setText(prefs.simIntervalSeconds.toString())
        binding.switchSettingsAutoSimulate.isChecked = prefs.autoSimulatePackets
        binding.switchSettingsGpsBullOta.isChecked = prefs.gpsBullOtaEnabled

        binding.switchSettingsAutoSimulate.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            prefs.autoSimulatePackets = isChecked
            withProgrammaticUpdate { binding.switchAutoSimulate.isChecked = isChecked }
            updateActivationRunButtonLabel()
        }

        binding.switchSettingsGpsBullOta.setOnCheckedChangeListener { _, isChecked ->
            if (isProgrammaticUpdate) return@setOnCheckedChangeListener
            prefs.gpsBullOtaEnabled = isChecked
            if (isChecked) ensureGpsBullWebViewLoaded()
            withProgrammaticUpdate { binding.switchEnableGpsBullOta.isChecked = isChecked }
            updateActivationRunButtonLabel()
        }

        binding.btnSaveSimSettings.setOnClickListener {
            val host = VltdTcpEndpoint.sanitizeHost(binding.etSettingsSimHost.text?.toString())
            val pPort = binding.etSettingsSimPrimaryPort.text?.toString()?.toIntOrNull()
                ?.coerceIn(1, 65535) ?: VahanConstants.DEFAULT_SIM_PRIMARY_PORT
            val ePort = binding.etSettingsSimEmergencyPort.text?.toString()?.toIntOrNull()
                ?.coerceIn(1, 65535) ?: VahanConstants.DEFAULT_SIM_EMERGENCY_PORT
            val intervalSec = binding.etSettingsSimInterval.text?.toString()?.toIntOrNull()
                ?.coerceIn(2, 300) ?: VahanConstants.DEFAULT_SIM_INTERVAL_SEC

            prefs.simHost = host
            prefs.simPrimaryPort = pPort
            prefs.simEmergencyPort = ePort
            prefs.simIntervalSeconds = intervalSec
            prefs.autoSimulatePackets = binding.switchSettingsAutoSimulate.isChecked
            prefs.gpsBullOtaEnabled = binding.switchSettingsGpsBullOta.isChecked

            withProgrammaticUpdate {
                binding.etSettingsSimHost.setText(host)
                binding.etSettingsSimPrimaryPort.setText(pPort.toString())
                binding.etSettingsSimEmergencyPort.setText(ePort.toString())
                binding.etSettingsSimInterval.setText(intervalSec.toString())
                binding.etSimHost.setText(host)
                binding.etSimPrimaryPort.setText(pPort.toString())
                binding.etSimEmergencyPort.setText(ePort.toString())
                binding.etSimInterval.setText(intervalSec.toString())
                binding.switchAutoSimulate.isChecked = prefs.autoSimulatePackets
                binding.switchEnableGpsBullOta.isChecked = prefs.gpsBullOtaEnabled
            }
            simFieldsDirty = false
            updateSimulatorTargetBanner()
            updateActivationRunButtonLabel()
            logActivity("Updated VLTD Simulator defaults ($host | :$pPort / :$ePort, interval=${intervalSec}s).")
            Toast.makeText(this, "Simulator settings saved", Toast.LENGTH_SHORT).show()
        }

        binding.etOtaState.setText(prefs.otaState)
        binding.etPollSeconds.setText(prefs.pollIntervalSeconds.toString())
        binding.switchKeepAlive.isChecked = prefs.keepAliveEnabled
        binding.switchKeepAlive.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepAliveEnabled = isChecked
            if (isChecked) {
                if (isVahanLoggedInUrl(vahanWebView.url.orEmpty())) {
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
            prefs.pollIntervalSeconds = binding.etPollSeconds.text?.toString()?.toIntOrNull() ?: 3
            prefs.keepAliveEnabled = binding.switchKeepAlive.isChecked
            persistEnteredGithubTokenIfProvided()

            // Reflect clamped/defaulted values back into EditTexts
            binding.etOtaState.setText(prefs.otaState)
            binding.etPollSeconds.setText(prefs.pollIntervalSeconds.toString())

            if (prefs.keepAliveEnabled) {
                if (isVahanLoggedInUrl(vahanWebView.url.orEmpty())) {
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
            val persisted = prefs.saveGithubToken(entered)
            binding.etGithubToken.setText("")
            updateGithubTokenUi()
            if (!persisted) {
                Toast.makeText(
                    this,
                    "Keystore error — GitHub token kept in memory for this session only.",
                    Toast.LENGTH_LONG
                ).show()
            }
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
        val active = prefs.activeVahanProfile
        val other = if (active == VahanLoginProfile.BULL) VahanLoginProfile.TRAXSMART else VahanLoginProfile.BULL
        val saved = prefs.hasVahanLogin(active)
        val otherSaved = prefs.hasVahanLogin(other)
        findTextInputLayout(binding.etVahanPass)?.hint = if (prefs.getVahanPassword(active).isNotBlank()) {
            "${active.displayName} password saved (enter new value to replace)"
        } else {
            getString(R.string.hint_vahan_pass)
        }
        binding.btnClearVahanLogin.isEnabled = saved || prefs.getVahanUsername(active).isNotBlank()
        binding.btnClearVahanLogin.alpha = if (binding.btnClearVahanLogin.isEnabled) 1f else 0.45f
        val otherSummary = if (otherSaved) " • ${other.displayName}: saved ✓" else " • ${other.displayName}: not set"
        binding.tvVahanLoginStatus.text = if (saved) {
            if (prefs.isSecureStorageAvailable) {
                "${active.displayName}: ${prefs.getVahanUsername(active)} (encrypted ✓)$otherSummary"
            } else {
                "${active.displayName}: ${prefs.getVahanUsername(active)} (session only)$otherSummary"
            }
        } else {
            "${active.displayName}: not saved yet$otherSummary"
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
        selectedPdfFile = null
        pdfDraftRestoreCompleted = true
        lastSavedDraft = null
        lastKnownVahanSerial = ""
        detectedDeviceMobile1 = ""
        detectedDeviceMobile2 = ""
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
            binding.etSimVehicleReg.setText("")
            binding.etSimImei.setText("")
            binding.etSimLocationLink.setText("")
            binding.tvSimLinkStatus.visibility = View.GONE
            binding.tvSelectedPdf.text = getString(R.string.selected_pdf_default)
        }
        simCoordsManuallyPinned = false
        VltdSimulatorState.clearActivationChecks()
        resetActivationStatusChips()
        refreshManualActvCommandUi()
        updateSimulatorFilterSummary()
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
                manualUpdateRequested = true
                Toast.makeText(this, "Already checking for updates...", Toast.LENGTH_SHORT).show()
            }
            return
        }
        manualUpdateRequested = manual

        persistEnteredGithubTokenIfProvided()
        val token = prefs.githubUpdateToken

        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.text = "Checking GitHub (${AppUpdateChecker.GITHUB_OWNER}/${AppUpdateChecker.GITHUB_REPO})..."
        binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))

        if (manual && binding.tabSettings.visibility != View.VISIBLE) {
            Toast.makeText(this, "Checking GitHub for updates...", Toast.LENGTH_SHORT).show()
            hasActiveStatusMessage = true
            binding.tvLastStatus.text = "Checking GitHub for app updates..."
            if (!(isImeVisible && binding.tabBrowser.visibility == View.VISIBLE)) {
                binding.tvLastStatus.visibility = View.VISIBLE
                binding.dividerStatusTop.visibility = View.VISIBLE
            }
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
            val showManualFeedback = manual || manualUpdateRequested
            manualUpdateRequested = false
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
                    if (showManualFeedback) {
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
                    if (showManualFeedback) {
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
                    if (showManualFeedback) {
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
        safeDismiss(activeUpdateDialog)
        activeUpdateDialog = null
        pendingInstallAfterPermission = false

        val dlgBinding = runCatching {
            DialogUpdateAvailableBinding.inflate(layoutInflater)
        }.getOrElse { ex ->
            CrashGuard.recordHandledThrowable(applicationContext, "inflateUpdateDialog", ex)
            val fallbackUrl = AppUpdateChecker.resolveBrowserDownloadUrl(info)
            val fallback = MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.dialog_update_title))
                .setMessage(
                    "v${info.versionName} available (current v${BuildConfig.VERSION_NAME})\n" +
                        "Source: ${info.source}\n\n" +
                        info.changelog.trim().ifEmpty { "Bug fixes and stability updates." }
                )
                .setPositiveButton(getString(R.string.btn_update_now)) { _, _ ->
                    openExternalUrl(fallbackUrl)
                }
                .setNegativeButton(getString(R.string.btn_close), null)
                .create()
            activeUpdateDialog = fallback
            trackAndShowDialog(fallback) {
                if (activeUpdateDialog === fallback) activeUpdateDialog = null
            }
            return
        }
        dlgBinding.tvUpdateDialogTitle.text = getString(R.string.dialog_update_title)
        dlgBinding.tvUpdateDialogVersions.text =
            "v${info.versionName} available (current v${BuildConfig.VERSION_NAME})"
        dlgBinding.tvUpdateDialogSource.text = "Ready to download & install in-app from ${info.source}."
        dlgBinding.tvUpdateDialogNotes.text = info.changelog
            .trim()
            .ifEmpty { "Bug fixes, speed improvements, and stability updates." }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dlgBinding.root)
            .setCancelable(true)
            .create()

        fun launchOrRequestInstall(apkFile: File) {
            if (!AppUpdateChecker.canInstallPackages(this@MainActivity)) {
                pendingInstallAfterPermission = true
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                val opened = runCatching {
                    AppUpdateChecker.openInstallPermissionSettings(this@MainActivity)
                    true
                }.getOrDefault(false)
                dlgBinding.tvUpdateDialogProgress.text = if (opened) {
                    "Enable 'Allow from this source' and press Back — installer will open automatically (APK ready)."
                } else {
                    "Enable 'Install unknown apps' for VLTD Automation in Android Settings, then tap Update Now."
                }
                return
            }
            pendingInstallAfterPermission = false
            runCatching {
                AppUpdateChecker.launchApkInstaller(this@MainActivity, apkFile)
                safeDismiss(dialog)
            }.onFailure { ex ->
                cachedDownloadedApk = null
                cachedDownloadedVersion = ""
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dlgBinding.tvUpdateDialogProgress.text = "Installer error: ${ex.message}"
            }
        }

        fun startApkDownload(prevJob: Job?) {
            if (info.apkDownloadUrl.isBlank() && info.apiAssetUrl.isBlank()) {
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dlgBinding.tvUpdateDialogProgress.text =
                    "No APK asset found on this release yet. Please check again in a moment."
                return
            }

            dlgBinding.btnUpdateNow.isEnabled = false
            dlgBinding.btnUpdateClose.isEnabled = true
            dlgBinding.btnUpdateClose.text = "Cancel"
            dlgBinding.pbUpdateDownload.visibility = View.VISIBLE
            dlgBinding.pbUpdateDownload.isIndeterminate = false
            dlgBinding.pbUpdateDownload.progress = 0
            dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
            dlgBinding.tvUpdateDialogProgress.text = "Starting in-app download... 0%"
            dialog.setCancelable(false)

            updateDownloadJob = lifecycleScope.launch {
                // Wait for any cancelled prior download to release AppUpdateChecker.downloadInProgress cleanly
                prevJob?.cancelAndJoin()
                if (isFinishing || isDestroyed || !dialog.isShowing) return@launch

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
                    logActivity("In-app update download failed: ${ex.message}")
                }
            }
        }

        dlgBinding.btnUpdateClose.setOnClickListener {
            if (updateDownloadJob?.isActive == true) {
                updateDownloadJob?.cancel()
                dlgBinding.btnUpdateNow.isEnabled = true
                dlgBinding.btnUpdateClose.text = getString(R.string.btn_close)
                dlgBinding.pbUpdateDownload.visibility = View.GONE
                dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
                dlgBinding.tvUpdateDialogProgress.text = "Download cancelled."
                dialog.setCancelable(true)
            } else {
                pendingInstallAfterPermission = false
                safeDismiss(dialog)
            }
        }

        dlgBinding.btnUpdateNow.setOnClickListener {
            val prevJob = updateDownloadJob
            if (prevJob?.isActive == true) return@setOnClickListener

            // Reuse already downloaded & verified APK across install-permission roundtrip (checked off Main thread)
            val cached = cachedDownloadedApk
            if (cached != null && cachedDownloadedVersion == info.versionName) {
                dlgBinding.btnUpdateNow.isEnabled = false
                updateDownloadJob = lifecycleScope.launch {
                    prevJob?.cancelAndJoin()
                    val validCached = withContext(Dispatchers.IO) {
                        cached.exists() && cached.isFile && cached.length() > 0L
                    }
                    if (isFinishing || isDestroyed || !dialog.isShowing) return@launch
                    dlgBinding.btnUpdateNow.isEnabled = true
                    if (validCached) {
                        launchOrRequestInstall(cached)
                    } else {
                        cachedDownloadedApk = null
                        cachedDownloadedVersion = ""
                        startApkDownload(prevJob = null)
                    }
                }
                return@setOnClickListener
            }

            startApkDownload(prevJob)
        }

        activeUpdateDialog = dialog
        trackAndShowDialog(dialog) {
            updateDownloadJob?.cancel()
            if (activeUpdateDialog === dialog) activeUpdateDialog = null
        }
    }

    // ==================== SAVED FILES DIALOG ====================

    private fun showSavedFilesDialog() {
        if (isSavedFilesDialogOpen) return
        isSavedFilesDialogOpen = true
        lifecycleScope.launch {
            val initialEntries = try {
                withContext(Dispatchers.IO) { storage.listSavedFiles() }
            } catch (ce: CancellationException) {
                isSavedFilesDialogOpen = false
                throw ce
            } catch (_: Exception) {
                emptyList()
            }
            if (isFinishing || isDestroyed) {
                isSavedFilesDialogOpen = false
                return@launch
            }
            runUiIfAlive {
                val dlgBinding = runCatching {
                    DialogFilesBinding.inflate(layoutInflater)
                }.getOrElse { ex ->
                    CrashGuard.recordHandledThrowable(applicationContext, "inflateFilesDialog", ex)
                    isSavedFilesDialogOpen = false
                    onStatus("Could not open Saved Files dialog: ${ex.message ?: ex.javaClass.simpleName}", BannerSeverity.ERROR, false)
                    return@runUiIfAlive
                }
                var currentEntries = initialEntries

                val dialog = MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Saved Screenshots & Receipts (${currentEntries.size})")
                    .setView(dlgBinding.root)
                    .setPositiveButton(getString(R.string.btn_close), null)
                    .create()

                fun bindEntries(entries: List<SavedFileEntry>) {
                    currentEntries = entries
                    runCatching { dialog.setTitle("Saved Screenshots & Receipts (${entries.size})") }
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
                                val refreshed = try {
                                    withContext(Dispatchers.IO) { storage.listSavedFiles() }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Exception) {
                                    emptyList()
                                }
                                runUiIfAlive {
                                    if (dialog.isShowing) bindEntries(refreshed)
                                }
                            }
                        }
                    )
                }

                bindEntries(currentEntries)
                trackAndShowDialog(dialog) {
                    isSavedFilesDialogOpen = false
                }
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
                            val valid = try {
                                withContext(Dispatchers.IO) { storage.isValidReceiptFile(entry.file) }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                false
                            }
                            runUiIfAlive {
                                if (!valid) {
                                    Toast.makeText(this@MainActivity, "Selected PDF file is no longer available.", Toast.LENGTH_SHORT).show()
                                    onRefreshList()
                                    return@runUiIfAlive
                                }
                                selectedPdfFile = entry.file
                                pdfDraftRestoreCompleted = true
                                prefs.lastPdfPath = entry.file.absolutePath
                                lastSavedDraft = lastSavedDraft?.copy(pdfPath = entry.file.absolutePath)
                                binding.tvSelectedPdf.text = "PDF: ${entry.displayName}"
                                if (binding.etReceiptVehicleNo.text?.toString().isNullOrBlank()) {
                                    LocalMediaStorage.extractVehicleFromReceiptFileName(entry.displayName)?.let { vehFromFile ->
                                        withProgrammaticUpdate {
                                            binding.etReceiptVehicleNo.setText(vehFromFile)
                                        }
                                    }
                                }
                                saveDraftInputs()
                                binding.toggleWorkflowMode.check(R.id.btnModeReceipt)
                                showMainTab(MainTab.AUTOMATION)
                                safeDismiss(parentDialog)
                            }
                        }
                    }
                    else -> {
                        lifecycleScope.launch {
                            val deleted = try {
                                withContext(Dispatchers.IO) { storage.deleteSavedFile(entry.file) }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                false
                            }
                            runUiIfAlive {
                                if (deleted) {
                                    if (selectedPdfFile?.absolutePath == entry.file.absolutePath) {
                                        selectedPdfFile = null
                                        pdfDraftRestoreCompleted = true
                                        prefs.lastPdfPath = ""
                                        lastSavedDraft = lastSavedDraft?.copy(pdfPath = "")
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
        if (isFinishing || isDestroyed) {
            onDismiss?.invoke()
            return
        }
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            onDismiss?.invoke()
        }
        if (!dialog.isShowing) {
            val shown = runCatching {
                dialog.show()
                true
            }.getOrDefault(false)
            if (!shown) {
                activeDialogs.remove(dialog)
                onDismiss?.invoke()
            }
        }
    }

    private fun safeDismiss(dialog: AlertDialog?) {
        runCatching {
            if (dialog != null && dialog.isShowing) dialog.dismiss()
        }
    }

    private fun dismissActiveDialogs() {
        activeDialogs.toList().forEach { dlg -> safeDismiss(dlg) }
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
            runCatching { legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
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
            if (binding.etSimVehicleReg.text?.toString()?.trim().orEmpty() != vehNo) {
                binding.etSimVehicleReg.setText(vehNo)
            }
        }
        autoMatchSimulatorRtoFromVehicleReg(vehNo)
    }

    private fun currentPrimaryVehicleNo(): String {
        val tab1Veh = if (binding.btnNewVehicle.isChecked) {
            binding.etChassisNo.text?.toString().orEmpty()
        } else {
            binding.etOldRegNo.text?.toString().orEmpty()
        }
        return tab1Veh.ifBlank { binding.etActVehicleNo.text?.toString().orEmpty() }.trim().uppercase(Locale.US)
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
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
    }

    private fun openBatteryOptimizationSettings() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            true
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
                CrashGuard.recordHandledThrowable(applicationContext, "runExclusiveJob", ex)
                onStatus(
                    "Unexpected error: ${ex.message ?: ex.javaClass.simpleName}",
                    BannerSeverity.ERROR,
                    isRunning = false
                )
            } finally {
                val self = coroutineContext[Job]
                if (currentJob === self || currentJob == null) {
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
                    val snap = VahanSessionKeepAliveState.snapshot
                    if (isConfirmedSessionExpired(snap)) continue
                    val vahanUrl = if (::vahanWebView.isInitialized) vahanWebView.url.orEmpty() else ""
                    if (!isVahanLoggedInUrl(vahanUrl)) continue
                    val lastOk = maxOf(lastKeepAliveMs, snap.lastPingOkMs)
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
                    val activeWv = if (activePortal == PortalTab.VAHAN) vahanWebView else gpsBullWebView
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
                lastKnownVahanSerial = prefs.lastVahanSerial.trim().uppercase(Locale.US)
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
            binding.etSimVehicleReg.setText(prefs.lastActVehicleNo.ifBlank { prefs.lastOldRegNo })
            val savedReceiptVeh = prefs.lastReceiptVehicleNo
                .ifBlank { prefs.lastActVehicleNo }
            binding.etReceiptVehicleNo.setText(savedReceiptVeh)

            binding.etActImei.setText(prefs.lastImei.take(15))
            binding.etSimImei.setText(prefs.lastImei.take(15))

            binding.etActvCode.setText(prefs.lastActvCode)
            detectedDeviceMobile1 = prefs.lastDeviceMobile1
            detectedDeviceMobile2 = prefs.lastDeviceMobile2
            binding.etCustomerName.setText(prefs.lastCustomerName)
            binding.etCustomerMobile.setText(prefs.lastCustomerMobile)
        }
        refreshManualActvCommandUi()
        updateSimulatorFilterSummary()

        val savedPath = prefs.lastPdfPath
        if (savedPath.isNotBlank()) {
            pdfDraftRestoreCompleted = false
            lifecycleScope.launch {
                val validFile = try {
                    withContext(Dispatchers.IO) {
                        val f = File(savedPath)
                        if (storage.isValidReceiptFile(f)) f else null
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }
                runUiIfAlive {
                    if (pdfDraftRestoreCompleted) return@runUiIfAlive
                    pdfDraftRestoreCompleted = true
                    if (validFile != null) {
                        selectedPdfFile = validFile
                        binding.tvSelectedPdf.text = "PDF: ${validFile.name}"
                        lastSavedDraft = lastSavedDraft?.copy(pdfPath = validFile.absolutePath)
                    } else {
                        selectedPdfFile = null
                        prefs.lastPdfPath = ""
                        lastSavedDraft = lastSavedDraft?.copy(pdfPath = "")
                        binding.tvSelectedPdf.text = getString(R.string.selected_pdf_default)
                    }
                }
            }
        } else {
            pdfDraftRestoreCompleted = true
        }
        lastSavedDraft = captureCurrentDraftSnapshot(preservePendingPdfPath = savedPath)
    }

    private fun captureCurrentDraftSnapshot(preservePendingPdfPath: String? = null): DraftSnapshot {
        val stateCode = selectedStateCode.ifBlank { VahanConstants.DEFAULT_VAHAN_STATE_CODE }
        val pdfSnapshot = selectedPdfFile
        val effectivePdfPath = when {
            pdfSnapshot != null -> pdfSnapshot.absolutePath
            !pdfDraftRestoreCompleted -> preservePendingPdfPath ?: lastSavedDraft?.pdfPath ?: prefs.lastPdfPath
            else -> ""
        }
        return DraftSnapshot(
            rawDetails = binding.etRawDetails.text?.toString().orEmpty(),
            vahanSerial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase(Locale.US),
            regType = if (binding.btnNewVehicle.isChecked) {
                RegistrationType.NEW_VEHICLE
            } else {
                RegistrationType.OLD_VEHICLE
            },
            oldRegNo = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase(Locale.US),
            chassisNo = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase(Locale.US),
            engineLast5 = WhatsAppDetailsParser.extractEngineLast5(binding.etEngineLast5.text?.toString().orEmpty()),
            stateCode = stateCode,
            rtoCode = if (stateCode == "GJ") selectedRtoCode else "",
            actVehicleNo = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase(Locale.US),
            receiptVehicleNo = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase(Locale.US),
            imei = binding.etActImei.text?.toString().orEmpty().trim(),
            actvCode = binding.etActvCode.text?.toString().orEmpty().trim(),
            deviceMobile1 = detectedDeviceMobile1.trim(),
            deviceMobile2 = detectedDeviceMobile2.trim(),
            customerName = binding.etCustomerName.text?.toString().orEmpty().trim(),
            customerMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim(),
            pdfPath = effectivePdfPath
        )
    }

    private fun saveDraftInputs() {
        if (!::binding.isInitialized || !::prefs.isInitialized) return
        val next = captureCurrentDraftSnapshot()
        val prev = lastSavedDraft
        if (prev == next) return

        if (prev == null || prev.rawDetails != next.rawDetails) prefs.lastRawDetails = next.rawDetails
        if (prev == null || prev.vahanSerial != next.vahanSerial) prefs.lastVahanSerial = next.vahanSerial
        if (prev == null || prev.regType != next.regType) prefs.lastRegType = next.regType
        if (prev == null || prev.oldRegNo != next.oldRegNo) prefs.lastOldRegNo = next.oldRegNo
        if (prev == null || prev.chassisNo != next.chassisNo) prefs.lastChassisNo = next.chassisNo
        if (prev == null || prev.engineLast5 != next.engineLast5) prefs.lastEngineLast5 = next.engineLast5
        if (prev == null || prev.stateCode != next.stateCode) prefs.lastStateCode = next.stateCode
        if (prev == null || prev.rtoCode != next.rtoCode) prefs.lastRtoCode = next.rtoCode
        if (prev == null || prev.actVehicleNo != next.actVehicleNo) prefs.lastActVehicleNo = next.actVehicleNo
        if (prev == null || prev.imei != next.imei) prefs.lastImei = next.imei
        if (prev == null || prev.actvCode != next.actvCode) prefs.lastActvCode = next.actvCode
        if (prev == null || prev.deviceMobile1 != next.deviceMobile1) prefs.lastDeviceMobile1 = next.deviceMobile1
        if (prev == null || prev.deviceMobile2 != next.deviceMobile2) prefs.lastDeviceMobile2 = next.deviceMobile2
        if (prev == null || prev.customerName != next.customerName) prefs.lastCustomerName = next.customerName
        if (prev == null || prev.customerMobile != next.customerMobile) prefs.lastCustomerMobile = next.customerMobile
        if ((pdfDraftRestoreCompleted || selectedPdfFile != null) && (prev == null || prev.pdfPath != next.pdfPath)) {
            prefs.lastPdfPath = next.pdfPath
        }
        if (prev == null || prev.receiptVehicleNo != next.receiptVehicleNo) {
            prefs.lastReceiptVehicleNo = next.receiptVehicleNo
        }
        lastSavedDraft = next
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
        pendingAutoUpload = if (uri != null) {
            PendingAutoUpload(uri, System.currentTimeMillis() + AUTO_UPLOAD_TTL_MS)
        } else {
            null
        }
    }

    override fun onClearAutoUpload() {
        val hadPending = pendingAutoUpload != null
        pendingAutoUpload = null
        if (hadPending) {
            lastAutoUploadClearedAtMs = System.currentTimeMillis()
        }
    }

    override fun onExpectReceiptTransfer(transferId: String) {
        val tid = transferId.trim()
        expectedReceiptTransferId = tid
        runUiIfAlive { clearReceiptChunkBuffer() }
    }

    override fun onClearReceiptTransfer(transferId: String) {
        val tid = transferId.trim()
        if (expectedReceiptTransferId == tid) {
            expectedReceiptTransferId = ""
        }
        runUiIfAlive {
            if (activeReceiptTransferId == tid) {
                clearReceiptChunkBuffer()
            }
        }
    }

    override fun onStopBackgroundSimulator() {
        if (VltdSimulatorState.snapshot.running) {
            VltdSimulatorService.stop(applicationContext)
        }
    }

    override fun onManualActvCommandReady(command: String, code6: String) {
        runUiIfAlive {
            val extractedTarget = WhatsAppDetailsParser.extractActvTargetNumber(command)
            if (extractedTarget.length == 10) {
                prefs.manualActvTargetNumber = extractedTarget
            }
            if (code6.length == 6) {
                withProgrammaticUpdate { binding.etActvCode.setText(code6) }
            }
            refreshManualActvCommandUi(detectedCommand = command)
            copyTextToClipboard("VLTD ACTV Command", command)
            Toast.makeText(this, "Manual ACTV copied: $command", Toast.LENGTH_LONG).show()
            logActivity("Manual ACTV command ready (Traxsmart): ACTV,****${code6.takeLast(2)}")
        }
    }

    override fun onRequestScreenshotWindow(): Window? =
        if (!isFinishing && !isDestroyed) window else null

    override fun onStatus(message: String, severity: BannerSeverity, isRunning: Boolean) {
        runUiIfAlive {
            val trimmed = message.trim()
            hasActiveStatusMessage = trimmed.isNotEmpty()
            binding.tvLastStatus.text = trimmed
            val compactBrowser = isImeVisible && binding.tabBrowser.visibility == View.VISIBLE
            val statusVis = if (hasActiveStatusMessage && !compactBrowser) View.VISIBLE else View.GONE
            binding.tvLastStatus.visibility = statusVis
            binding.dividerStatusTop.visibility = statusVis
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
                val imei15 = imei.take(15)
                withProgrammaticUpdate {
                    binding.etActImei.setText(imei15)
                    binding.etSimImei.setText(imei15)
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
                    val imei15 = result.imei.take(15)
                    binding.etActImei.setText(imei15)
                    binding.etSimImei.setText(imei15)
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
            val extractedTarget = WhatsAppDetailsParser.extractActvTargetNumber(result.actvCommand)
            if (extractedTarget.length == 10) {
                prefs.manualActvTargetNumber = extractedTarget
            }
            // Merge live Vahan attached device mobiles (preserving any WhatsApp fallback slot if Vahan returned only 1)
            val mergedMobiles = linkedSetOf<String>()
            if (result.deviceMobile1.isNotBlank()) mergedMobiles.add(result.deviceMobile1)
            if (result.deviceMobile2.isNotBlank()) mergedMobiles.add(result.deviceMobile2)
            if (mergedMobiles.size < 2 && detectedDeviceMobile1.isNotBlank()) mergedMobiles.add(detectedDeviceMobile1)
            if (mergedMobiles.size < 2 && detectedDeviceMobile2.isNotBlank()) mergedMobiles.add(detectedDeviceMobile2)
            val mergedList = mergedMobiles.toList()
            if (mergedList.isNotEmpty()) {
                detectedDeviceMobile1 = mergedList.getOrElse(0) { "" }
                detectedDeviceMobile2 = mergedList.getOrElse(1) { "" }
            }
            refreshManualActvCommandUi(detectedCommand = result.actvCommand)
            saveDraftInputs()
        }
    }

    private fun resetActivationStatusChips() {
        val idleBg = ContextCompat.getColor(this, R.color.vltd_idle_bg)
        val idleFg = ContextCompat.getColor(this, R.color.vltd_idle_fg)
        listOf(
            Triple(binding.chipLogin, R.string.chip_login, R.string.cd_chip_login),
            Triple(binding.chipPvt, R.string.chip_pvt, R.string.cd_chip_pvt),
            Triple(binding.chipHealth, R.string.chip_health, R.string.cd_chip_health),
            Triple(binding.chipEmrOn, R.string.chip_emr_on, R.string.cd_chip_emr_on),
            Triple(binding.chipEmrOff, R.string.chip_emr_off, R.string.cd_chip_emr_off),
            Triple(binding.chipEsim, R.string.chip_esim, R.string.cd_chip_esim),
            Triple(binding.chipActvSms, R.string.chip_actv_sms, R.string.cd_chip_actv_sms)
        ).forEach { (tv, labelRes, cdRes) ->
            ViewCompat.setBackgroundTintList(tv, ColorStateList.valueOf(idleBg))
            tv.setTextColor(idleFg)
            tv.setText(labelRes)
            tv.contentDescription = getString(cdRes)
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
        ViewCompat.setBackgroundTintList(tv, ColorStateList.valueOf(bg))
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
            pdfDraftRestoreCompleted = true
            prefs.lastPdfPath = entry.file.absolutePath
            lastSavedDraft = lastSavedDraft?.copy(pdfPath = entry.file.absolutePath)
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

    private fun clearReceiptChunkBuffer(failPending: Boolean = false, reason: String = "PDF transfer interrupted.") {
        val abortedTid = activeReceiptTransferId.ifBlank { expectedReceiptTransferId }
        activeReceiptTransferId = ""
        receiptTransferOverflowed = false
        receiptChunkBuffer.setLength(0)
        receiptChunkBuffer.trimToSize()
        if (failPending && abortedTid.isNotBlank() && ::engine.isInitialized) {
            engine.onReceiptTransferFailed(abortedTid, reason)
        }
    }

    private inner class AndroidJsBridge {
        @JavascriptInterface
        fun onKeepAliveResult(alive: Boolean, url: String?) {
            runUiIfAlive {
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
                val safeUrl = url.orEmpty()
                if (alive && (safeUrl.startsWith("transient_http_") || safeUrl == "network_skip")) {
                    // Temporary 5xx/network hiccup during background keep-alive — preserve session cleanly
                    return@runUiIfAlive
                }
                if (!alive) {
                    VahanSessionKeepAliveService.stop(applicationContext)
                    VahanSessionKeepAliveState.markSessionExpired("Session expired in portal")
                    updateVahanSessionBadge(safeUrl.ifBlank { VahanConstants.VAHAN_LOGIN_URL })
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
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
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
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
                val safeUrl = url?.trim().orEmpty().ifBlank { vahanWebView.url.orEmpty() }
                if (::engine.isInitialized && engine.tryConsumeReceiptPrint(safeUrl)) {
                    return@runUiIfAlive
                }
                handleStandalonePrintReceipt()
            }
        }

        @JavascriptInterface
        fun onReceiptPopupUrl(url: String?) {
            runUiIfAlive {
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
                val raw = url?.trim().orEmpty()
                if (raw.isBlank()) return@runUiIfAlive
                val resolved = UrlValidator.resolveAgainst(vahanWebView.url, raw)
                when {
                    UrlValidator.isTrustedVahanDownloadUrl(resolved) -> {
                        handleDetectedReceiptUrl(resolved)
                    }
                    UrlValidator.isTrustedVahanBlobUrl(resolved) || UrlValidator.isPdfDataUrl(resolved) -> {
                        if (::engine.isInitialized &&
                            engine.tryConsumeReceiptDownload(resolved)
                        ) {
                            return@runUiIfAlive
                        }
                        handleStandaloneReceiptDownload(resolved, vahanWebView.settings.userAgentString)
                    }
                }
            }
        }

        @JavascriptInterface
        fun onReceiptChunkStart(transferId: String?) {
            runUiIfAlive {
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
                val tid = transferId?.trim().orEmpty()
                if (tid.isBlank() || tid != expectedReceiptTransferId) return@runUiIfAlive
                clearReceiptChunkBuffer()
                activeReceiptTransferId = tid
                receiptTransferOverflowed = false
            }
        }

        @JavascriptInterface
        fun onReceiptChunk(transferId: String?, base64Chunk: String?) {
            runUiIfAlive {
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
                val tid = transferId?.trim().orEmpty()
                val chunk = base64Chunk.orEmpty()
                if (tid.isBlank() ||
                    tid != expectedReceiptTransferId ||
                    tid != activeReceiptTransferId ||
                    receiptTransferOverflowed
                ) {
                    return@runUiIfAlive
                }
                if (chunk.length > MAX_RECEIPT_BASE64_CHARS - receiptChunkBuffer.length) {
                    receiptTransferOverflowed = true
                    receiptChunkBuffer.setLength(0)
                    receiptChunkBuffer.trimToSize()
                    if (::engine.isInitialized) {
                        engine.onReceiptTransferFailed(tid, "PDF exceeds 15 MB limit.")
                    }
                    return@runUiIfAlive
                }
                receiptChunkBuffer.append(chunk)
            }
        }

        @JavascriptInterface
        fun onReceiptChunkEnd(transferId: String?, success: Boolean, errorMsg: String?) {
            runUiIfAlive {
                if (!UrlValidator.isExactVahanOriginUrl(vahanWebView.url)) return@runUiIfAlive
                val tid = transferId?.trim().orEmpty()
                if (tid.isBlank() || tid != expectedReceiptTransferId) return@runUiIfAlive
                if (!success) {
                    if (tid == activeReceiptTransferId) clearReceiptChunkBuffer()
                    if (::engine.isInitialized) {
                        engine.onReceiptTransferFailed(tid, errorMsg?.trim().orEmpty().ifBlank { "PDF transfer failed" })
                    }
                    return@runUiIfAlive
                }
                if (tid != activeReceiptTransferId) return@runUiIfAlive
                if (receiptTransferOverflowed) {
                    clearReceiptChunkBuffer()
                    return@runUiIfAlive
                }
                val payload = receiptChunkBuffer.toString()
                clearReceiptChunkBuffer()
                if (payload.isBlank()) {
                    if (::engine.isInitialized) {
                        engine.onReceiptTransferFailed(tid, "Empty PDF payload received.")
                    }
                    return@runUiIfAlive
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val decodedRes = try {
                        val bytes = Base64.decode(payload, Base64.DEFAULT)
                        if (bytes.isEmpty()) error("Decoded PDF is empty.")
                        if (bytes.size > MAX_RECEIPT_BYTES) error("PDF exceeds 15 MB limit.")
                        Result.success(bytes)
                    } catch (_: OutOfMemoryError) {
                        Result.failure(OutOfMemoryError("Not enough memory to decode PDF."))
                    } catch (ex: Exception) {
                        Result.failure(ex)
                    }
                    if (::engine.isInitialized) {
                        decodedRes.onSuccess { bytes ->
                            engine.onReceiptBytesReceived(tid, bytes)
                        }.onFailure { ex ->
                            engine.onReceiptTransferFailed(tid, ex.message ?: "Base64 decode failed")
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

        fun resetFilter() {
            filtered.clear()
            filtered.addAll(allItems)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = filtered.size

        override fun getItem(position: Int): SelectOption? = filtered.getOrNull(position)

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getFilter(): Filter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults {
                val query = constraint?.toString()?.trim().orEmpty()
                val queryCompact = query.replace("-", "").replace(" ", "")
                val selectedText = currentSelectedTextProvider().trim()
                val matches = if (query.isEmpty() || (selectedText.isNotEmpty() && query.equals(selectedText, ignoreCase = true))) {
                    allItems
                } else {
                    allItems.filter { opt ->
                        opt.label.contains(query, ignoreCase = true) ||
                            opt.code.equals(query, ignoreCase = true) ||
                            (queryCompact.isNotEmpty() &&
                                opt.code.replace("-", "").contains(queryCompact, ignoreCase = true))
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
        private const val KEEP_ALIVE_INTERVAL_MS = 150_000L // 2.5 min
        private const val KEEP_ALIVE_RESUME_THRESHOLD_MS = 90_000L // 90s resume catch-up (matches CGM)
        private const val AUTO_UPLOAD_TTL_MS = 5_000L
        private const val AUTO_UPLOAD_SUPPRESS_MS = 1_500L
        private const val STANDALONE_DOWNLOAD_DEDUP_MS = 3_000L
        private const val POPUP_CAPTURE_TIMEOUT_MS = 15_000L
        private const val MAX_MAIN_FRAME_RETRIES = 3
        private const val AJAX_ERROR_DEBOUNCE_MS = 1_200L
        private const val SESSION_EXPIRE_REDIRECT_COOLDOWN_MS = 4_000L
        private const val ALERT_AUTO_DISMISS_MS = 3_000L
        private const val MAX_RECEIPT_BYTES = 15 * 1024 * 1024
        private const val MAX_RECEIPT_BASE64_CHARS = 21 * 1024 * 1024
    }
}
