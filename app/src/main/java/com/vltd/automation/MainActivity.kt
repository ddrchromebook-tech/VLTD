package com.vltd.automation

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vltd.automation.data.AppPreferences
import com.vltd.automation.data.VahanConstants
import com.vltd.automation.databinding.ActivityMainBinding
import com.vltd.automation.databinding.DialogUpdateAvailableBinding
import com.vltd.automation.model.ActivationStatusResult
import com.vltd.automation.model.AddVltdInput
import com.vltd.automation.model.BannerSeverity
import com.vltd.automation.model.PortalTab
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.model.SavedFileEntry
import com.vltd.automation.model.SelectOption
import com.vltd.automation.parser.WhatsAppDetailsParser
import com.vltd.automation.storage.LocalMediaStorage
import com.vltd.automation.update.AppUpdateChecker
import com.vltd.automation.update.AppUpdateInfo
import com.vltd.automation.update.UpdateCheckResult
import com.vltd.automation.util.GpsBullBotHelper
import com.vltd.automation.webview.AutomationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), AutomationEngine.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences
    private lateinit var storage: LocalMediaStorage
    private lateinit var engine: AutomationEngine

    private var activePortal: PortalTab = PortalTab.VAHAN
    private var currentJob: Job? = null
    private var selectedPdfFile: File? = null
    private var selectedStateCode: String = VahanConstants.DEFAULT_VAHAN_STATE_CODE
    private var selectedRtoCode: String = ""
    private var lastBackPressMs: Long = 0L

    private var webFileChooserCallback: ValueCallback<Array<Uri>>? = null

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
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                .ifBlank { currentPrimaryVehicleNo() }
                .ifBlank { "VEHICLE" }
            lifecycleScope.launch {
                val res = storage.importPickedPdf(uri, veh)
                res.onSuccess { entry ->
                    onReceiptPdfSaved(entry)
                    onStatus("PDF ready for upload: ${entry.displayName}", BannerSeverity.SUCCESS, false)
                }.onFailure { ex ->
                    onStatus("Could not import PDF: ${ex.message}", BannerSeverity.ERROR, false)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        storage = LocalMediaStorage(this)

        setupWebViews()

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
        startVahanKeepAliveLoop()

        // Load both persistent portals so sessions stay warm in parallel
        binding.vahanWebView.loadUrl(VahanConstants.VAHAN_HOME_URL)
        binding.gpsBullWebView.loadUrl(VahanConstants.GPSBULL_OTA_SEND_URL)

        // Silent background update check on launch
        if (prefs.autoCheckUpdates) {
            lifecycleScope.launch {
                delay(2_500)
                checkForAppUpdates(manual = false)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        saveDraftInputs()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        currentJob?.cancel()
        super.onDestroy()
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
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(AndroidJsBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (portal == activePortal) {
                    binding.webProgressBar.visibility = View.VISIBLE
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (portal == activePortal) {
                    binding.webProgressBar.visibility = View.GONE
                }
                val safeUrl = url.orEmpty()
                if (portal == PortalTab.VAHAN) {
                    updateVahanSessionBadge(safeUrl)
                }
                updateBrowserStatusText(portal, safeUrl)
                if (::engine.isInitialized) {
                    engine.notifyPageFinished(portal, safeUrl)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (portal == activePortal) {
                    binding.webProgressBar.progress = newProgress
                    binding.webProgressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                webFileChooserCallback?.onReceiveValue(null)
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
                // Capture popup PDF / report URLs opened by Vahan Print without disturbing active tab
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popupCapture = WebView(this@MainActivity)
                popupCapture.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val popupUrl = request?.url?.toString().orEmpty()
                        if (popupUrl.isNotBlank()) handleDetectedReceiptUrl(popupUrl)
                        popupCapture.destroy()
                        return true
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        val popupUrl = url.orEmpty()
                        if (popupUrl.isNotBlank() && popupUrl != "about:blank") {
                            handleDetectedReceiptUrl(popupUrl)
                            popupCapture.destroy()
                        }
                    }
                }
                transport.webView = popupCapture
                resultMsg.sendToTarget()
                return true
            }
        }

        if (portal == PortalTab.VAHAN) {
            webView.setDownloadListener { url, userAgent, _, _, _ ->
                if (url.isNullOrBlank()) return@setDownloadListener
                if (currentJob?.isActive == true) {
                    engine.notifyReceiptDownloadDetected(url)
                } else {
                    val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                        .ifBlank { currentPrimaryVehicleNo() }
                        .ifBlank { "RECEIPT" }
                    lifecycleScope.launch {
                        onStatus("Downloading receipt for $veh...", BannerSeverity.RUNNING, true)
                        storage.downloadAndRenameReceiptPdf(url, userAgent, veh)
                            .onSuccess { entry ->
                                onReceiptPdfSaved(entry)
                                onStatus("Saved: ${entry.publicLocation}", BannerSeverity.SUCCESS, false)
                            }
                            .onFailure { ex ->
                                onStatus("Download failed: ${ex.message}", BannerSeverity.ERROR, false)
                            }
                    }
                }
            }
        }
    }

    private fun handleDetectedReceiptUrl(popupUrl: String) {
        if (currentJob?.isActive == true) {
            engine.notifyReceiptDownloadDetected(popupUrl)
        } else {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty()
                .ifBlank { currentPrimaryVehicleNo() }
                .ifBlank { "RECEIPT" }
            val ua = binding.vahanWebView.settings.userAgentString
            lifecycleScope.launch {
                onStatus("Capturing receipt PDF for $veh...", BannerSeverity.RUNNING, true)
                storage.downloadAndRenameReceiptPdf(popupUrl, ua, veh)
                    .onSuccess { entry ->
                        onReceiptPdfSaved(entry)
                        onStatus("Saved: ${entry.publicLocation}", BannerSeverity.SUCCESS, false)
                    }
                    .onFailure { ex ->
                        onStatus("Popup PDF capture failed: ${ex.message}", BannerSeverity.ERROR, false)
                    }
            }
        }
    }

    private fun updateVahanSessionBadge(url: String) {
        val expired = VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any {
            url.contains(it, ignoreCase = true)
        }
        when {
            expired -> {
                binding.tvSessionBadge.text = "CAPTCHA Login Required (tap Open Browser)"
                binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_warning))
            }
            url.contains("/vltdmaker/vahan/user/") -> {
                binding.tvSessionBadge.text = "Vahan Active • Ready for automation"
                binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_success))
            }
            else -> {
                binding.tvSessionBadge.text = "Loading Vahan portal..."
                binding.tvSessionBadge.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))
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
            when (item.itemId) {
                R.id.nav_automation -> {
                    showMainTab(MainTab.AUTOMATION)
                    true
                }
                R.id.nav_browser -> {
                    showMainTab(MainTab.BROWSER)
                    true
                }
                R.id.nav_settings -> {
                    showMainTab(MainTab.SETTINGS)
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

    private fun showMainTab(tab: MainTab) {
        // Keep Browser tab INVISIBLE (not GONE) so WebViews stay live and measurable for screenshots!
        binding.tabAutomation.visibility = if (tab == MainTab.AUTOMATION) View.VISIBLE else View.GONE
        binding.tabBrowser.visibility = if (tab == MainTab.BROWSER) View.VISIBLE else View.INVISIBLE
        binding.tabSettings.visibility = if (tab == MainTab.SETTINGS) View.VISIBLE else View.GONE

        val desiredNavId = when (tab) {
            MainTab.AUTOMATION -> R.id.nav_automation
            MainTab.BROWSER -> R.id.nav_browser
            MainTab.SETTINGS -> R.id.nav_settings
        }
        if (binding.bottomNav.selectedItemId != desiredNavId) {
            binding.bottomNav.selectedItemId = desiredNavId
        }
    }

    private fun openBrowserPortal(portal: PortalTab) {
        switchPortalInternal(portal)
        showMainTab(MainTab.BROWSER)
    }

    private fun switchPortalInternal(tab: PortalTab) {
        activePortal = tab
        binding.vahanWebView.visibility = if (tab == PortalTab.VAHAN) View.VISIBLE else View.INVISIBLE
        binding.gpsBullWebView.visibility = if (tab == PortalTab.GPSBULL) View.VISIBLE else View.INVISIBLE
        val activeUrl = if (tab == PortalTab.VAHAN) {
            binding.vahanWebView.url.orEmpty()
        } else {
            binding.gpsBullWebView.url.orEmpty()
        }
        updateBrowserStatusText(tab, activeUrl)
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
        binding.persistentAlertBanner.visibility = View.VISIBLE
    }

    // ==================== PORTAL SESSION CARD ====================

    private fun setupSessionCard() {
        binding.btnOpenLoginBrowser.setOnClickListener { openBrowserPortal(activePortal) }
        binding.btnQuickVahan.setOnClickListener { openBrowserPortal(PortalTab.VAHAN) }
        binding.btnQuickGpsBull.setOnClickListener { openBrowserPortal(PortalTab.GPSBULL) }

        binding.btnVerifySession.setOnClickListener {
            val url = binding.vahanWebView.url.orEmpty()
            updateVahanSessionBadge(url)
            lifecycleScope.launch {
                engine.triggerVahanKeepAlive()
                Toast.makeText(this@MainActivity, "Checking Vahan session...", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnStopAutomation.setOnClickListener {
            currentJob?.cancel()
            currentJob = null
            onStatus("Automation stopped by user.", BannerSeverity.WARNING, isRunning = false)
        }

        binding.switchAutoOpenBrowser.isChecked = prefs.autoCollapsePanel
        binding.switchAutoOpenBrowser.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoCollapsePanel = isChecked
        }
    }

    // ==================== SECTION 1: ADD NEW VLTD ====================

    private fun setupAddVltdSection() {
        // State dropdown (Default: Gujarat)
        val stateAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_dropdown_item_1line,
            VahanConstants.INDIAN_STATES
        )
        binding.actvState.setAdapter(stateAdapter)
        binding.actvState.setText(VahanConstants.DEFAULT_VAHAN_STATE_LABEL, false)
        binding.actvState.setOnItemClickListener { _, _, position, _ ->
            val opt = stateAdapter.getItem(position) ?: return@setOnItemClickListener
            selectedStateCode = opt.code
            if (opt.code == "GJ") {
                setupGujaratRtoAdapter()
            } else {
                selectedRtoCode = ""
                binding.actvRto.setText("", false)
                binding.actvRto.setAdapter(
                    ArrayAdapter(
                        this,
                        android.R.layout.simple_dropdown_item_1line,
                        listOf(SelectOption("", "-- Select RTO on Vahan page --"))
                    )
                )
            }
            updateParsedPreview()
        }

        setupGujaratRtoAdapter()

        // WhatsApp Ask Bot shortcut (matches CGM's GPSBull AI +91 8796164767 flow!)
        binding.btnFetchGpsBull.setOnClickListener { launchGpsBullBotLookup() }

        binding.btnPasteDetails.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (clip.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            } else {
                binding.etRawDetails.setText(clip)
                parseAndBindWhatsAppText(clip)
            }
        }

        binding.btnClearDetails.setOnClickListener {
            binding.etRawDetails.setText("")
            binding.etVahanSerial.setText("")
            binding.etLookupImei.setText("")
            updateParsedPreview()
        }

        binding.etRawDetails.addTextChangedListener(simpleAfterTextChanged { text ->
            if (text.isNotBlank()) parseAndBindWhatsAppText(text) else updateParsedPreview()
        })

        binding.etVahanSerial.addTextChangedListener(simpleAfterTextChanged { updateParsedPreview() })

        binding.btnVehiclePaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                .trim().uppercase()
            if (clip.isBlank()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (binding.btnNewVehicle.isChecked) {
                binding.etChassisNo.setText(clip)
            } else {
                binding.etOldRegNo.setText(clip.take(10))
            }
        }

        binding.btnVehicleClear.setOnClickListener {
            binding.etOldRegNo.setText("")
            binding.etChassisNo.setText("")
            binding.etEngineLast5.setText("")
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
            if (binding.btnOldVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase())
            }
            updateParsedPreview()
        })
        binding.etChassisNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (binding.btnNewVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase())
            }
            updateParsedPreview()
        })
        binding.etEngineLast5.addTextChangedListener(simpleAfterTextChanged { updateParsedPreview() })

        binding.btnRunAddVltd.setOnClickListener {
            val serial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase()
            if (serial.isBlank()) {
                onStatus("Paste GPSBull AI details or enter Vahan Serial first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            val isNew = binding.btnNewVehicle.isChecked
            val input = AddVltdInput(
                vahanSerial = serial,
                regType = if (isNew) RegistrationType.NEW_VEHICLE else RegistrationType.OLD_VEHICLE,
                oldRegNo = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase(),
                chassisNo = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase(),
                engineLast5 = binding.etEngineLast5.text?.toString().orEmpty().trim().uppercase(),
                stateCode = selectedStateCode,
                rtoCode = selectedRtoCode
            )
            saveDraftInputs()
            runExclusiveJob { engine.runAddNewVltd(input) }
        }

        binding.btnCaptureScreenshot.setOnClickListener {
            val wv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
            val tag = binding.etVahanSerial.text?.toString().orEmpty()
                .ifBlank { currentPrimaryVehicleNo() }
                .ifBlank { "MANUAL" }
            lifecycleScope.launch {
                val entry = storage.captureWebViewErrorScreenshot(wv, tag)
                Toast.makeText(this@MainActivity, "Saved: ${entry.publicLocation}", Toast.LENGTH_LONG).show()
                onStatus("Screenshot saved: ${entry.publicLocation}", BannerSeverity.SUCCESS, false)
            }
        }
    }

    private fun launchGpsBullBotLookup() {
        val rawImei = binding.etLookupImei.text?.toString().orEmpty().trim()
        if (!GpsBullBotHelper.isValidImei(rawImei)) {
            binding.etLookupImei.error = "Enter valid IMEI (7-22 digits)"
            binding.etLookupImei.requestFocus()
            return
        }
        binding.etLookupImei.error = null
        val url = runCatching { GpsBullBotHelper.buildWhatsAppLookupUrl(rawImei) }.getOrElse { err ->
            binding.etLookupImei.error = err.message ?: "Invalid IMEI"
            return
        }
        Toast.makeText(this, "Copy the GPSBull AI reply and tap Paste here.", Toast.LENGTH_LONG).show()
        val uri = Uri.parse(url)
        val openedBiz = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(GpsBullBotHelper.WHATSAPP_BUSINESS_PACKAGE))
        }.isSuccess
        if (openedBiz) return
        val openedStd = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(GpsBullBotHelper.WHATSAPP_STANDARD_PACKAGE))
        }.isSuccess
        if (openedStd) return
        openExternalUrl(url)
    }

    private fun setupGujaratRtoAdapter() {
        val rtoAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_dropdown_item_1line,
            VahanConstants.GUJARAT_RTOS
        )
        binding.actvRto.setAdapter(rtoAdapter)
        binding.actvRto.setOnItemClickListener { _, _, position, _ ->
            val opt = rtoAdapter.getItem(position) ?: return@setOnItemClickListener
            selectedRtoCode = opt.code
            updateParsedPreview()
        }
    }

    private fun parseAndBindWhatsAppText(raw: String) {
        val parsed = WhatsAppDetailsParser.parseDeviceMessage(raw)
        if (parsed.vahanSerial.isNotBlank()) {
            val current = binding.etVahanSerial.text?.toString().orEmpty()
            if (current != parsed.vahanSerial) {
                binding.etVahanSerial.setText(parsed.vahanSerial)
            }
        }
        if (parsed.imei.isNotBlank() && binding.etActImei.text.isNullOrBlank()) {
            binding.etActImei.setText(parsed.imei)
        }
        if (parsed.imei.isNotBlank() && binding.etLookupImei.text.isNullOrBlank()) {
            binding.etLookupImei.setText(parsed.imei)
        }
        updateParsedPreview()
    }

    private fun updateParsedPreview() {
        val parsed = WhatsAppDetailsParser.parseDeviceMessage(binding.etRawDetails.text?.toString().orEmpty())
        val serial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase()
        val isNew = binding.btnNewVehicle.isChecked
        val rtoLabel = VahanConstants.GUJARAT_RTOS
            .firstOrNull { it.code == selectedRtoCode && it.code.isNotBlank() }?.label ?: "(select RTO)"

        val lines = mutableListOf(
            "Maker    : ${VahanConstants.MAKER_TRIPPLE7BULL_LABEL}",
            "Model    : ${VahanConstants.MODEL_GPSBULL_4G_LABEL}",
            "Provider : ${VahanConstants.PROVIDER_GROWSPACE_LABEL}",
            "Serial   : ${serial.ifBlank { "(paste GPSBull details)" }}"
        )
        if (parsed.imei.isNotBlank()) lines.add("IMEI     : ${parsed.imei}")
        if (parsed.iccid.isNotBlank()) lines.add("ICCID    : ${parsed.iccid}")
        if (isNew) {
            val ch = binding.etChassisNo.text?.toString().orEmpty().trim().uppercase()
            val eng = binding.etEngineLast5.text?.toString().orEmpty().trim().uppercase()
            lines.add("Vehicle  : New | Chassis: ${ch.ifBlank { "-" }} | Eng5: ${eng.ifBlank { "-" }}")
            lines.add("State/RTO: $selectedStateCode / $rtoLabel")
        } else {
            val reg = binding.etOldRegNo.text?.toString().orEmpty().trim().uppercase()
            lines.add("Vehicle  : Old | Reg: ${reg.ifBlank { "(enter Reg No)" }}")
        }
        binding.tvParsedPreview.text = lines.joinToString("\n")
    }

    // ==================== SECTION 2: VLTD ACTIVATION & OTA ====================

    private fun setupActivationSection() {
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

        binding.btnSendOtaOnly.setOnClickListener {
            val imei = binding.etActImei.text?.toString().orEmpty().trim()
            val actv = binding.etActvCode.text?.toString().orEmpty().trim()
            saveDraftInputs()
            runExclusiveJob { engine.sendOtaVltdActivation(imei, actv) }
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
            pickPdfLauncher.launch(arrayOf("application/pdf"))
        }

        binding.btnOpenFilesFromReceipt.setOnClickListener { showSavedFilesDialog() }

        binding.btnDownloadReceipt.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase()
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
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
            if (pdf == null || !pdf.exists()) {
                onStatus("Download Fitment Receipt or tap Pick PDF first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            saveDraftInputs()
            runExclusiveJob { engine.uploadFitmentLetter(veh, pdf) }
        }

        binding.btnFullReceiptAndUpload.setOnClickListener {
            val veh = binding.etReceiptVehicleNo.text?.toString().orEmpty().trim().uppercase()
            if (veh.isBlank()) {
                onStatus("Enter Vehicle Reg / Chassis No first.", BannerSeverity.WARNING, false)
                return@setOnClickListener
            }
            saveDraftInputs()
            runExclusiveJob { engine.runFullReceiptAndUpload(veh) }
        }
    }

    // ==================== TAB 2: BUILT-IN BROWSER CONTROLS ====================

    private fun setupBrowserControls() {
        binding.btnBrowserBack.setOnClickListener {
            val wv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
            if (wv.canGoBack()) wv.goBack()
        }
        binding.btnBrowserForward.setOnClickListener {
            val wv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
            if (wv.canGoForward()) wv.goForward()
        }
        binding.btnBrowserHome.setOnClickListener {
            if (activePortal == PortalTab.VAHAN) {
                binding.vahanWebView.loadUrl(VahanConstants.VAHAN_HOME_URL)
            } else {
                binding.gpsBullWebView.loadUrl(VahanConstants.GPSBULL_OTA_SEND_URL)
            }
        }
        binding.btnBrowserReload.setOnClickListener {
            val wv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
            wv.reload()
        }
        binding.btnBackToAutomation.setOnClickListener { showMainTab(MainTab.AUTOMATION) }
        binding.btnBrowserVahan.setOnClickListener { switchPortalInternal(PortalTab.VAHAN) }
        binding.btnBrowserGpsBull.setOnClickListener { switchPortalInternal(PortalTab.GPSBULL) }
    }

    // ==================== TAB 3: SETTINGS, UPDATES & ACTIVITY LOG ====================

    private fun setupSettingsTab() {
        binding.tvAppVersion.text = "App Updates (v${BuildConfig.VERSION_NAME} • Build ${BuildConfig.VERSION_CODE})"
        binding.etGithubToken.setText(prefs.githubUpdateToken)
        binding.switchAutoCheckUpdates.isChecked = prefs.autoCheckUpdates
        binding.switchAutoCheckUpdates.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoCheckUpdates = isChecked
        }

        binding.btnCheckUpdates.setOnClickListener {
            prefs.githubUpdateToken = binding.etGithubToken.text?.toString().orEmpty()
            checkForAppUpdates(manual = true)
        }
        binding.btnOpenReleases.setOnClickListener {
            openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
        }

        binding.etGpsBullUser.setText(prefs.gpsBullUsername)
        binding.etGpsBullPass.setText(prefs.gpsBullPassword)
        updateGpsBullLoginStatus()

        binding.btnSaveGpsBullLogin.setOnClickListener {
            prefs.gpsBullUsername = binding.etGpsBullUser.text?.toString().orEmpty()
            prefs.gpsBullPassword = binding.etGpsBullPass.text?.toString().orEmpty()
            updateGpsBullLoginStatus()
            logActivity("Saved GPSBull OTA credentials (encrypted).")
            Toast.makeText(this, "GPSBull login saved securely", Toast.LENGTH_SHORT).show()
        }

        binding.etOtaState.setText(prefs.otaState)
        binding.etPollSeconds.setText(prefs.pollIntervalSeconds.toString())
        binding.switchKeepAlive.isChecked = prefs.keepAliveEnabled

        binding.btnSaveWorkflowSettings.setOnClickListener {
            prefs.otaState = binding.etOtaState.text?.toString().orEmpty()
            prefs.pollIntervalSeconds = binding.etPollSeconds.text?.toString()?.toIntOrNull() ?: 5
            prefs.keepAliveEnabled = binding.switchKeepAlive.isChecked
            prefs.githubUpdateToken = binding.etGithubToken.text?.toString().orEmpty()
            logActivity("Updated workflow settings (OTA State=${prefs.otaState}, Poll=${prefs.pollIntervalSeconds}s).")
            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnOpenSavedFiles.setOnClickListener { showSavedFilesDialog() }

        binding.btnClearLogs.setOnClickListener {
            prefs.clearAuditLogs()
            renderAuditLogs()
        }
    }

    private fun updateGpsBullLoginStatus() {
        val saved = prefs.gpsBullUsername.isNotBlank() && prefs.gpsBullPassword.isNotBlank()
        binding.tvGpsBullLoginStatus.text = if (saved) {
            "Saved for user: ${prefs.gpsBullUsername} (encrypted on device)"
        } else {
            "Not saved yet (optional — GPSBull JWT persists after first login)."
        }
        binding.tvGpsBullLoginStatus.setTextColor(
            ContextCompat.getColor(this, if (saved) R.color.vltd_success else R.color.vltd_muted)
        )
    }

    private fun logActivity(message: String) {
        val time = SimpleDateFormat("dd-MM HH:mm:ss", Locale.US).format(Date())
        prefs.appendAuditLog("[$time] $message")
        runOnUiThread { renderAuditLogs() }
    }

    private fun renderAuditLogs() {
        val logs = prefs.getAuditLogs()
        binding.tvAuditLogs.text = logs.ifBlank { "No entries yet." }
    }

    // ==================== CGM-STYLE UPDATE CHECKER & CUSTOM DIALOG ====================

    private fun checkForAppUpdates(manual: Boolean) {
        val token = binding.etGithubToken.text?.toString()?.trim()
            ?.also { prefs.githubUpdateToken = it }
            ?: prefs.githubUpdateToken

        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.text = "Checking GitHub (${AppUpdateChecker.GITHUB_OWNER}/${AppUpdateChecker.GITHUB_REPO})..."
        binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.vltd_muted))

        lifecycleScope.launch {
            val result = AppUpdateChecker.checkForUpdate(
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
                githubToken = token
            )
            binding.btnCheckUpdates.isEnabled = true
            if (isFinishing || isDestroyed) return@launch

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
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Up to Date")
                            .setMessage("You already have the latest version (v${result.currentVersion}).")
                            .setPositiveButton("OK", null)
                            .setNeutralButton("GitHub Releases") { _, _ ->
                                openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
                            }
                            .show()
                    }
                }
                is UpdateCheckResult.PrivateRepoAuthRequired -> {
                    binding.tvUpdateStatus.text = "Private repo — add a GitHub token in Settings or open Releases."
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vltd_warning))
                    if (manual) {
                        MaterialAlertDialogBuilder(this@MainActivity)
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
                            .show()
                    }
                }
                is UpdateCheckResult.Error -> {
                    binding.tvUpdateStatus.text = result.message
                    binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.vltd_error))
                    if (manual) {
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Update Check Failed")
                            .setMessage(result.message)
                            .setPositiveButton("Retry") { _, _ -> checkForAppUpdates(manual = true) }
                            .setNeutralButton("GitHub Releases") { _, _ ->
                                openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(info: AppUpdateInfo, token: String) {
        val dlgBinding = DialogUpdateAvailableBinding.inflate(LayoutInflater.from(this))
        dlgBinding.tvUpdateDialogTitle.text = "New Update Available"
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

        dlgBinding.btnUpdateClose.setOnClickListener { dialog.dismiss() }

        dlgBinding.btnUpdateNow.setOnClickListener {
            if (info.apkDownloadUrl.isBlank() && info.apiAssetUrl.isBlank()) {
                openExternalUrl(info.releaseHtmlUrl)
                dialog.dismiss()
                return@setOnClickListener
            }

            dlgBinding.btnUpdateNow.isEnabled = false
            dlgBinding.btnUpdateClose.isEnabled = false
            dlgBinding.pbUpdateDownload.visibility = View.VISIBLE
            dlgBinding.pbUpdateDownload.progress = 0
            dlgBinding.tvUpdateDialogProgress.visibility = View.VISIBLE
            dlgBinding.tvUpdateDialogProgress.text = "Starting download... 0%"
            dialog.setCancelable(false)

            lifecycleScope.launch {
                val res = AppUpdateChecker.downloadUpdateApk(
                    context = this@MainActivity,
                    info = info,
                    githubToken = token
                ) { pct ->
                    runOnUiThread {
                        dlgBinding.pbUpdateDownload.progress = pct
                        dlgBinding.tvUpdateDialogProgress.text = "Downloading v${info.versionName}... $pct%"
                    }
                }

                dlgBinding.btnUpdateClose.isEnabled = true
                dlgBinding.btnUpdateNow.isEnabled = true
                dialog.setCancelable(true)

                res.onSuccess { apkFile ->
                    dlgBinding.tvUpdateDialogProgress.text = "Verified! Opening Android installer..."
                    if (!AppUpdateChecker.canInstallPackages(this@MainActivity)) {
                        dlgBinding.tvUpdateDialogProgress.text =
                            "Enable 'Allow from this source' then tap Update Now again."
                        AppUpdateChecker.openInstallPermissionSettings(this@MainActivity)
                        return@onSuccess
                    }
                    runCatching {
                        AppUpdateChecker.launchApkInstaller(this@MainActivity, apkFile)
                        dialog.dismiss()
                    }.onFailure { ex ->
                        dlgBinding.tvUpdateDialogProgress.text = "Installer error: ${ex.message}"
                    }
                }.onFailure { ex ->
                    dlgBinding.tvUpdateDialogProgress.text = "Failed: ${ex.message}"
                    logActivity("Update download failed: ${ex.message}")
                }
            }
        }

        dialog.show()
    }

    // ==================== SAVED FILES DIALOG ====================

    private fun showSavedFilesDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_files, null)
        val listView = view.findViewById<ListView>(R.id.lvSavedFiles)
        val tvEmpty = view.findViewById<TextView>(R.id.tvEmptyFiles)

        val entries = storage.listSavedFiles()
        if (entries.isEmpty()) {
            listView.visibility = View.GONE
            tvEmpty.visibility = View.VISIBLE
        } else {
            val fmt = SimpleDateFormat("dd-MM HH:mm", Locale.US)
            val labels = entries.map { e ->
                val kb = (e.sizeBytes / 1024L).coerceAtLeast(1)
                "[${if (e.displayName.endsWith(".pdf")) "PDF" else "ERR"}] ${e.displayName}\n${e.publicLocation} • ${kb}KB • ${fmt.format(Date(e.modifiedMs))}"
            }
            listView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
            listView.setOnItemClickListener { _, _, position, _ ->
                showFileActionsDialog(entries[position])
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Saved Screenshots & Receipts (${entries.size})")
            .setView(view)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showFileActionsDialog(entry: SavedFileEntry) {
        val isPdf = entry.displayName.endsWith(".pdf", ignoreCase = true)
        val actions = if (isPdf) {
            arrayOf("Open PDF", "Share", "Select for Fitment Letter Upload")
        } else {
            arrayOf("View Screenshot", "Share")
        }
        AlertDialog.Builder(this)
            .setTitle(entry.displayName)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openSavedFile(entry, isPdf)
                    1 -> shareSavedFile(entry, isPdf)
                    2 -> {
                        selectedPdfFile = entry.file
                        prefs.lastPdfPath = entry.file.absolutePath
                        binding.tvSelectedPdf.text = "PDF: ${entry.displayName}"
                        binding.toggleWorkflowMode.check(R.id.btnModeReceipt)
                        showMainTab(MainTab.AUTOMATION)
                    }
                }
            }
            .show()
    }

    private fun openSavedFile(entry: SavedFileEntry, isPdf: Boolean) {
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
        runCatching {
            val uri = storage.getShareableUri(entry.file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = if (isPdf) "application/pdf" else "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share ${entry.displayName}"))
        }
    }

    // ==================== HELPERS & DRAFT PERSISTENCE ====================

    private fun syncVehicleNoAcrossTabs(vehNo: String) {
        if (binding.etActVehicleNo.text?.toString()?.trim().orEmpty() != vehNo) {
            binding.etActVehicleNo.setText(vehNo)
        }
        if (binding.etReceiptVehicleNo.text?.toString()?.trim().orEmpty() != vehNo) {
            binding.etReceiptVehicleNo.setText(vehNo)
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

    private fun runExclusiveJob(block: suspend () -> Unit) {
        currentJob?.cancel()
        currentJob = lifecycleScope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                onStatus("Unexpected error: ${ex.message}", BannerSeverity.ERROR, isRunning = false)
            }
        }
    }

    private fun startVahanKeepAliveLoop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    delay(4 * 60 * 1000L)
                    if (prefs.keepAliveEnabled) {
                        engine.triggerVahanKeepAlive()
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
        if (prefs.lastRawDetails.isNotBlank()) binding.etRawDetails.setText(prefs.lastRawDetails)
        if (prefs.lastVahanSerial.isNotBlank()) binding.etVahanSerial.setText(prefs.lastVahanSerial)

        if (prefs.lastRegType == RegistrationType.NEW_VEHICLE) {
            binding.regTypeToggleGroup.check(R.id.btnNewVehicle)
        } else {
            binding.regTypeToggleGroup.check(R.id.btnOldVehicle)
        }

        binding.etOldRegNo.setText(prefs.lastOldRegNo)
        binding.etChassisNo.setText(prefs.lastChassisNo)
        binding.etEngineLast5.setText(prefs.lastEngineLast5)

        selectedStateCode = prefs.lastStateCode
        val stateOpt = VahanConstants.INDIAN_STATES.firstOrNull { it.code == selectedStateCode }
        if (stateOpt != null) binding.actvState.setText(stateOpt.label, false)

        selectedRtoCode = prefs.lastRtoCode
        val rtoOpt = VahanConstants.GUJARAT_RTOS.firstOrNull { it.code == selectedRtoCode && it.code.isNotBlank() }
        if (rtoOpt != null) binding.actvRto.setText(rtoOpt.label, false)

        binding.etActVehicleNo.setText(prefs.lastActVehicleNo)
        binding.etReceiptVehicleNo.setText(prefs.lastActVehicleNo)
        binding.etActImei.setText(prefs.lastImei)
        binding.etLookupImei.setText(prefs.lastImei)
        binding.etActvCode.setText(prefs.lastActvCode)
        binding.etCustomerName.setText(prefs.lastCustomerName)
        binding.etCustomerMobile.setText(prefs.lastCustomerMobile)

        if (prefs.lastPdfPath.isNotBlank()) {
            val f = File(prefs.lastPdfPath)
            if (f.exists()) {
                selectedPdfFile = f
                binding.tvSelectedPdf.text = "PDF: ${f.name}"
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
        prefs.lastStateCode = selectedStateCode
        prefs.lastRtoCode = selectedRtoCode
        prefs.lastActVehicleNo = binding.etActVehicleNo.text?.toString().orEmpty().trim().uppercase()
        prefs.lastImei = binding.etActImei.text?.toString().orEmpty().trim()
        prefs.lastActvCode = binding.etActvCode.text?.toString().orEmpty().trim()
        prefs.lastCustomerName = binding.etCustomerName.text?.toString().orEmpty().trim()
        prefs.lastCustomerMobile = binding.etCustomerMobile.text?.toString().orEmpty().trim()
        prefs.lastPdfPath = selectedPdfFile?.absolutePath.orEmpty()
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "No browser app found", Toast.LENGTH_SHORT).show()
        }
    }

    // ==================== AUTOMATION ENGINE CALLBACKS ====================

    override fun onStatus(message: String, severity: BannerSeverity, isRunning: Boolean) {
        runOnUiThread {
            binding.tvLastStatus.text = message
            binding.btnStopAutomation.visibility = if (isRunning) View.VISIBLE else View.GONE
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
        runOnUiThread { switchPortalInternal(tab) }
    }

    override fun onCollapsePanel(collapse: Boolean) {
        runOnUiThread {
            // CGM-style UX: auto-jump to full-screen Browser tab for Save / Close / OTP / Login
            if (collapse) {
                showMainTab(MainTab.BROWSER)
            } else {
                showMainTab(MainTab.AUTOMATION)
            }
        }
    }

    override fun onImeiIccidCaptured(imei: String, iccid: String) {
        runOnUiThread {
            if (imei.isNotBlank()) {
                binding.etActImei.setText(imei)
                binding.etLookupImei.setText(imei)
            }
            logActivity("Verified IMEI=$imei ICCID=$iccid")
            updateParsedPreview()
            saveDraftInputs()
        }
    }

    override fun onActivationStatusUpdated(result: ActivationStatusResult) {
        runOnUiThread {
            if (result.imei.isNotBlank()) {
                binding.etActImei.setText(result.imei)
                binding.etLookupImei.setText(result.imei)
            }
            if (result.actvCode.isNotBlank()) binding.etActvCode.setText(result.actvCode)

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
    }

    override fun onErrorScreenshotSaved(entry: SavedFileEntry, reason: String) {
        runOnUiThread {
            showPersistentAlert("Error Screenshot Saved", "${entry.publicLocation}\n$reason", isError = true)
            logActivity("Screenshot saved: ${entry.displayName} ($reason)")
            Toast.makeText(this, "Error screenshot saved: ${entry.publicLocation}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onReceiptPdfSaved(entry: SavedFileEntry) {
        runOnUiThread {
            selectedPdfFile = entry.file
            prefs.lastPdfPath = entry.file.absolutePath
            binding.tvSelectedPdf.text = "PDF: ${entry.displayName}"
            logActivity("Receipt PDF saved: ${entry.displayName}")
            Toast.makeText(this, "Saved Receipt: ${entry.publicLocation}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSessionExpired(portal: PortalTab, url: String) {
        runOnUiThread {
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

    private inner class AndroidJsBridge {
        @JavascriptInterface
        fun onKeepAliveResult(alive: Boolean, url: String) {
            runOnUiThread {
                if (!alive) {
                    updateVahanSessionBadge(url)
                    showPersistentAlert(
                        "Vahan Session Expired",
                        "Please log in & solve CAPTCHA in Browser tab (your form data is saved).",
                        isError = false
                    )
                } else if (url.startsWith("http")) {
                    updateVahanSessionBadge(url)
                }
            }
        }

        @JavascriptInterface
        fun onReceiptPopupUrl(url: String) {
            runOnUiThread {
                if (url.isNotBlank()) handleDetectedReceiptUrl(url)
            }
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
}
