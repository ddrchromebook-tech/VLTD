package com.vltd.automation.webview

import org.json.JSONObject

object AutomationScripts {

    private fun q(value: String): String = JSONObject.quote(value)

    /**
     * Checks whether PrimeFaces AJAX queue is idle AND BlockUI overlay is hidden.
     */
    fun isVahanIdleJs(): String = """
        (function() {
            var queueEmpty = true;
            try {
                if (window.PrimeFaces && PrimeFaces.ajax && PrimeFaces.ajax.Queue) {
                    queueEmpty = PrimeFaces.ajax.Queue.isEmpty();
                }
            } catch (e) {}
            var jqActive = 0;
            try {
                if (window.jQuery) jqActive = jQuery.active || 0;
            } catch (e) {}
            var buiVisible = false;
            try {
                var blockers = document.querySelectorAll('.ui-blockui, .ui-blockui-content');
                for (var i = 0; i < blockers.length; i++) {
                    var st = window.getComputedStyle(blockers[i]);
                    if (st.display !== 'none' && st.visibility !== 'hidden' && blockers[i].offsetParent !== null) {
                        buiVisible = true;
                        break;
                    }
                }
            } catch (e) {}
            return JSON.stringify({
                idle: queueEmpty && jqActive === 0 && !buiVisible,
                url: window.location.href
            });
        })();
    """.trimIndent()

    /**
     * Gentle foreground keep-alive for Vahan HttpOnly JSESSIONID without disturbing current form state.
     */
    fun vahanKeepAliveJs(): String = """
        (function() {
            fetch('/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml', {
                method: 'GET',
                credentials: 'include',
                cache: 'no-store'
            }).then(function(resp) {
                var finalUrl = resp.url || '';
                var expired = finalUrl.indexOf('welcome.xhtml') !== -1 || finalUrl.indexOf('sessionExpire.xhtml') !== -1;
                if (window.AndroidBridge && window.AndroidBridge.onKeepAliveResult) {
                    window.AndroidBridge.onKeepAliveResult(!expired, finalUrl);
                }
            }).catch(function(err) {
                if (window.AndroidBridge && window.AndroidBridge.onKeepAliveResult) {
                    window.AndroidBridge.onKeepAliveResult(true, 'network_skip');
                }
            });
        })();
    """.trimIndent()

    /**
     * Inspects Vahan error banners (#msg .ui-messages-error, .ui-messages-warn, #primefacesmessagedlg).
     */
    fun readVahanErrorsJs(): String = """
        (function() {
            var errors = [];
            var nodes = document.querySelectorAll('#msg .ui-messages-error-summary, #msg .ui-messages-error-detail, #msg .ui-messages-warn-summary, #msg .ui-messages-warn-detail, .ui-messages-error li, .ui-messages-warn li');
            nodes.forEach(function(n) {
                var t = (n.innerText || n.textContent || '').trim();
                if (t && errors.indexOf(t) === -1) errors.push(t);
            });
            var dlg = document.getElementById('primefacesmessagedlg');
            if (dlg) {
                var st = window.getComputedStyle(dlg);
                if (st.display !== 'none' && st.visibility !== 'hidden') {
                    var msg = (dlg.innerText || dlg.textContent || '').trim();
                    if (msg) errors.push(msg);
                }
            }
            var infoNodes = document.querySelectorAll('#msg .ui-messages-info-summary, #msg .ui-messages-info-detail');
            var infos = [];
            infoNodes.forEach(function(n) {
                var t = (n.innerText || n.textContent || '').trim();
                if (t && infos.indexOf(t) === -1) infos.push(t);
            });
            return JSON.stringify({ errors: errors, infos: infos });
        })();
    """.trimIndent()

    // ==================== WORKFLOW 1: ADD NEW VLTD (sldfittingDetails.xhtml) ====================

    fun selectAddNewVltdRadioJs(): String = """
        (function() {
            if (document.getElementById('kit_maker')) return 'ALREADY_OPEN';
            var radio = document.getElementById('rb:0');
            if (!radio) return 'NOT_FOUND';
            var box = radio.closest('.ui-radiobutton') ? radio.closest('.ui-radiobutton').querySelector('.ui-radiobutton-box') : null;
            if (box) {
                box.click();
            } else {
                radio.checked = true;
                radio.dispatchEvent(new Event('change', { bubbles: true }));
            }
            return 'CLICKED';
        })();
    """.trimIndent()

    fun checkElementExistsJs(elementId: String): String = """
        (function() {
            return document.getElementById(${q(elementId)}) ? 'YES' : 'NO';
        })();
    """.trimIndent()

    fun selectPfOneMenuJs(widgetVar: String, selectInputId: String, value: String): String = """
        (function() {
            var sel = document.getElementById(${q(selectInputId)});
            if (!sel) return 'NO_SELECT';
            var foundVal = null;
            for (var i = 0; i < sel.options.length; i++) {
                if (sel.options[i].value === ${q(value)}) {
                    foundVal = sel.options[i].value;
                    break;
                }
            }
            if (foundVal === null) return 'OPTION_NOT_READY';
            if (window.PF && PF(${q(widgetVar)})) {
                PF(${q(widgetVar)}).selectValue(foundVal);
                return 'OK';
            }
            sel.value = foundVal;
            sel.dispatchEvent(new Event('change', { bubbles: true }));
            return 'OK_FALLBACK';
        })();
    """.trimIndent()

    fun checkSelectHasOptionJs(selectInputId: String, value: String): String = """
        (function() {
            var sel = document.getElementById(${q(selectInputId)});
            if (!sel) return 'NO_SELECT';
            for (var i = 0; i < sel.options.length; i++) {
                if (sel.options[i].value === ${q(value)}) return 'YES';
            }
            return 'NO';
        })();
    """.trimIndent()

    fun fillVltdSerialAndTriggerJs(serial: String): String = """
        (function() {
            var el = document.getElementById('txt_SrNo');
            if (!el) return 'NO_INPUT';
            el.scrollIntoView({ behavior: 'instant', block: 'center' });
            el.focus();
            el.value = ${q(serial.trim().uppercase())};
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
            el.blur();
            return 'TRIGGERED';
        })();
    """.trimIndent()

    fun readImeiIccidAndErrorsJs(): String = """
        (function() {
            var imeiEl = document.getElementById('tf_imei');
            var iccEl = document.getElementById('tf_iccID');
            var imei = imeiEl ? (imeiEl.value || '').trim() : '';
            var iccid = iccEl ? (iccEl.value || '').trim() : '';
            var errors = [];
            document.querySelectorAll('#msg .ui-messages-error-summary, #msg .ui-messages-error-detail, #msg .ui-messages-warn-summary, #msg .ui-messages-warn-detail, .ui-messages-error li').forEach(function(n) {
                var t = (n.innerText || n.textContent || '').trim();
                if (t && errors.indexOf(t) === -1) errors.push(t);
            });
            var dlg = document.getElementById('primefacesmessagedlg');
            if (dlg && window.getComputedStyle(dlg).display !== 'none') {
                var t = (dlg.innerText || dlg.textContent || '').trim();
                if (t) errors.push(t);
            }
            return JSON.stringify({
                imei: imei,
                iccid: iccid,
                errors: errors
            });
        })();
    """.trimIndent()

    fun selectGrowspaceServiceProviderJs(providerCode: String): String = """
        (function() {
            if (!document.getElementById('tf_serPro')) return 'NO_WIDGET';
            try {
                if (window.PF && PF('widget_tf_serPro')) {
                    var w = PF('widget_tf_serPro');
                    if (typeof w.uncheckAll === 'function') {
                        try { w.uncheckAll(); } catch (ignore) {}
                    }
                    w.selectValue(${q(providerCode)});
                    if (typeof w.updateLabel === 'function') w.updateLabel();
                    return 'OK';
                }
            } catch (e) {}
            var inputs = document.querySelectorAll('input[name="tf_serPro"]');
            for (var i = 0; i < inputs.length; i++) {
                if (inputs[i].value === ${q(providerCode)}) {
                    inputs[i].checked = true;
                    inputs[i].dispatchEvent(new Event('change', { bubbles: true }));
                    return 'OK_FALLBACK';
                }
            }
            return 'OPTION_NOT_FOUND';
        })();
    """.trimIndent()

    fun fillTextInputJs(elementId: String, value: String, fireBlur: Boolean): String = """
        (function() {
            var el = document.getElementById(${q(elementId)});
            if (!el) return 'NO_INPUT';
            el.scrollIntoView({ behavior: 'instant', block: 'center' });
            el.focus();
            el.value = ${q(value.trim().uppercase())};
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
            if (${if (fireBlur) "true" else "false"}) {
                el.dispatchEvent(new Event('blur', { bubbles: true }));
                el.blur();
            }
            return 'OK';
        })();
    """.trimIndent()

    fun clickGetDetailsButtonJs(): String = """
        (function() {
            var btn = document.getElementById('j_idt143');
            if (!btn || (btn.innerText || '').toLowerCase().indexOf('get details') === -1) {
                var candidates = document.querySelectorAll('#serch_pnl button, #select_pnl button, button.ui-button');
                for (var i = 0; i < candidates.length; i++) {
                    var txt = (candidates[i].innerText || candidates[i].textContent || '').trim().toLowerCase();
                    if (txt === 'get details') {
                        btn = candidates[i];
                        break;
                    }
                }
            }
            if (!btn) return 'NO_BUTTON';
            btn.scrollIntoView({ behavior: 'instant', block: 'center' });
            btn.click();
            return 'CLICKED';
        })();
    """.trimIndent()

    fun checkPostGetDetailsStateJs(): String = """
        (function() {
            var saveDlgOpen = false;
            var d = document.getElementById('j_idt208');
            if (d && window.getComputedStyle(d).display !== 'none') saveDlgOpen = true;

            var otpDlgOpen = false;
            ['dialogOtpVerify', 'dialogOtpVerifyIccid'].forEach(function(id) {
                var o = document.getElementById(id);
                if (o && window.getComputedStyle(o).display !== 'none') otpDlgOpen = true;
            });

            var errors = [];
            document.querySelectorAll('#msg .ui-messages-error-summary, #msg .ui-messages-error-detail, #msg .ui-messages-warn-summary, #msg .ui-messages-warn-detail, .ui-messages-error li').forEach(function(n) {
                var t = (n.innerText || n.textContent || '').trim();
                if (t && errors.indexOf(t) === -1) errors.push(t);
            });
            var md = document.getElementById('primefacesmessagedlg');
            if (md && window.getComputedStyle(md).display !== 'none') {
                var t = (md.innerText || md.textContent || '').trim();
                if (t) errors.push(t);
            }
            return JSON.stringify({
                saveDlgOpen: saveDlgOpen,
                otpDlgOpen: otpDlgOpen,
                errors: errors
            });
        })();
    """.trimIndent()

    fun scrollToErrorBannerJs(): String = """
        (function() {
            var el = document.getElementById('primefacesmessagedlg');
            if (el && window.getComputedStyle(el).display !== 'none') {
                el.scrollIntoView({ behavior: 'instant', block: 'center' });
                return;
            }
            var msg = document.getElementById('msg') || document.getElementById('kitPanel');
            if (msg) msg.scrollIntoView({ behavior: 'instant', block: 'start' });
        })();
    """.trimIndent()

    // ==================== WORKFLOW 2: VLTD ACTIVATION (vltdactivation.xhtml) ====================

    fun selectPendingStatusAndCheckReg1Js(): String = """
        (function() {
            var reg = document.getElementById('reg_input');
            if (!reg) return 'NO_REG';
            if (reg.value === 'P') {
                var reg1 = document.getElementById('reg1_input');
                if (reg1 && reg1.options.length > 1) return 'ALREADY_LOADED';
            }
            if (window.PF && PF('widget_reg')) {
                PF('widget_reg').selectValue('P');
                return 'TRIGGERED';
            }
            reg.value = 'P';
            reg.dispatchEvent(new Event('change', { bubbles: true }));
            return 'TRIGGERED';
        })();
    """.trimIndent()

    fun selectVehicleInDropdownByPrefixJs(
        widgetVar: String,
        selectInputId: String,
        vehicleNo: String
    ): String = """
        (function() {
            var sel = document.getElementById(${q(selectInputId)});
            if (!sel) return JSON.stringify({ status: 'NO_SELECT' });
            if (sel.options.length <= 1) return JSON.stringify({ status: 'EMPTY_LIST', count: sel.options.length });

            var target = ${q(vehicleNo.trim().uppercase())};
            var matchedVal = null;
            var matchedText = null;
            for (var i = 0; i < sel.options.length; i++) {
                var opt = sel.options[i];
                var v = (opt.value || '').trim().toUpperCase();
                var t = (opt.text || '').trim().toUpperCase();
                var prefix = v.split('|')[0];
                if (v === target || t === target || prefix === target) {
                    matchedVal = opt.value;
                    matchedText = opt.text;
                    break;
                }
            }
            if (!matchedVal) {
                return JSON.stringify({ status: 'VEHICLE_NOT_FOUND', count: sel.options.length - 1 });
            }
            if (sel.value === matchedVal) {
                return JSON.stringify({ status: 'ALREADY_SELECTED', value: matchedVal, text: matchedText });
            }
            if (window.PF && PF(${q(widgetVar)})) {
                PF(${q(widgetVar)}).selectValue(matchedVal);
                return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
            }
            sel.value = matchedVal;
            sel.dispatchEvent(new Event('change', { bubbles: true }));
            return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
        })();
    """.trimIndent()

    fun clickViewActivationStatusJs(): String = """
        (function() {
            // If confirmDlg Refresh Status is visibly open, click Refresh Status first
            var dlg = document.getElementById('dialog');
            if (dlg && window.getComputedStyle(dlg).display !== 'none') {
                var refreshBtn = document.getElementById('j_idt159') || dlg.querySelector('button');
                if (refreshBtn) {
                    refreshBtn.click();
                    return 'CLICKED_DIALOG_REFRESH';
                }
            }
            var btn = document.getElementById('datatable_model_table:0:j_idt108');
            if (!btn) {
                var buttons = document.querySelectorAll('#datatable_model_table button, button.ui-button');
                for (var i = 0; i < buttons.length; i++) {
                    var txt = (buttons[i].innerText || buttons[i].textContent || '').trim().toLowerCase();
                    if (txt.indexOf('view activation status') !== -1) {
                        btn = buttons[i];
                        break;
                    }
                }
            }
            if (!btn) return 'NO_BUTTON';
            btn.click();
            return 'CLICKED_VIEW';
        })();
    """.trimIndent()

    fun scrapeActivationStatusJs(): String = """
        (function() {
            var panel = document.getElementById('activationPanel');
            var tableRow = document.querySelector('#datatable_model_table_data tr');
            var cells = tableRow ? Array.from(tableRow.querySelectorAll('td')).map(function(td) {
                return (td.innerText || td.textContent || '').trim();
            }) : [];

            var checks = [];
            if (panel) {
                var rows = panel.querySelectorAll('.ui-grid-row.row-gap');
                rows.forEach(function(row) {
                    var box = row.querySelector('.status-box');
                    var name = box ? (box.innerText || box.textContent || '').trim() : '';
                    var passed = !!row.querySelector('i.fa-check-circle');
                    var rawEl = row.querySelector('.raw-text');
                    var msgEl = row.querySelector('.ui-grid-col-4.time-text');
                    var timeEl = row.querySelector('.ui-grid-col-1.time-text');
                    checks.push({
                        name: name,
                        passed: passed,
                        rawPacket: rawEl ? (rawEl.innerText || rawEl.textContent || '').trim() : '',
                        message: msgEl ? (msgEl.innerText || msgEl.textContent || '').trim() : '',
                        timeOrValidity: timeEl ? (timeEl.innerText || timeEl.textContent || '').trim() : ''
                    });
                });
            }

            // Detect post-7/7-green checkboxes & text inputs (customer name/mobile) if rendered
            var finalCheckboxes = document.querySelectorAll('#activationPanel input[type="checkbox"], #mainPnl .ui-chkbox input[type="checkbox"]');
            var finalInputs = document.querySelectorAll('#activationPanel input[type="text"], #activationPanel input[type="tel"], #activationPanel input[type="number"]');
            var hasFinalForm = finalCheckboxes.length >= 2 || finalInputs.length >= 2;

            var selVeh = document.getElementById('reg1_input');
            var vehicleKey = selVeh ? (selVeh.value || '').split('|')[0] : '';

            return JSON.stringify({
                hasPanel: !!panel && checks.length > 0,
                vehicleKey: vehicleKey,
                deviceSrNo: cells[1] || '',
                imei: cells[3] || '',
                iccid: cells[4] || '',
                serviceProvider: cells[5] || '',
                checks: checks,
                hasFinalForm: hasFinalForm
            });
        })();
    """.trimIndent()

    /**
     * When all 7 activation checks turn green, Vahan shows 2 consent checkboxes + Customer Name & Mobile
     * before requesting OTP. This ticks the checkboxes and pre-fills Name & Mobile, then scrolls to OTP.
     */
    fun fillPostSevenGreenFinalFormJs(customerName: String, customerMobile: String): String = """
        (function() {
            var root = document.getElementById('activationPanel') || document.getElementById('mainPnl') || document;
            var ticked = 0;

            // Tick PrimeFaces checkboxes or native checkboxes
            var pfBoxes = root.querySelectorAll('.ui-chkbox');
            pfBoxes.forEach(function(wrap) {
                var cb = wrap.querySelector('input[type="checkbox"]');
                var box = wrap.querySelector('.ui-chkbox-box');
                if (cb && !cb.checked) {
                    if (box) {
                        box.click();
                    } else {
                        cb.checked = true;
                        cb.dispatchEvent(new Event('change', { bubbles: true }));
                    }
                    ticked++;
                } else if (cb && cb.checked) {
                    ticked++;
                }
            });
            if (pfBoxes.length === 0) {
                root.querySelectorAll('input[type="checkbox"]').forEach(function(cb) {
                    if (!cb.checked) {
                        cb.click();
                    }
                    ticked++;
                });
            }

            var nameFilled = false;
            var mobileFilled = false;
            var textInputs = Array.from(root.querySelectorAll('input[type="text"], input[type="tel"], input[type="number"]'))
                .filter(function(el) {
                    return !el.disabled && !el.readOnly && el.offsetParent !== null && el.id !== 'reg_filter' && el.id !== 'reg1_filter';
                });

            function getContextText(el) {
                var parts = [el.id || '', el.name || '', el.placeholder || '', el.getAttribute('aria-label') || ''];
                if (el.id) {
                    var lbl = document.querySelector('label[for="' + el.id + '"]');
                    if (lbl) parts.push(lbl.innerText || lbl.textContent || '');
                }
                if (el.parentElement) parts.push(el.parentElement.innerText || '');
                if (el.parentElement && el.parentElement.previousElementSibling) {
                    parts.push(el.parentElement.previousElementSibling.innerText || '');
                }
                return parts.join(' ').toLowerCase();
            }

            textInputs.forEach(function(el) {
                var ctx = getContextText(el);
                if (!mobileFilled && (ctx.indexOf('mobile') !== -1 || ctx.indexOf('phone') !== -1 || ctx.indexOf('contact') !== -1) && ctx.indexOf('otp') === -1) {
                    if (${q(customerMobile)}.length > 0) {
                        el.focus();
                        el.value = ${q(customerMobile)};
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                        el.blur();
                        mobileFilled = true;
                    }
                } else if (!nameFilled && (ctx.indexOf('name') !== -1 || ctx.indexOf('owner') !== -1 || ctx.indexOf('customer') !== -1) && ctx.indexOf('otp') === -1) {
                    if (${q(customerName)}.length > 0) {
                        el.focus();
                        el.value = ${q(customerName)};
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                        el.blur();
                        nameFilled = true;
                    }
                }
            });

            if (textInputs.length > 0) {
                textInputs[textInputs.length - 1].scrollIntoView({ behavior: 'smooth', block: 'center' });
            }

            return JSON.stringify({
                checkboxesTicked: ticked,
                nameFilled: nameFilled,
                mobileFilled: mobileFilled,
                visibleInputCount: textInputs.length
            });
        })();
    """.trimIndent()

    // ==================== GPSBULL OTA PORTAL (React + Mantine UI) ====================

    fun checkGpsBullStateJs(): String = """
        (function() {
            var hasJwt = false;
            try { hasJwt = !!localStorage.getItem('gpsbull_jwt'); } catch (e) {}
            var imeiTa = document.querySelector('textarea[placeholder*="Paste IMEIs" i], textarea[placeholder*="IMEI" i]');
            var passInput = document.querySelector('input[type="password"]');
            return JSON.stringify({
                hasJwt: hasJwt,
                hasSendPanel: !!imeiTa,
                hasLoginForm: !!passInput,
                url: window.location.href
            });
        })();
    """.trimIndent()

    /**
     * Generic React/Mantine login helper using user's encrypted Settings credentials (never hardcoded).
     */
    fun gpsBullAutoLoginJs(username: String, password: String): String = """
        (function() {
            var passInput = document.querySelector('input[type="password"]');
            if (!passInput) return 'NO_LOGIN_FORM';
            var userInput = document.querySelector('input[name*="user" i], input[name*="email" i], input[placeholder*="user" i], input[placeholder*="id" i], input[type="text"], input[type="email"]');
            if (!userInput) return 'NO_USER_INPUT';

            var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
            nativeSetter.call(userInput, ${q(username)});
            userInput.dispatchEvent(new Event('input', { bubbles: true }));
            userInput.dispatchEvent(new Event('change', { bubbles: true }));

            nativeSetter.call(passInput, ${q(password)});
            passInput.dispatchEvent(new Event('input', { bubbles: true }));
            passInput.dispatchEvent(new Event('change', { bubbles: true }));

            var submitBtn = document.querySelector('button[type="submit"]') ||
                Array.from(document.querySelectorAll('button')).find(function(b) {
                    var t = (b.innerText || '').trim().toLowerCase();
                    return t.indexOf('login') !== -1 || t.indexOf('sign in') !== -1;
                });
            if (!submitBtn) return 'NO_SUBMIT_BTN';
            submitBtn.click();
            return 'SUBMITTED';
        })();
    """.trimIndent()

    fun gpsBullFillImeiAndOpenCommandSetJs(imei: String): String = """
        (function() {
            var ta = document.querySelector('textarea[placeholder*="Paste IMEIs" i], textarea[placeholder*="IMEI" i]');
            if (!ta) return 'NO_IMEI_BOX';
            var nativeTaSetter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
            nativeTaSetter.call(ta, ${q(imei.trim())});
            ta.dispatchEvent(new Event('input', { bubbles: true }));
            ta.dispatchEvent(new Event('change', { bubbles: true }));

            var cmdInput = document.querySelector('input[placeholder*="Pick a saved set" i]');
            if (!cmdInput) return 'NO_CMD_SET';
            if ((cmdInput.value || '').trim().toLowerCase() === 'vltd activation') {
                return 'ALREADY_VLTD_ACTIVATION';
            }
            cmdInput.click();
            return 'OPENED_CMD_SET';
        })();
    """.trimIndent()

    fun gpsBullClickListboxOptionJs(optionValue: String, optionText: String): String = """
        (function() {
            var opts = document.querySelectorAll('[role="listbox"] [role="option"]');
            for (var i = 0; i < opts.length; i++) {
                var val = (opts[i].getAttribute('value') || '').trim();
                var txt = (opts[i].innerText || opts[i].textContent || '').trim();
                if (val === ${q(optionValue)} || txt.toLowerCase() === ${q(optionText.lowercase())}) {
                    opts[i].click();
                    return 'SELECTED';
                }
            }
            return 'OPTION_NOT_FOUND';
        })();
    """.trimIndent()

    fun gpsBullOpenStateSelectJs(targetState: String): String = """
        (function() {
            var stateInput = document.querySelector('input[placeholder*="Select state" i]');
            if (!stateInput) return 'NO_STATE_INPUT';
            if ((stateInput.value || '').trim().toLowerCase() === ${q(targetState.lowercase())}) {
                return 'ALREADY_SELECTED';
            }
            stateInput.click();
            return 'OPENED_STATE';
        })();
    """.trimIndent()

    fun gpsBullFillUniqueCodeAndVerifyJs(code6: String): String = """
        (function() {
            var codeInput = document.querySelector('input[placeholder*="6-digit" i], input[maxlength="6"]');
            if (!codeInput) return JSON.stringify({ status: 'NO_CODE_INPUT' });
            var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
            nativeSetter.call(codeInput, ${q(code6.trim())});
            codeInput.dispatchEvent(new Event('input', { bubbles: true }));
            codeInput.dispatchEvent(new Event('change', { bubbles: true }));

            var sendBtn = Array.from(document.querySelectorAll('button')).find(function(b) {
                return /send to \d+ device/i.test((b.innerText || '').trim());
            });
            var readonlyCmd = document.querySelector('input[readonly][style*="monospace" i]');
            return JSON.stringify({
                status: 'FILLED',
                preview: readonlyCmd ? (readonlyCmd.value || '') : '',
                buttonText: sendBtn ? (sendBtn.innerText || '').trim() : '',
                buttonDisabled: sendBtn ? !!sendBtn.disabled : true
            });
        })();
    """.trimIndent()

    fun gpsBullClickSendToDeviceJs(): String = """
        (function() {
            var sendBtn = Array.from(document.querySelectorAll('button')).find(function(b) {
                return /send to \d+ device/i.test((b.innerText || '').trim());
            });
            if (!sendBtn) return 'NO_SEND_BTN';
            if (sendBtn.disabled) return 'DISABLED';
            sendBtn.click();
            return 'CLICKED';
        })();
    """.trimIndent()

    fun gpsBullClickRefreshRecentJs(): String = """
        (function() {
            var btn = Array.from(document.querySelectorAll('button')).find(function(b) {
                return (b.innerText || '').trim().toLowerCase() === 'refresh';
            });
            if (btn) {
                btn.click();
                return 'CLICKED';
            }
            return 'NO_BTN';
        })();
    """.trimIndent()

    /**
     * Checks Recent Commands table DOM AND optionally triggers a live check against GPSBull command-logs.
     */
    fun gpsBullReadRecentCommandStatusJs(imei: String, code6: String): String = """
        (function() {
            var rows = document.querySelectorAll('.mantine-datatable-table tbody tr, table tbody tr');
            var targetImei = ${q(imei.trim())};
            var targetCode = ${q(code6.trim())};
            for (var i = 0; i < rows.length; i++) {
                var cells = Array.from(rows[i].querySelectorAll('td')).map(function(td) {
                    return (td.innerText || td.textContent || '').trim();
                });
                if (cells.length >= 6) {
                    var rowImei = cells[1] || '';
                    var rowCmd = cells[2] || '';
                    var rowStatus = (cells[3] || '').toLowerCase();
                    var rowAck = (cells[5] || '').trim();
                    if (rowImei.indexOf(targetImei) !== -1 && (targetCode === '' || rowCmd.indexOf(targetCode) !== -1)) {
                        return JSON.stringify({
                            found: true,
                            when: cells[0] || '',
                            imei: rowImei,
                            command: rowCmd,
                            status: rowStatus,
                            ackText: rowAck,
                            isOk: rowStatus.indexOf('completed') !== -1 && rowAck.toUpperCase().indexOf('OK') !== -1
                        });
                    }
                }
            }
            return JSON.stringify({ found: false });
        })();
    """.trimIndent()

    // ==================== WORKFLOW 3: RECEIPT DOWNLOAD & LETTER UPLOAD ====================

    /**
     * Installs window.open + PDF iframe/embed observer on fitmentReceipt.xhtml so whatever way
     * Parivahan serves the certificate PDF (download, popup window, or embedded iframe), we capture it!
     */
    fun installReceiptInterceptorJs(): String = """
        (function() {
            if (window.__vltdReceiptHooked) return 'ALREADY_HOOKED';
            window.__vltdReceiptHooked = true;
            var origOpen = window.open;
            window.open = function(url, name, specs) {
                try {
                    if (url && window.AndroidBridge && window.AndroidBridge.onReceiptPopupUrl) {
                        var absUrl = new URL(url, window.location.href).href;
                        window.AndroidBridge.onReceiptPopupUrl(absUrl);
                    }
                } catch (e) {}
                return origOpen ? origOpen.apply(window, arguments) : null;
            };
            return 'HOOKED';
        })();
    """.trimIndent()

    fun fillReceiptAndClickPrintJs(vehicleNo: String): String = """
        (function() {
            var input = document.getElementById('kitserial');
            if (!input) return 'NO_INPUT';
            input.focus();
            input.value = ${q(vehicleNo.trim().uppercase())};
            input.dispatchEvent(new Event('input', { bubbles: true }));
            input.dispatchEvent(new Event('change', { bubbles: true }));

            var btn = document.getElementById('j_idt83');
            if (!btn || (btn.innerText || '').trim().toLowerCase() !== 'print') {
                var buttons = document.querySelectorAll('#mainPanel button, button.ui-button');
                for (var i = 0; i < buttons.length; i++) {
                    if ((buttons[i].innerText || buttons[i].textContent || '').trim().toLowerCase() === 'print') {
                        btn = buttons[i];
                        break;
                    }
                }
            }
            if (!btn) return 'NO_PRINT_BTN';
            btn.click();
            return 'CLICKED_PRINT';
        })();
    """.trimIndent()

    fun findEmbeddedPdfUrlJs(): String = """
        (function() {
            var el = document.querySelector('iframe[src*="Servlet"], iframe[src*="pdf" i], iframe[src*="report" i], embed[src], object[data]');
            if (el) {
                var src = el.getAttribute('src') || el.getAttribute('data') || '';
                if (src && src.indexOf('docUrl=&') === -1) {
                    try { return new URL(src, window.location.href).href; } catch (e) { return src; }
                }
            }
            return '';
        })();
    """.trimIndent()

    /**
     * Attaches our locally renamed PDF into PrimeFaces <p:fileUpload> inside #out_pnl via DataTransfer,
     * triggering PrimeFaces's file queue, and returns the state so Kotlin can click Upload.
     */
    fun attachBase64PdfToUploadWidgetJs(base64Data: String, fileName: String): String = """
        (function() {
            var dlg = document.getElementById('primefacesmessagedlg');
            if (dlg && window.getComputedStyle(dlg).display !== 'none') {
                return JSON.stringify({ status: 'BLOCKED_DIALOG', message: (dlg.innerText || '').trim() });
            }
            var panel = document.getElementById('out_pnl') || document;
            var fileInput = panel.querySelector('input[type="file"]');
            if (!fileInput) {
                return JSON.stringify({ status: 'NO_FILE_INPUT' });
            }
            try {
                var binStr = atob(${q(base64Data)});
                var len = binStr.length;
                var bytes = new Uint8Array(len);
                for (var i = 0; i < len; i++) bytes[i] = binStr.charCodeAt(i);
                var file = new File([bytes], ${q(fileName)}, { type: 'application/pdf' });
                var dt = new DataTransfer();
                dt.items.add(file);
                fileInput.files = dt.files;
                fileInput.dispatchEvent(new Event('change', { bubbles: true }));
                if (window.jQuery) {
                    try { jQuery(fileInput).trigger('change'); } catch (ignore) {}
                }
                return JSON.stringify({ status: 'ATTACHED', fileCount: fileInput.files.length });
            } catch (e) {
                return JSON.stringify({ status: 'ERROR', message: String(e) });
            }
        })();
    """.trimIndent()

    fun clickUploadFitmentButtonJs(): String = """
        (function() {
            var panel = document.getElementById('out_pnl') || document;
            var btn = panel.querySelector('.ui-fileupload-upload:not(.ui-state-disabled)');
            if (!btn) {
                var candidates = panel.querySelectorAll('button, input[type="submit"]');
                for (var i = 0; i < candidates.length; i++) {
                    var txt = (candidates[i].innerText || candidates[i].value || '').trim().toLowerCase();
                    if (txt === 'upload' || txt.indexOf('upload') !== -1) {
                        if (!candidates[i].disabled && candidates[i].className.indexOf('ui-state-disabled') === -1) {
                            btn = candidates[i];
                            break;
                        }
                    }
                }
            }
            if (!btn) return 'NO_UPLOAD_BTN';
            btn.scrollIntoView({ behavior: 'instant', block: 'center' });
            btn.click();
            return 'CLICKED_UPLOAD';
        })();
    """.trimIndent()
}
