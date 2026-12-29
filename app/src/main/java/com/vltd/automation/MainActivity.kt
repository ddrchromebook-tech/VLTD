package com.vltd.automation

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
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
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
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
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.vltd.automation.data.AppPreferences
import com.vltd.automation.data.VahanConstants
import com.vltd.automation.databinding.ActivityMainBinding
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
    private var isPanelExpanded: Boolean = true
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

        setupPanelMaxHeight()
        setupWebViews()

        engine = AutomationEngine(
            vahanWebView = binding.vahanWebView,
            gpsBullWebView = binding.gpsBullWebView,
            prefs = prefs,
            storage = storage,
            listener = this
        )

        setupTopBarAndTabs()
        setupAddVltdTab()
        setupActivationTab()
        setupReceiptTab()
        restoreDraftInputs()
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

    private fun setupPanelMaxHeight() {
        val maxHeight = (resources.displayMetrics.heightPixels * 0.46f).toInt()
        binding.panelScrollView.viewTreeObserver.addOnGlobalLayoutListener {
            val lp = binding.panelScrollView.layoutParams
            if (binding.panelScrollView.measuredHeight > maxHeight && lp.height != maxHeight) {
                lp.height = maxHeight
                binding.panelScrollView.layoutParams = lp
            }
        }
    }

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
                    updateVahanSessionIndicator(safeUrl)
                }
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
                        if (popupUrl.isNotBlank()) {
                            handleDetectedReceiptUrl(popupUrl)
                        }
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
                    // Manual Print clicked by user: still auto-download & rename with Vehicle No!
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

    private fun updateVahanSessionIndicator(url: String) {
        val expired = VahanConstants.VAHAN_SESSION_EXPIRED_MARKERS.any {
            url.contains(it, ignoreCase = true)
        }
        val dotColor = when {
            expired -> ContextCompat.getColor(this, R.color.status_fail_fg)
            url.contains("/vltdmaker/vahan/user/") -> ContextCompat.getColor(this, R.color.status_pass_fg)
            else -> ContextCompat.getColor(this, R.color.status_warn_fg)
        }
        (binding.sessionDot.background as? GradientDrawable)?.setColor(dotColor)
    }

    private fun setupTopBarAndTabs() {
        binding.portalToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.btnPortalVahan -> switchPortalInternal(PortalTab.VAHAN)
                R.id.btnPortalGpsBull -> switchPortalInternal(PortalTab.GPSBULL)
            }
        }

        binding.btnReloadPage.setOnClickListener {
            val activeWv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
            activeWv.reload()
        }

        binding.btnSavedFiles.setOnClickListener { showSavedFilesDialog() }
        binding.btnCheckUpdates.setOnClickListener { checkForAppUpdates(manual = true) }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }

        val togglePanelAction = View.OnClickListener { setPanelExpanded(!isPanelExpanded) }
        binding.btnTogglePanel.setOnClickListener(togglePanelAction)
        binding.tvPanelHint.setOnClickListener(togglePanelAction)

        binding.btnStopAutomation.setOnClickListener {
            currentJob?.cancel()
            currentJob = null
            onStatus("Automation stopped by user.", BannerSeverity.WARNING, isRunning = false)
        }

        binding.workflowTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                val pos = tab?.position ?: 0
                binding.tabAddVltd.visibility = if (pos == 0) View.VISIBLE else View.GONE
                binding.tabActivation.visibility = if (pos == 1) View.VISIBLE else View.GONE
                binding.tabReceipt.visibility = if (pos == 2) View.VISIBLE else View.GONE
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) = Unit
            override fun onTabReselected(tab: TabLayout.Tab?) = Unit
        })
    }

    private fun switchPortalInternal(tab: PortalTab) {
        activePortal = tab
        binding.vahanWebView.visibility = if (tab == PortalTab.VAHAN) View.VISIBLE else View.GONE
        binding.gpsBullWebView.visibility = if (tab == PortalTab.GPSBULL) View.VISIBLE else View.GONE
    }

    private fun setPanelExpanded(expanded: Boolean) {
        isPanelExpanded = expanded
        binding.automationPanelContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.btnTogglePanel.rotation = if (expanded) 0f else 180f
        binding.tvPanelHint.text = if (expanded) "Hide" else "Panel"
    }

    private fun setupAddVltdTab() {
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
        }

        setupGujaratRtoAdapter()

        // WhatsApp message paste & auto-parse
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
            binding.tvParsedMeta.text = "Maker: TRIPPLE7BULL | Model: GPSBULL-4G | Provider: Growspace"
        }

        binding.etRawDetails.addTextChangedListener(simpleAfterTextChanged { text ->
            if (text.isNotBlank()) parseAndBindWhatsAppText(text)
        })

        // Registration type toggle (Old vs New Vehicle)
        binding.regTypeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isNew = checkedId == R.id.btnNewVehicle
            binding.layoutOldVehicle.visibility = if (isNew) View.GONE else View.VISIBLE
            binding.layoutNewVehicle.visibility = if (isNew) View.VISIBLE else View.GONE
        }

        // Sync vehicle reg/chassis number automatically into Tab 2 & Tab 3
        binding.etOldRegNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (binding.btnOldVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase())
            }
        })
        binding.etChassisNo.addTextChangedListener(simpleAfterTextChanged { txt ->
            if (binding.btnNewVehicle.isChecked && txt.isNotBlank()) {
                syncVehicleNoAcrossTabs(txt.trim().uppercase())
            }
        })

        binding.btnRunAddVltd.setOnClickListener {
            val serial = binding.etVahanSerial.text?.toString().orEmpty().trim().uppercase()
            if (serial.isBlank()) {
                onStatus("Paste WhatsApp details or enter Vahan Serial first.", BannerSeverity.WARNING, false)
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
        val metaParts = mutableListOf<String>()
        if (parsed.vahanSerial.isNotBlank()) metaParts.add("Serial: ${parsed.vahanSerial}")
        if (parsed.imei.isNotBlank()) metaParts.add("IMEI: ${parsed.imei}")
        if (parsed.iccid.isNotBlank()) metaParts.add("ICCID: ${parsed.iccid.takeLast(6)}")
        if (parsed.deviceType.isNotBlank()) metaParts.add("Type: ${parsed.deviceType}")
        binding.tvParsedMeta.text = if (metaParts.isNotEmpty()) {
            metaParts.joinToString("  |  ")
        } else {
            "No 'Vahan:' serial detected yet — check pasted text."
        }
    }

    private fun setupActivationTab() {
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

    private fun setupReceiptTab() {
        binding.btnPickPdf.setOnClickListener {
            pickPdfLauncher.launch(arrayOf("application/pdf"))
        }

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
                    delay(4 * 60 * 1000L) // Gentle keep-alive every 4 minutes while foregrounded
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
                if (!isPanelExpanded) {
                    setPanelExpanded(true)
                    return
                }
                val activeWv = if (activePortal == PortalTab.VAHAN) binding.vahanWebView else binding.gpsBullWebView
                if (activePortal == PortalTab.GPSBULL && activeWv.canGoBack()) {
                    activeWv.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(
                        this@MainActivity,
                        "Press Back again to exit (keeps sessions safe)",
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

    // ==================== DIALOGS: SETTINGS & SAVED FILES ====================

    private fun showSettingsDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val etUser = view.findViewById<TextInputEditText>(R.id.etGpsBullUser)
        val etPass = view.findViewById<TextInputEditText>(R.id.etGpsBullPass)
        val etOtaState = view.findViewById<TextInputEditText>(R.id.etOtaState)
        val etPoll = view.findViewById<TextInputEditText>(R.id.etPollSeconds)
        val swKeepAlive = view.findViewById<MaterialSwitch>(R.id.switchKeepAlive)
        val swAutoCollapse = view.findViewById<MaterialSwitch>(R.id.switchAutoCollapse)
        val tvCurrentVersion = view.findViewById<TextView>(R.id.tvCurrentVersion)
        val swAutoUpdates = view.findViewById<MaterialSwitch>(R.id.switchAutoCheckUpdates)
        val etGithubToken = view.findViewById<TextInputEditText>(R.id.etGithubToken)
        val btnCheckNow = view.findViewById<MaterialButton>(R.id.btnSettingsCheckUpdates)

        etUser.setText(prefs.gpsBullUsername)
        etPass.setText(prefs.gpsBullPassword)
        etOtaState.setText(prefs.otaState)
        etPoll.setText(prefs.pollIntervalSeconds.toString())
        swKeepAlive.isChecked = prefs.keepAliveEnabled
        swAutoCollapse.isChecked = prefs.autoCollapsePanel
        tvCurrentVersion.text =
            "Installed version: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
        swAutoUpdates.isChecked = prefs.autoCheckUpdates
        etGithubToken.setText(prefs.githubUpdateToken)

        val settingsDialog = MaterialAlertDialogBuilder(this)
            .setTitle("VLTD Automation Settings")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                prefs.gpsBullUsername = etUser.text?.toString().orEmpty()
                prefs.gpsBullPassword = etPass.text?.toString().orEmpty()
                prefs.otaState = etOtaState.text?.toString().orEmpty()
                prefs.pollIntervalSeconds = etPoll.text?.toString()?.toIntOrNull() ?: 5
                prefs.keepAliveEnabled = swKeepAlive.isChecked
                prefs.autoCollapsePanel = swAutoCollapse.isChecked
                prefs.autoCheckUpdates = swAutoUpdates.isChecked
                prefs.githubUpdateToken = etGithubToken.text?.toString().orEmpty()
                Toast.makeText(this, "Settings saved securely", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .create()

        btnCheckNow.setOnClickListener {
            prefs.githubUpdateToken = etGithubToken.text?.toString().orEmpty()
            prefs.autoCheckUpdates = swAutoUpdates.isChecked
            settingsDialog.dismiss()
            checkForAppUpdates(manual = true)
        }

        settingsDialog.show()
    }

    // ==================== IN-APP UPDATE CHECKER & DIALOG ====================

    private fun checkForAppUpdates(manual: Boolean) {
        var checkingDialog: AlertDialog? = null
        if (manual) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(48, 36, 48, 36)
                addView(ProgressBar(this@MainActivity).apply { isIndeterminate = true })
                addView(TextView(this@MainActivity).apply {
                    text = "Checking GitHub (${AppUpdateChecker.GITHUB_OWNER}/${AppUpdateChecker.GITHUB_REPO})..."
                    setPadding(32, 16, 0, 0)
                    textSize = 13f
                })
            }
            checkingDialog = MaterialAlertDialogBuilder(this)
                .setTitle("Check for Updates")
                .setView(box)
                .setCancelable(true)
                .show()
        }

        lifecycleScope.launch {
            val result = AppUpdateChecker.checkForUpdate(
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
                githubToken = prefs.githubUpdateToken
            )
            checkingDialog?.dismiss()
            if (isFinishing || isDestroyed) return@launch

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    showUpdateAvailableDialog(result.info)
                }
                is UpdateCheckResult.UpToDate -> {
                    if (manual) {
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("App is Up to Date")
                            .setMessage(
                                "You already have the latest version.\n\n" +
                                    "Installed: v${result.currentVersion}\n" +
                                    "Latest on GitHub: v${result.latestVersion}"
                            )
                            .setPositiveButton("OK", null)
                            .setNeutralButton("Open GitHub") { _, _ ->
                                openExternalUrl(AppUpdateChecker.REPO_HTML_URL)
                            }
                            .show()
                    }
                }
                is UpdateCheckResult.PrivateRepoAuthRequired -> {
                    if (manual) {
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Private Repository Detected")
                            .setMessage(
                                "GitHub repo (${AppUpdateChecker.GITHUB_OWNER}/${AppUpdateChecker.GITHUB_REPO}) is currently private, so anonymous update checks returned HTTP 404.\n\n" +
                                    "To enable 1-tap in-app updates:\n" +
                                    "• Either make the repo Public on GitHub, OR\n" +
                                    "• Add a read-only GitHub token in Settings."
                            )
                            .setPositiveButton("Open Settings") { _, _ -> showSettingsDialog() }
                            .setNeutralButton("Open GitHub") { _, _ -> openExternalUrl(result.repoUrl) }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
                is UpdateCheckResult.Error -> {
                    if (manual) {
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Update Check Failed")
                            .setMessage(result.message)
                            .setPositiveButton("Retry") { _, _ -> checkForAppUpdates(manual = true) }
                            .setNeutralButton("Open GitHub") { _, _ ->
                                openExternalUrl(AppUpdateChecker.RELEASES_HTML_URL)
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(info: AppUpdateInfo) {
        val message = buildString {
            append("Current Version: v${BuildConfig.VERSION_NAME}\n")
            append("New Version: v${info.versionName}\n\n")
            append("What's New:\n")
            append(info.changelog)
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Update Available (v${info.versionName})")
            .setMessage(message)
            .setNegativeButton("Later", null)
            .setNeutralButton("Open GitHub") { _, _ ->
                openExternalUrl(info.releaseHtmlUrl)
            }

        if (info.apkDownloadUrl.isNotBlank() || info.apiAssetUrl.isNotBlank()) {
            builder.setPositiveButton("Download & Install") { _, _ ->
                downloadAndInstallUpdate(info)
            }
        } else {
            builder.setPositiveButton("Download on GitHub") { _, _ ->
                openExternalUrl(info.releaseHtmlUrl)
            }
        }
        builder.show()
    }

    private fun downloadAndInstallUpdate(info: AppUpdateInfo) {
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
        }
        val tvPct = TextView(this).apply {
            text = "Downloading v${info.versionName}... 0%"
            setPadding(0, 0, 0, 16)
            textSize = 13f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 36)
            addView(tvPct)
            addView(progressBar)
        }

        val downloadDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Downloading Update")
            .setView(box)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val result = AppUpdateChecker.downloadUpdateApk(
                context = this@MainActivity,
                info = info,
                githubToken = prefs.githubUpdateToken
            ) { pct ->
                runOnUiThread {
                    progressBar.progress = pct
                    tvPct.text = "Downloading v${info.versionName}... $pct%"
                }
            }
            downloadDialog.dismiss()

            result.onSuccess { apkFile ->
                launchApkInstaller(apkFile)
            }.onFailure { ex ->
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Download Failed")
                    .setMessage("${ex.message}\n\nYou can also download directly from GitHub.")
                    .setPositiveButton("Open GitHub") { _, _ ->
                        openExternalUrl(info.releaseHtmlUrl)
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Allow App Installs")
                .setMessage("Please enable 'Allow from this source' for VLTD Automation so Android can install the downloaded update APK.")
                .setPositiveButton("Open Setting") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        runCatching {
            val uri = storage.getShareableUri(apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.onFailure { ex ->
            Toast.makeText(this, "Could not start installer: ${ex.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "No browser app found", Toast.LENGTH_SHORT).show()
        }
    }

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
                val chosen = entries[position]
                showFileActionsDialog(chosen)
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
                        binding.workflowTabs.getTabAt(2)?.select()
                        setPanelExpanded(true)
                        Toast.makeText(this, "Selected ${entry.displayName}", Toast.LENGTH_SHORT).show()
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

    // ==================== AUTOMATION ENGINE CALLBACKS ====================

    override fun onStatus(message: String, severity: BannerSeverity, isRunning: Boolean) {
        runOnUiThread {
            binding.tvStatusMessage.text = message
            binding.btnStopAutomation.visibility = if (isRunning) View.VISIBLE else View.GONE

            val (bgRes, fgRes) = when (severity) {
                BannerSeverity.INFO -> R.color.status_info_bg to R.color.status_info_fg
                BannerSeverity.RUNNING -> R.color.status_info_bg to R.color.status_info_fg
                BannerSeverity.SUCCESS -> R.color.status_pass_bg to R.color.status_pass_fg
                BannerSeverity.WARNING -> R.color.status_warn_bg to R.color.status_warn_fg
                BannerSeverity.ERROR -> R.color.status_fail_bg to R.color.status_fail_fg
            }
            binding.statusBanner.setBackgroundColor(ContextCompat.getColor(this, bgRes))
            binding.tvStatusMessage.setTextColor(ContextCompat.getColor(this, fgRes))
        }
    }

    override fun onSwitchPortal(tab: PortalTab) {
        runOnUiThread {
            val targetId = if (tab == PortalTab.VAHAN) R.id.btnPortalVahan else R.id.btnPortalGpsBull
            if (binding.portalToggleGroup.checkedButtonId != targetId) {
                binding.portalToggleGroup.check(targetId)
            } else {
                switchPortalInternal(tab)
            }
        }
    }

    override fun onCollapsePanel(collapse: Boolean) {
        runOnUiThread { setPanelExpanded(!collapse) }
    }

    override fun onImeiIccidCaptured(imei: String, iccid: String) {
        runOnUiThread {
            if (imei.isNotBlank()) binding.etActImei.setText(imei)
            binding.tvParsedMeta.text = "Verified OK  |  IMEI: $imei  |  ICCID: $iccid"
            saveDraftInputs()
        }
    }

    override fun onActivationStatusUpdated(result: ActivationStatusResult) {
        runOnUiThread {
            if (result.imei.isNotBlank()) binding.etActImei.setText(result.imei)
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
            if (passed) R.color.status_pass_bg else R.color.status_fail_bg
        )
        val fg = ContextCompat.getColor(
            this,
            if (passed) R.color.status_pass_fg else R.color.status_fail_fg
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
            Toast.makeText(
                this,
                "Error screenshot saved: ${entry.publicLocation}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onReceiptPdfSaved(entry: SavedFileEntry) {
        runOnUiThread {
            selectedPdfFile = entry.file
            prefs.lastPdfPath = entry.file.absolutePath
            binding.tvSelectedPdf.text = "PDF: ${entry.displayName}"
            Toast.makeText(
                this,
                "Saved Receipt: ${entry.publicLocation}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onSessionExpired(portal: PortalTab, url: String) {
        runOnUiThread {
            if (portal == PortalTab.VAHAN) {
                updateVahanSessionIndicator(url)
            }
        }
    }

    private inner class AndroidJsBridge {
        @JavascriptInterface
        fun onKeepAliveResult(alive: Boolean, url: String) {
            runOnUiThread {
                if (!alive) {
                    updateVahanSessionIndicator(url)
                    onStatus(
                        "Vahan session expired — login & solve CAPTCHA (your form data is saved).",
                        BannerSeverity.WARNING,
                        isRunning = false
                    )
                }
            }
        }

        @JavascriptInterface
        fun onReceiptPopupUrl(url: String) {
            runOnUiThread {
                if (url.isNotBlank()) {
                    handleDetectedReceiptUrl(url)
                }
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
