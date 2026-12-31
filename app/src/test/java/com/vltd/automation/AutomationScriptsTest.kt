package com.vltd.automation

import com.vltd.automation.data.VahanConstants
import com.vltd.automation.webview.AutomationScripts
import org.junit.Assert.assertFalse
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
            AutomationScripts.fillFinalActivationInputsJs("Test Owner", "9999999999"),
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
            AutomationScripts.installReceiptInterceptorJs(),
            AutomationScripts.checkPrintableReceiptPageJs(),
            AutomationScripts.toggleReceiptPrintCssJs(hideChrome = true),
            AutomationScripts.toggleReceiptPrintCssJs(hideChrome = false),
            AutomationScripts.fillReceiptAndClickPrintJs("GJ01XX0001"),
            AutomationScripts.findEmbeddedPdfUrlJs(),
            AutomationScripts.fetchReceiptPdfViaInPagePostOrBlobJs("", "GJ01XX0001", "tx_1"),
            AutomationScripts.triggerUploadFileChooserJs(),
            AutomationScripts.uploadChunkInitJs(),
            AutomationScripts.uploadChunkAppendJs("JVBERi0xLjQK"),
            AutomationScripts.uploadChunkAttachJs("Fitment_Receipt_GJ01XX0001.pdf"),
            AutomationScripts.attachBase64PdfToUploadWidgetJs("JVBERi0xLjQK", "Fitment_Receipt_GJ01XX0001.pdf"),
            AutomationScripts.checkUploadQueuedStateJs(),
            AutomationScripts.clickUploadFitmentButtonJs()
        )

        scripts.forEachIndexed { idx, script ->
            val trimmed = script.trim()
            assertTrue("Script #$idx should start with IIFE", trimmed.startsWith("(function()"))
            assertTrue("Script #$idx should end with IIFE invocation", trimmed.endsWith("})();"))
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

        val pickOpt = AutomationScripts.gpsBullClickListboxOptionJs("9", "VLTD Activation", dialogHint = "command set")
        assertTrue("Must support Mantine mobile drawer/dialog sheet", pickOpt.contains("[role=\"dialog\"]"))
        assertTrue(pickOpt.contains("mantine-Drawer-content"))
        assertTrue("Must scroll scrollable Command set container to option", pickOpt.contains("scrollOptionIntoView"))
        assertTrue("Must wait past GPSBull Td() pointerEvents tap-guard", pickOpt.contains("ANIMATING"))
        assertTrue("Must support searchable mobile modal filter fallback", pickOpt.contains("FILTERED"))

        val stateSel = AutomationScripts.gpsBullOpenStateSelectJs("Gujrat", "Gujarat")
        assertTrue(stateSel.contains("aria-haspopup=\"dialog\""))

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
        val findPdf = AutomationScripts.findEmbeddedPdfUrlJs()
        assertTrue(findPdf.contains("dynamiccontent"))

        val postOrBlob = AutomationScripts.fetchReceiptPdfViaInPagePostOrBlobJs("", "GJ-01 XX 0001", "tx_99")
        assertTrue(postOrBlob.contains("\"GJ01XX0001\""))
        assertTrue(postOrBlob.contains("\"tx_99\""))
        assertTrue(postOrBlob.contains("0x25") && postOrBlob.contains("0x50") && postOrBlob.contains("0x44") && postOrBlob.contains("0x46"))

        val clickUpload = AutomationScripts.clickUploadFitmentButtonJs()
        assertTrue(clickUpload.contains("getElementById('out_pnl')"))
        assertTrue(clickUpload.contains(".ui-fileupload"))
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
        assertTrue(js.contains("WRONG_ORIGIN"))
        assertTrue(js.contains("tf_USER_ID"))
        assertTrue(js.contains("tf_PASSWORD"))
        assertTrue(js.contains("checkit"))
        assertTrue(js.contains("__vltdHashedPassValue"))
        assertTrue(js.contains("captchaId:CaptchaID"))
        assertFalse("Must never auto-click Vahan Login button", js.contains("bt_RtoLogin"))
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
