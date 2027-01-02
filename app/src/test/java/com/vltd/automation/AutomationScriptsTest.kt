package com.vltd.automation

import com.vltd.automation.data.VahanConstants
import com.vltd.automation.webview.AutomationEngine
import com.vltd.automation.webview.AutomationEngine.Companion.optNonNullString
import com.vltd.automation.webview.AutomationScripts
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationScriptsTest {

    @Test
    fun qEscapesQuotesBackslashesNewlinesScriptCloseAndLineSeparators() {
        val payload = "a'b\"c\\d\ne\rf</script>\u2028\u2029; alert(1)//"
        val quoted = AutomationScripts.q(payload)

        assertTrue(quoted.startsWith("\"") && quoted.endsWith("\""))
        assertTrue(quoted.contains("\\\""))
        assertTrue(quoted.contains("\\\\"))
        assertTrue(quoted.contains("\\n"))
        assertTrue(quoted.contains("\\r"))
        assertFalse("Closing </script> must be escaped", quoted.contains("</script>"))
        assertFalse("Raw U+2028 must be escaped", quoted.contains("\u2028"))
        assertFalse("Raw U+2029 must be escaped", quoted.contains("\u2029"))
        assertTrue(quoted.contains("\\u2028"))
        assertTrue(quoted.contains("\\u2029"))
    }

    @Test
    fun allScriptGeneratorsProduceNonEmptyIifes() {
        val scripts = listOf(
            AutomationScripts.vahanAutoFillLoginJs("test_user", "P@ss\"'\\word\u2028"),
            AutomationScripts.vahanAutoFillLoginJs("test_user", "P@ss\"'\\word\u2028", forceRefill = true),
            AutomationScripts.isVahanIdleJs(),
            AutomationScripts.installVahanResilienceHookJs(),
            AutomationScripts.recoverFromVahanAjaxErrorJs(),
            AutomationScripts.detectProxyErrorPageJs(),
            AutomationScripts.vahanKeepAliveJs(),
            AutomationScripts.readVahanErrorsJs(),
            AutomationScripts.dismissPrimeFacesMessageDlgJs(),
            AutomationScripts.selectAddNewVltdRadioJs(),
            AutomationScripts.checkElementExistsJs("kit_maker"),
            AutomationScripts.checkElementVisibleJs("kit_maker"),
            AutomationScripts.selectPfOneMenuJs("widget_kit_maker", "kit_maker_input", "150", "TRIPPLE7BULL"),
            AutomationScripts.checkSelectHasOptionJs("kit_alloted_model_input", "GPSB4GA", "GPSBULL-4G"),
            AutomationScripts.fillVltdSerialAndTriggerJs("GPSB4GA000000000001"),
            AutomationScripts.readImeiIccidAndErrorsJs(),
            AutomationScripts.selectGrowspaceServiceProviderJs("27"),
            AutomationScripts.fillTextInputJs("reg_no", "GJ-01 XX 0001", fireBlur = true, stripNonAlnum = true),
            AutomationScripts.clickGetDetailsButtonJs(),
            AutomationScripts.checkPostGetDetailsStateJs(),
            AutomationScripts.scrollToErrorBannerJs(),
            AutomationScripts.selectPendingStatusAndCheckReg1Js(forceReload = true),
            AutomationScripts.selectVehicleInDropdownByPrefixJs("widget_reg1", "reg1_input", "GJ01XX0001"),
            AutomationScripts.closeActivationDialogJs(),
            AutomationScripts.clickViewActivationStatusJs(allowDialogRefresh = true),
            AutomationScripts.scrapeActivationStatusJs(),
            AutomationScripts.tickFinalActivationCheckboxesJs(),
            AutomationScripts.fillFinalActivationInputsJs("Test Owner", "+91 99999 99999"),
            AutomationScripts.installGpsBullBackgroundRafFixJs(),
            AutomationScripts.gpsBullSelectTabJs("recent"),
            AutomationScripts.checkGpsBullStateJs(),
            AutomationScripts.gpsBullClearExpiredJwtJs(),
            AutomationScripts.gpsBullAutoLoginJs("test_user", "P@ss\"'\\word\u2028"),
            AutomationScripts.gpsBullFillImeiAndOpenCommandSetJs("860000000000001"),
            AutomationScripts.gpsBullClickListboxOptionJs("9", "VLTD Activation", "Gujrat", "command set"),
            AutomationScripts.gpsBullOpenStateSelectJs("Gujrat", "Gujarat"),
            AutomationScripts.gpsBullFillUniqueCodeJs("123456"),
            AutomationScripts.gpsBullVerifySendReadyJs("123456"),
            AutomationScripts.gpsBullClickSendToDeviceJs(),
            AutomationScripts.gpsBullClickRefreshRecentJs(),
            AutomationScripts.gpsBullSnapshotRecentCommandsJs("860000000000001", "123456"),
            AutomationScripts.gpsBullReadNewRecentCommandStatusJs("860000000000001", "123456", "{\"matchCount\":0,\"whenKeys\":[]}"),
            AutomationScripts.checkGpsBullRemoteStateJs(),
            AutomationScripts.gpsBullRemoteFillImeiAndConnectJs("860000000000001"),
            AutomationScripts.gpsBullRemoteReadStatusJs("860000000000001"),
            AutomationScripts.gpsBullRemoteDisconnectJs(),
            AutomationScripts.installReceiptInterceptorJs(),
            AutomationScripts.checkPrintableReceiptPageJs(),
            AutomationScripts.toggleReceiptPrintCssJs(hideChrome = true),
            AutomationScripts.toggleReceiptPrintCssJs(hideChrome = false),
            AutomationScripts.measureDesktopReceiptJs(),
            AutomationScripts.fillReceiptAndClickPrintJs("GJ01XX0001"),
            AutomationScripts.listEmbeddedPdfUrlsJs(),
            AutomationScripts.findEmbeddedPdfUrlJs(),
            AutomationScripts.findEmbeddedPdfUrlJs("""["https://vahan.parivahan.gov.in/old.pdf"]"""),
            AutomationScripts.fetchReceiptPdfViaInPagePostOrBlobJs("", "GJ01XX0001", "tx_1"),
            AutomationScripts.triggerUploadFileChooserJs(),
            AutomationScripts.uploadChunkInitJs(),
            AutomationScripts.clearUploadChunksJs(),
            AutomationScripts.uploadChunkAppendJs("JVBERi0xLjQK"),
            AutomationScripts.uploadChunkAttachJs("Fitment_Receipt_GJ01XX0001.pdf"),
            AutomationScripts.checkUploadQueuedStateJs(),
            AutomationScripts.clickUploadFitmentButtonJs()
        )

        scripts.forEachIndexed { idx, script ->
            val trimmed = script.trim()
            assertTrue("Script #$idx should start with IIFE", trimmed.startsWith("(function()"))
            assertTrue("Script #$idx should end with IIFE invocation", trimmed.endsWith("})();"))
            assertFalse("Script #$idx must never use behavior:'instant' (WebView 68-108 TypeError)", trimmed.contains("behavior: 'instant'"))
            assertBalancedJsDelimiters("Script #$idx", trimmed)
        }
    }

    @Test
    fun selectGrowspaceServiceProviderJsHandlesSelectCheckboxMenuSafely() {
        val js = AutomationScripts.selectGrowspaceServiceProviderJs(VahanConstants.PROVIDER_GROWSPACE_CODE)
        assertTrue(js.contains("typeof w.selectValue === 'function'"))
        assertTrue(js.contains("w.uncheckAll"))
        assertTrue(js.contains("w.updateLabel"))
        assertTrue(js.contains("w.inputs"))
        assertTrue(js.contains("w.checkboxes"))
    }

    @Test
    fun gpsBullAutoLoginJsAssertsExactOriginAndEscapesCredentials() {
        val js = AutomationScripts.gpsBullAutoLoginJs("user\"name", "pass'word\\\nend")
        assertTrue(js.contains("window.location.origin !== ${AutomationScripts.q(VahanConstants.GPSBULL_ORIGIN)}"))
        assertTrue(js.contains("WRONG_ORIGIN"))
        assertTrue(js.contains("user\\\"name"))
        assertTrue(js.contains("pass'word\\\\\\nend"))
    }

    @Test
    fun gpsBullRecentCommandJsGuardsAgainstNotOkAndNok() {
        val js = AutomationScripts.gpsBullReadNewRecentCommandStatusJs(
            "860000000000001",
            "123456",
            """{"matchCount":1,"whenKeys":["old|860000000000001|ACTV,123456"]}"""
        )
        assertTrue(js.contains("""/\bOK\b/i"""))
        assertTrue(js.contains("""NOT\s*OK|NOK"""))
        assertTrue(js.contains("foundNew"))
        assertTrue(js.contains("preCount"))
        assertTrue("Must support GPSBull mobile card Ack OK aria & case-insensitive ack tick", js.contains("aria-label=\"Ack OK\"") && js.contains("ackTickRe"))
        assertTrue("Must detect NACK aria-label", js.contains("aria-label=\"NACK\""))
    }

    @Test
    fun gpsBullMobileOtaAndOtpMobileFitScriptsWork() {
        val rafFix = AutomationScripts.installGpsBullBackgroundRafFixJs()
        assertTrue("Must install background rAF fallback for Mantine transitions", rafFix.contains("window.__vltdRafFix") && rafFix.contains("requestAnimationFrame") && rafFix.contains("setTimeout"))

        val fillCmd = AutomationScripts.gpsBullFillImeiAndOpenCommandSetJs("866192079458343")
        assertTrue("Must match GPSBull mobile button[aria-haspopup=dialog]", fillCmd.contains("aria-haspopup=\"dialog\""))
        assertTrue("Must match default (Manual entry) button label", fillCmd.contains("manual entry"))
        assertTrue("Must return LOADING while command sets fetch", fillCmd.contains("LOADING"))
        assertTrue("Must avoid closing already-open combobox on retry", fillCmd.contains("alreadyExpanded"))

        val pickOpt = AutomationScripts.gpsBullClickListboxOptionJs("9", "VLTD Activation", dialogHint = "command set")
        assertTrue("Must support Mantine mobile drawer/dialog sheet", pickOpt.contains("[role=\"dialog\"]"))
        assertTrue(pickOpt.contains("mantine-Drawer-content"))
        assertTrue("Must query Mantine v7 data-combobox-dropdown containers", pickOpt.contains("data-combobox-dropdown"))
        assertTrue("Must scroll scrollable Command set container to option", pickOpt.contains("scrollOptionIntoView"))
        assertTrue("Must incrementally scroll ScrollArea lists when option is below fold", pickOpt.contains("return 'SCROLLED'"))
        assertTrue("Must wait past GPSBull Td() pointerEvents tap-guard", pickOpt.contains("ANIMATING"))
        assertTrue("Must support searchable mobile modal filter fallback", pickOpt.contains("FILTERED"))

        val stateSel = AutomationScripts.gpsBullOpenStateSelectJs("Gujrat", "Gujarat")
        assertTrue(stateSel.contains("aria-haspopup=\"dialog\""))
        assertTrue(stateSel.contains("alreadyExpanded"))

        val remoteState = AutomationScripts.checkGpsBullRemoteStateJs()
        assertTrue("Must detect Remote Access Find a device input & SignalR/Live Console copy", remoteState.contains("IMEI, UID") && remoteState.contains("hasRemotePanel"))

        val remoteConnect = AutomationScripts.gpsBullRemoteFillImeiAndConnectJs("866192079458343")
        assertTrue("Must fill Find a device input and click Connect", remoteConnect.contains("find a device") && remoteConnect.contains("CLICKED_CONNECT") && remoteConnect.contains("ALREADY_CONNECTED"))

        val remoteRead = AutomationScripts.gpsBullRemoteReadStatusJs("866192079458343")
        assertTrue("Must inspect Live Console badge, ← OK lines, and offline probe text", remoteRead.contains("onlineAndOk") && remoteRead.contains("consoleBadge") && remoteRead.contains("appears offline") && remoteRead.contains("device\\s+is\\s+live"))
        assertTrue("Must never trigger isNotAllowed while probing or live", remoteRead.contains("!isProbing && !isConnectedLive"))

        val remoteDisconnect = AutomationScripts.gpsBullRemoteDisconnectJs()
        assertTrue("Must cleanly click Disconnect on /ota/remote", remoteDisconnect.contains("CLICKED_DISCONNECT"))

        assertTrue(AutomationEngine.isGpsBullActvCooldownMessage("Send failed An activation command was sent to this device at 15:28:51. Please wait a few minutes before sending again."))
        assertFalse(AutomationEngine.isGpsBullActvCooldownMessage("Invalid IMEI"))

        val hook = AutomationScripts.installVahanResilienceHookJs()
        assertTrue("Must inject OTP dialog mobile-fit CSS", hook.contains("vltd-mobile-fit"))
        assertTrue(hook.contains("#dialogOtpVerify"))
    }

    @Test
    fun fillTextInputJsRespectsFireBlurAndStripNonAlnum() {
        val stripped = AutomationScripts.fillTextInputJs("reg_no", " gj-01 xx 0001 ", fireBlur = true, stripNonAlnum = true)
        assertTrue(stripped.contains("\"GJ01XX0001\""))
        assertTrue(stripped.contains("if (true)"))

        val unstripped = AutomationScripts.fillTextInputJs("reg_no", " gj-01 ", fireBlur = false, stripNonAlnum = false)
        assertTrue(unstripped.contains("\"GJ-01\""))
        assertTrue(unstripped.contains("if (false)"))
    }

    @Test
    fun receiptAndUploadScriptsIncludeSecurityAndMediaChecks() {
        val listPdf = AutomationScripts.listEmbeddedPdfUrlsJs()
        assertTrue(listPdf.contains("dynamiccontent"))
        assertTrue(listPdf.contains("pfdrid"))

        val findPdf = AutomationScripts.findEmbeddedPdfUrlJs("""["https://vahan.parivahan.gov.in/stale.pdf"]""")
        assertTrue(findPdf.contains("dynamiccontent"))
        assertTrue(findPdf.contains("excluded.indexOf(abs) !== -1"))
        assertTrue(findPdf.contains("stale.pdf"))

        val checkPrintable = AutomationScripts.checkPrintableReceiptPageJs()
        assertTrue("Must exclude error/warning PrimeFaces dialogs from fake receipt PDF capture", checkPrintable.contains("looksErrorText"))
        assertTrue(checkPrintable.contains(".ui-messages-error"))
        assertTrue(checkPrintable.contains(".ui-messages-warn"))

        val fillPrint = AutomationScripts.fillReceiptAndClickPrintJs("GJ01XX0001")
        assertTrue("Must inspect button value for input[type=submit]", fillPrint.contains("btn.value"))
        assertTrue(fillPrint.contains("print receipt"))

        val postOrBlob = AutomationScripts.fetchReceiptPdfViaInPagePostOrBlobJs("", "GJ-01 XX 0001", "tx_99")
        assertTrue(postOrBlob.contains("\"GJ01XX0001\""))
        assertTrue(postOrBlob.contains("\"tx_99\""))
        assertTrue(postOrBlob.contains("0x25") && postOrBlob.contains("0x50") && postOrBlob.contains("0x44") && postOrBlob.contains("0x46"))
        assertTrue("Must check redirect response origin against expectedOrigin", postOrBlob.contains("assertSameExpectedOrigin"))
        assertTrue("Must NOT retry non-transient HTTP 4xx errors", postOrBlob.contains("err.noRetry"))
        assertTrue("Must compare blob origin case-insensitively", postOrBlob.contains("expectedOrigin.toLowerCase()"))
        assertTrue("Must only force action=certprnt for legacy j_idt83 when missing", postOrBlob.contains("!params.has('action')"))

        val triggerChooser = AutomationScripts.triggerUploadFileChooserJs()
        assertTrue("Must directly target live #uploddata1 widget & #uploddata1_input", triggerChooser.contains("uploddata1") && triggerChooser.contains("uploddata1_input"))
        assertTrue("Must skip disabled file inputs", triggerChooser.contains("input[type=\"file\"]:not([disabled])"))

        val chunkAttach = AutomationScripts.uploadChunkAttachJs("VLTD GJ01XX0001.PDF")
        assertTrue("Must normalize uppercase .PDF extension to lowercase .pdf for live allowTypes regex", chunkAttach.contains("\"VLTD GJ01XX0001.pdf\""))
        assertTrue("Must target #uploddata1_input & widget_uploddata1", chunkAttach.contains("uploddata1_input") && chunkAttach.contains("widget_uploddata1"))
        assertTrue("Must skip disabled file inputs in chunk fallback", chunkAttach.contains("input[type=\"file\"]:not([disabled])"))

        val checkQueued = AutomationScripts.checkUploadQueuedStateJs()
        assertTrue("Must inspect PrimeFaces widget_uploddata1.files queue count", checkQueued.contains("widget_uploddata1") && checkQueued.contains("pfFiles"))
        assertTrue("Must read .ui-fileupload-messages errors", checkQueued.contains(".ui-fileupload-messages"))

        val clickUpload = AutomationScripts.clickUploadFitmentButtonJs()
        assertTrue(clickUpload.contains("getElementById('uploddata1')"))
        assertTrue(clickUpload.contains("getElementById('out_pnl')"))
        assertTrue(clickUpload.contains(".ui-fileupload"))
        assertTrue("Must fall back to PF('widget_uploddata1').upload()", clickUpload.contains("widget_uploddata1") && clickUpload.contains("w.upload()"))

        val hideDesktop = AutomationScripts.toggleReceiptPrintCssJs(hideChrome = true)
        assertTrue("Must render container at desktop A4 width (794px)", hideDesktop.contains("width: 794px !important"))
        assertTrue("Must override PrimeFaces mobile responsive stacking with desktop grid columns", hideDesktop.contains(".ui-grid-col-6 { width: 50% !important; }"))
        assertTrue("Must snapshot QR canvas into crisp img so WebView.draw() preserves QR code", hideDesktop.contains("vltd-qr-snapshot") && hideDesktop.contains("toDataURL('image/png')"))
        assertTrue("Must scale complete desktop container strictly inside mobile viewport", hideDesktop.contains("fitScale") && hideDesktop.contains("transform-origin"))
        assertTrue("Must match black print text/border style", hideDesktop.contains("border-color: #000"))
        assertTrue("Must place clean white backdrop behind scaled receipt", hideDesktop.contains("vltd-receipt-print-backdrop"))
        assertTrue("Must hide print/back buttons", hideDesktop.contains("printbutton-display-none"))

        val restoreDesktop = AutomationScripts.toggleReceiptPrintCssJs(hideChrome = false)
        assertTrue("Must restore saved style, scroll position, and canvas on cleanup", restoreDesktop.contains("data-vltd-prev-style") && restoreDesktop.contains("delete window.__vltdPrintFit") && restoreDesktop.contains("delete window.__vltdSavedScroll"))

        val measureBounds = AutomationScripts.measureDesktopReceiptJs()
        assertTrue(measureBounds.contains("getBoundingClientRect"))
        assertTrue(measureBounds.contains(".ui-grid"))
        assertTrue("Must report vpW/vpH and vehicleHint for accurate physical pixel mapping", measureBounds.contains("vpW") && measureBounds.contains("vpH") && measureBounds.contains("vehicleHint"))
    }

    @Test
    fun selectPfOneMenuJsUsesOkReturnCodesNotSelected() {
        val js = AutomationScripts.selectPfOneMenuJs(
            widgetVar = "widget_doc_type",
            selectInputId = "doc_type_input",
            value = "R",
            fallbackLabel = "Fitment Letter"
        )
        assertTrue(js.contains("return 'OK';"))
        assertTrue(js.contains("return 'OK_ALREADY';"))
        assertTrue(js.contains("return 'OK_FORCED';"))
        assertTrue(js.contains("return 'OK_FALLBACK';"))
        assertFalse("selectPfOneMenuJs must never return 'SELECTED' (callers match startsWith('OK'))", js.contains("return 'SELECTED'"))
    }

    @Test
    fun vahanResilienceAndKeepAliveScriptsHandle502WithoutTouchingCaptcha() {
        val hook = AutomationScripts.installVahanResilienceHookJs()
        assertTrue(hook.contains("jsf.ajax.addOnError"))
        assertTrue(hook.contains("ajaxError.vltdResilience"))
        assertTrue(hook.contains("XMLHttpRequest"))
        assertTrue(hook.contains("onVahanAjaxError"))
        assertTrue(hook.contains("isCaptchaImage"))
        assertTrue(hook.contains("PrimeFaces.ajax.Queue"))

        val recover = AutomationScripts.recoverFromVahanAjaxErrorJs()
        assertTrue(recover.contains(".ui-blockui"))
        assertTrue(recover.contains("PrimeFaces.ajax.Queue"))

        val proxyDetect = AutomationScripts.detectProxyErrorPageJs()
        assertTrue(proxyDetect.contains("javax.faces.ViewState"))
        assertTrue(proxyDetect.contains("502"))

        val keepAlive = AutomationScripts.vahanKeepAliveJs()
        assertTrue("Keep-alive must NOT treat 5xx as session expiry", keepAlive.contains("transient_http_"))
        assertTrue(keepAlive.contains("st >= 500"))
        assertTrue(keepAlive.contains("st === 401 || st === 403"))
    }

    @Test
    fun vahanAutoFillLoginJsAssertsOriginGuardsCheckitAndFocusesCaptcha() {
        val js = AutomationScripts.vahanAutoFillLoginJs("demo_user", "P@ss\"123")
        assertTrue(js.contains("https://vahan.parivahan.gov.in"))
        assertTrue(js.contains("welcome.xhtml"))
        assertTrue(js.contains("WRONG_ORIGIN"))
        assertTrue(js.contains("var forceRefill = false;"))
        assertTrue(js.contains("tf_USER_ID"))
        assertTrue(js.contains("tf_PASSWORD"))
        assertTrue(js.contains("checkit"))
        assertTrue(js.contains("__vltdHashedPassValue"))
        assertTrue(js.contains("captchaId:CaptchaID"))
        assertFalse("Must never auto-click Vahan Login button", js.contains("bt_RtoLogin"))

        val forced = AutomationScripts.vahanAutoFillLoginJs("demo_user", "NewP@ss", forceRefill = true)
        assertTrue(forced.contains("var forceRefill = true;"))
    }

    @Test
    fun receiptFetchEnforcesOriginPdfMagicAndTimeoutsAndUploadClearsChunks() {
        val js = AutomationScripts.fetchReceiptPdfViaInPagePostOrBlobJs("", "GJ01XX0001", "tx_42")
        assertTrue(js.contains("UNTRUSTED_POST_ORIGIN"))
        assertTrue(js.contains("UNTRUSTED_BLOB_URL"))
        assertTrue(js.contains("INVALID_DATA_URL"))
        assertTrue(js.contains("data:application\\/pdf"))
        assertTrue(js.contains("0x2D"))
        assertTrue(js.contains("0xEF") && js.contains("0xBB") && js.contains("0xBF"))
        assertTrue(js.contains("AbortController"))

        val clearJs = AutomationScripts.clearUploadChunksJs()
        assertTrue(clearJs.contains("window.__vltdUploadChunks = null"))
    }

    @Test
    fun gpsBullRecentCommandAndLoginAndActivationScrapeHardening() {
        val snapJs = AutomationScripts.gpsBullSnapshotRecentCommandsJs("860000000000001", "123456")
        assertTrue(snapJs.contains("stripVolatileTime"))
        assertTrue(snapJs.contains("loaded: loaded"))

        val readJs = AutomationScripts.gpsBullReadNewRecentCommandStatusJs(
            "860000000000001",
            "123456",
            """{"loaded":true,"matchCount":1,"whenKeys":["old|860000000000001|ACTV,123456"]}"""
        )
        assertTrue(readJs.contains("stripVolatileTime"))
        assertTrue(readJs.contains("isFreshRelativeTime"))
        assertTrue(readJs.contains("NOT\\s*OK|NOK|NACK"))

        val loginJs = AutomationScripts.gpsBullAutoLoginJs("user", "pass")
        assertTrue(loginJs.contains("passInput.form"))
        assertTrue(loginJs.contains("userSelectors"))

        val codeJs = AutomationScripts.gpsBullFillUniqueCodeJs("123456")
        assertTrue(codeJs.contains("function isVis"))

        val scrapeJs = AutomationScripts.scrapeActivationStatusJs()
        assertTrue(scrapeJs.contains("panelVis && checks.length > 0"))

        val finalInputsJs = AutomationScripts.fillFinalActivationInputsJs("Owner Name", "+91 98765 43210")
        assertTrue("Indian +91 prefix should normalize to 10 digits", finalInputsJs.contains("\"9876543210\""))
        assertFalse("Should not embed leading + into mobile input", finalInputsJs.contains("\"+91"))
        assertTrue(finalInputsJs.contains("otpOnlyRe"))

        val proxyJs = AutomationScripts.detectProxyErrorPageJs()
        assertTrue(proxyJs.contains("ERR_NAME_NOT_RESOLVED"))
        assertTrue(proxyJs.contains("ERR_INTERNET_DISCONNECTED"))
        assertTrue(proxyJs.contains("ERR_CONNECTION_REFUSED"))
        assertTrue(proxyJs.contains("ERR_NETWORK_CHANGED"))

        val errorsJs = AutomationScripts.readVahanErrorsJs()
        assertTrue(errorsJs.contains("unsuccessful") && errorsJs.contains("rejected"))
        assertTrue("Must explicitly read live upload message container #lbl_msg1", errorsJs.contains("#lbl_msg1"))
        assertTrue("Must read PrimeFaces fileUpload error messages", errorsJs.contains(".ui-fileupload-messages"))
    }

    @Test
    fun automationEngineJsonHelpersHandleNullsAndMalformedChecksSafely() {
        val obj = JSONObject("""{"str":"ok","nullVal":null}""")
        assertEquals("ok", obj.optNonNullString("str"))
        assertEquals("", obj.optNonNullString("nullVal"))
        assertEquals("", obj.optNonNullString("missing"))

        val arr = JSONArray("""["one", null, "  ", "two"]""")
        assertEquals(listOf("one", "two"), AutomationEngine.jsonArrayToList(arr))

        val malformedActivation = """
            {
              "hasPanel": true,
              "vehicleKey": "GJ01XX0001",
              "vehicleLabel": null,
              "imei": null,
              "checks": [
                "not-an-object",
                null,
                {"name":"E-SIM Details","passed":true,"rawPacket":null,"message":"Primary: 5759512345678, Secondary: 5759598765432","timeOrValidity":"2029-01-01","fullRowText":""},
                {"name":"Activation SMS Response","passed":false,"rawPacket":"","message":"ACTV,654321_9999999999","timeOrValidity":null,"fullRowText":""}
              ]
            }
        """.trimIndent()
        val parsed = AutomationEngine.parseActivationJson(malformedActivation)
        assertNotNull(parsed)
        parsed!!
        assertEquals("GJ01XX0001", parsed.vehicleKey)
        assertEquals("", parsed.vehicleLabel)
        assertEquals("", parsed.imei)
        assertEquals(2, parsed.checks.size)
        assertTrue(parsed.esimPassed)
        assertEquals("2029-01-01", parsed.esimValidity)
        assertEquals("654321", parsed.actvCode)
        assertEquals("ACTV,654321,9999999999", parsed.actvCommand)
        assertEquals("5759512345678", parsed.deviceMobile1)
        assertEquals("5759598765432", parsed.deviceMobile2)
    }

    private fun assertBalancedJsDelimiters(label: String, js: String) {
        var parens = 0
        var braces = 0
        var brackets = 0
        var i = 0
        var inSingle = false
        var inDouble = false
        var inLineComment = false
        var inBlockComment = false
        var inRegex = false
        var inRegexClass = false
        var lastSignificant = '\u0000'

        while (i < js.length) {
            val c = js[i]
            val next = if (i + 1 < js.length) js[i + 1] else '\u0000'

            when {
                inLineComment -> {
                    if (c == '\n') inLineComment = false
                }
                inBlockComment -> {
                    if (c == '*' && next == '/') {
                        inBlockComment = false
                        i++
                    }
                }
                inSingle -> {
                    if (c == '\\') i++ else if (c == '\'') inSingle = false
                }
                inDouble -> {
                    if (c == '\\') i++ else if (c == '"') inDouble = false
                }
                inRegex -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '[') {
                        inRegexClass = true
                    } else if (c == ']') {
                        inRegexClass = false
                    } else if (c == '/' && !inRegexClass) {
                        inRegex = false
                        lastSignificant = ')'
                    }
                }
                else -> {
                    when {
                        c == '/' && next == '/' -> {
                            inLineComment = true
                            i++
                        }
                        c == '/' && next == '*' -> {
                            inBlockComment = true
                            i++
                        }
                        c == '\'' -> {
                            inSingle = true
                            lastSignificant = '\''
                        }
                        c == '"' -> {
                            inDouble = true
                            lastSignificant = '"'
                        }
                        c == '/' && (
                            lastSignificant in "=(,:;!&|?{[+\n\u0000" ||
                                js.substring(0, i).trimEnd().endsWith("return")
                            ) -> {
                            inRegex = true
                        }
                        c == '(' -> {
                            parens++
                            lastSignificant = c
                        }
                        c == ')' -> {
                            parens--
                            assertTrue("$label has negative paren depth", parens >= 0)
                            lastSignificant = c
                        }
                        c == '{' -> {
                            braces++
                            lastSignificant = c
                        }
                        c == '}' -> {
                            braces--
                            assertTrue("$label has negative brace depth", braces >= 0)
                            lastSignificant = c
                        }
                        c == '[' -> {
                            brackets++
                            lastSignificant = c
                        }
                        c == ']' -> {
                            brackets--
                            assertTrue("$label has negative bracket depth", brackets >= 0)
                            lastSignificant = c
                        }
                        !c.isWhitespace() -> {
                            lastSignificant = c
                        }
                    }
                }
            }
            i++
        }

        assertFalse("$label left single-quoted string open", inSingle)
        assertFalse("$label left double-quoted string open", inDouble)
        assertFalse("$label left regex literal open", inRegex)
        assertTrue("$label unbalanced parens: $parens", parens == 0)
        assertTrue("$label unbalanced braces: $braces", braces == 0)
        assertTrue("$label unbalanced brackets: $brackets", brackets == 0)
    }
}
