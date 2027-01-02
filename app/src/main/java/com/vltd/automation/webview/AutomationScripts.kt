package com.vltd.automation.webview

import com.vltd.automation.data.VahanConstants
import org.json.JSONObject
import java.util.Locale

object AutomationScripts {

    /**
     * JSON-quotes a string safely for injection into JS literals, including U+2028/U+2029
     * line separators that cause SyntaxError on older Android 7-8 WebViews (API 24-27).
     */
    internal fun q(value: String): String =
        JSONObject.quote(value)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    /**
     * Auto-fills Vahan VLTD Portal login credentials (#tf_USER_ID & #tf_PASSWORD) on welcome.xhtml
     * strictly on https://vahan.parivahan.gov.in, runs Parivahan's checkit() SHA-256 salt hash ONCE
     * with double-hash protection, and focuses #captchaId:CaptchaID so the user only enters CAPTCHA.
     * Never touches CAPTCHA or auto-clicks Login.
     */
    fun vahanAutoFillLoginJs(
        username: String,
        password: String,
        forceRefill: Boolean = false
    ): String = """
        (function() {
            if (window.location.origin !== ${q(VahanConstants.VAHAN_ORIGIN)} ||
                (window.location.pathname || '').toLowerCase().indexOf('welcome.xhtml') === -1) {
                return 'WRONG_ORIGIN';
            }
            var userEl = document.getElementById('tf_USER_ID');
            var passEl = document.getElementById('tf_PASSWORD');
            if (!userEl || !passEl) return 'NO_LOGIN_FORM';

            function safeScroll(el) {
                if (!el || typeof el.scrollIntoView !== 'function') return;
                try {
                    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                } catch (e1) {
                    try { el.scrollIntoView(false); } catch (e2) {}
                }
            }

            var saltEl = document.getElementById('txtNumber');
            var salt = saltEl ? String(saltEl.value || '') : '';
            var hex64 = /^[0-9a-f]{64}$/i;
            var forceRefill = ${if (forceRefill) "true" else "false"};

            if (!forceRefill &&
                userEl.value === ${q(username.trim())} &&
                hex64.test(passEl.value || '') &&
                window.__vltdLoginFilledForSalt === salt &&
                window.__vltdHashedPassValue === passEl.value) {
                var cap0 = document.getElementById('captchaId:CaptchaID');
                if (cap0) {
                    safeScroll(cap0);
                    cap0.focus();
                }
                return 'ALREADY_FILLED';
            }

            // Wrap checkit() idempotently so blurring an already-hashed password never double-hashes it
            if (typeof window.checkit === 'function' && !window.checkit.__vltdGuarded) {
                var origCheckit = window.checkit;
                var guardedCheckit = function() {
                    var pe = document.getElementById('tf_PASSWORD');
                    if (pe && window.__vltdHashedPassValue && pe.value === window.__vltdHashedPassValue) {
                        return true;
                    }
                    return origCheckit.apply(this, arguments);
                };
                guardedCheckit.__vltdGuarded = true;
                window.checkit = guardedCheckit;
            }

            userEl.classList.remove('ui-watermark');
            userEl.focus();
            userEl.value = ${q(username.trim())};
            userEl.dispatchEvent(new Event('input', { bubbles: true }));
            userEl.dispatchEvent(new Event('change', { bubbles: true }));

            passEl.classList.remove('ui-watermark');
            passEl.focus();
            passEl.value = ${q(password)};
            passEl.dispatchEvent(new Event('input', { bubbles: true }));
            passEl.dispatchEvent(new Event('change', { bubbles: true }));

            window.__vltdHashedPassValue = '';
            window.__vltdLoginFilledForSalt = '';
            try {
                if (typeof window.checkit === 'function') {
                    window.checkit();
                    if (hex64.test(passEl.value || '')) {
                        window.__vltdHashedPassValue = passEl.value;
                        window.__vltdLoginFilledForSalt = salt;
                    }
                }
            } catch (ignore) {}

            var cap = document.getElementById('captchaId:CaptchaID');
            if (cap) {
                safeScroll(cap);
                cap.focus();
            }
            return 'FILLED';
        })();
    """.trimIndent()

    // ==================== VAHAN IDLE, KEEP-ALIVE & ERROR INSPECTION ====================

    /**
     * Checks whether DOM readyState is complete, PrimeFaces AJAX queue & jQuery.active are idle,
     * AND no BlockUI / AjaxStatus overlay is visible (supports position: fixed overlays via rect).
     */
    fun isVahanIdleJs(): String = """
        (function() {
            var docReady = document.readyState === 'complete';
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
                function isBoxVisible(el) {
                    if (!el) return false;
                    var st = window.getComputedStyle(el);
                    if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                    if (parseFloat(st.opacity || '1') <= 0.01) return false;
                    var r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                }
                var blockers = document.querySelectorAll('.ui-blockui, .ui-blockui-content, .ui-ajax-status-start');
                for (var i = 0; i < blockers.length; i++) {
                    if (isBoxVisible(blockers[i])) {
                        buiVisible = true;
                        break;
                    }
                }
                if (!buiVisible) {
                    var statusPnl = document.getElementById('ajaxStatusPanel');
                    if (statusPnl && isBoxVisible(statusPnl)) {
                        var hasSpinner = statusPnl.classList.contains('ui-dialog') ||
                            !!statusPnl.querySelector('img, .fa-spinner, .pi-spinner, .ui-icon-loading');
                        if (hasSpinner) buiVisible = true;
                    }
                }
            } catch (e) {}
            return JSON.stringify({
                idle: docReady && queueEmpty && jqActive === 0 && !buiVisible,
                readyState: document.readyState || '',
                queueEmpty: queueEmpty,
                jqActive: jqActive,
                buiVisible: buiVisible,
                url: window.location.href
            });
        })();
    """.trimIndent()

    /**
     * Installs idempotent in-page resilience hooks on Vahan Parivahan pages:
     * 1) Registers jsf.ajax.addOnError so Mojarra jsf.js stops firing blocking window.alert()
     *    popups on HTTP 502/503/504/500/0, emptyResponse, malformedXML, and serverError.
     * 2) Hooks jQuery ajaxError and same-origin XMLHttpRequest failures to immediately clear
     *    stuck PrimeFaces BlockUI / ajaxStatusPanel overlays and wedged PrimeFaces.ajax.Queue.
     * 3) Reports deduped transport errors to window.AndroidBridge.onVahanAjaxError(...).
     * 4) Retries failed non-CAPTCHA same-origin images (banner/icons showing broken [X]) up to 2x.
     */
    fun installVahanResilienceHookJs(): String = """
        (function() {
            if (window.__vltdResilienceInstalled) return 'ALREADY_INSTALLED';
            window.__vltdResilienceInstalled = true;

            var lastErrKey = '';
            var lastErrAt = 0;

            function unblockStuckUi() {
                var unblocked = 0;
                var queueReset = false;
                try {
                    if (window.PF && typeof window.PF === 'function') {
                        ['bui', 'statusDialog', 'ajaxStatus'].forEach(function(wv) {
                            try {
                                var w = PF(wv);
                                if (w && typeof w.hide === 'function') {
                                    w.hide();
                                    unblocked++;
                                }
                            } catch (ignore) {}
                        });
                    }
                } catch (ignore) {}

                try {
                    var overlays = document.querySelectorAll('.ui-blockui, .ui-blockui-content, .ui-ajax-status-start, #ajaxStatusPanel');
                    for (var i = 0; i < overlays.length; i++) {
                        var el = overlays[i];
                        var st = window.getComputedStyle(el);
                        if (st && st.display !== 'none' && st.visibility !== 'hidden') {
                            el.style.display = 'none';
                            unblocked++;
                        }
                    }
                } catch (ignore) {}

                try {
                    var jqActive = (window.jQuery && typeof jQuery.active === 'number') ? jQuery.active : 0;
                    if (jqActive === 0 && window.PrimeFaces && PrimeFaces.ajax && PrimeFaces.ajax.Queue) {
                        var q = PrimeFaces.ajax.Queue;
                        if (typeof q.isEmpty === 'function' && !q.isEmpty()) {
                            if (typeof q.abortAll === 'function') {
                                q.abortAll();
                            } else if (Array.isArray(q.requests)) {
                                q.requests = [];
                            }
                            queueReset = true;
                        }
                    }
                } catch (ignore) {}

                return { unblocked: unblocked, queueReset: queueReset };
            }

            window.__vltdUnblockStuckUi = unblockStuckUi;

            function isTransientCode(code) {
                return code === 0 || code === 408 || code === 429 ||
                    (code >= 500 && code <= 524);
            }

            function reportAjaxError(statusCode, source, detail) {
                var code = parseInt(statusCode, 10);
                if (isNaN(code)) code = 0;
                var msg = String(detail || '').replace(/\s+/g, ' ').trim().slice(0, 320);
                var now = Date.now();
                var key = code + '|' + source + '|' + msg.slice(0, 60);
                if (key === lastErrKey && (now - lastErrAt) < 500) return;
                lastErrKey = key;
                lastErrAt = now;
                setTimeout(unblockStuckUi, 120);
                try {
                    if (window.AndroidBridge && window.AndroidBridge.onVahanAjaxError) {
                        window.AndroidBridge.onVahanAjaxError(code, String(source || 'ajax'), msg);
                    }
                } catch (ignore) {}
            }

            function attachJsfErrorListener() {
                if (window.__vltdJsfOnErrorBound) return true;
                try {
                    if (window.jsf && jsf.ajax && typeof jsf.ajax.addOnError === 'function') {
                        window.__vltdJsfOnErrorBound = true;
                        jsf.ajax.addOnError(function(data) {
                            var st = (data && data.status) ? String(data.status) : 'httpError';
                            var rc = (data && typeof data.responseCode === 'number') ? data.responseCode : 0;
                            var desc = (data && (data.description || data.errorMessage || data.errorName)) ?
                                String(data.description || data.errorMessage || data.errorName) : '';
                            reportAjaxError(rc, 'jsf_' + st, st + ': ' + desc + ' (status: ' + rc + ')');
                        });
                        return true;
                    }
                } catch (ignore) {}
                return false;
            }
            if (!attachJsfErrorListener()) {
                setTimeout(attachJsfErrorListener, 400);
                setTimeout(attachJsfErrorListener, 1500);
            }

            function attachJqueryAjaxError() {
                if (window.__vltdJqOnErrorBound) return true;
                try {
                    if (window.jQuery && typeof jQuery === 'function') {
                        window.__vltdJqOnErrorBound = true;
                        jQuery(document).on('ajaxError.vltdResilience', function(event, jqXHR, settings, thrownError) {
                            var st = jqXHR ? (jqXHR.status || 0) : 0;
                            var statusText = (jqXHR && jqXHR.statusText) ? String(jqXHR.statusText) : '';
                            if (statusText.toLowerCase() === 'abort') return;
                            var errStr = String(thrownError || statusText || 'ajaxError');
                            if (isTransientCode(st) || /timeout|parsererror|malformed|error/i.test(errStr)) {
                                reportAjaxError(st, 'pf_ajax', errStr + ' (status: ' + st + ')');
                            }
                        });
                        return true;
                    }
                } catch (ignore) {}
                return false;
            }
            if (!attachJqueryAjaxError()) {
                setTimeout(attachJqueryAjaxError, 400);
                setTimeout(attachJqueryAjaxError, 1500);
            }

            try {
                var XHR = window.XMLHttpRequest;
                if (XHR && XHR.prototype && !XHR.prototype.__vltdWrapped) {
                    XHR.prototype.__vltdWrapped = true;
                    var origOpen = XHR.prototype.open;
                    var origSend = XHR.prototype.send;
                    XHR.prototype.open = function(method, url) {
                        this.__vltdUrl = String(url || '');
                        this.__vltdAborted = false;
                        return origOpen.apply(this, arguments);
                    };
                    XHR.prototype.send = function() {
                        var self = this;
                        if (!self.__vltdHooked) {
                            self.__vltdHooked = true;
                            self.addEventListener('abort', function() {
                                self.__vltdAborted = true;
                            });
                            self.addEventListener('loadend', function() {
                                if (self.__vltdAborted) return;
                                var st = self.status || 0;
                                if (!isTransientCode(st)) return;
                                try {
                                    var resolved = new URL(self.__vltdUrl || window.location.href, window.location.href);
                                    if (resolved.origin !== window.location.origin) return;
                                } catch (ignore) {}
                                reportAjaxError(st, 'xhr', 'XHR failed with status: ' + st);
                            });
                        }
                        return origSend.apply(this, arguments);
                    };
                }
            } catch (ignore) {}

            function isCaptchaImage(img) {
                if (!img) return true;
                var blob = [
                    img.getAttribute('src') || '',
                    img.id || '',
                    img.name || '',
                    img.alt || '',
                    img.className || ''
                ].join(' ').toLowerCase();
                return blob.indexOf('captcha') !== -1 || blob.indexOf('verify') !== -1;
            }

            function scheduleImageRetry(img) {
                try {
                    if (!img || img.tagName !== 'IMG' || isCaptchaImage(img)) return;
                    var rawSrc = img.getAttribute('src') || '';
                    if (!rawSrc || rawSrc.indexOf('data:') === 0 || rawSrc.indexOf('blob:') === 0) return;
                    var resolved = new URL(rawSrc, window.location.href);
                    if (resolved.origin !== window.location.origin) return;
                    var tries = parseInt(img.getAttribute('data-vltd-img-retry') || '0', 10);
                    if (tries >= 2) return;
                    img.setAttribute('data-vltd-img-retry', String(tries + 1));
                    var delayMs = (tries + 1) * 900;
                    setTimeout(function() {
                        try {
                            if (img.complete && img.naturalWidth > 0) return;
                            resolved.searchParams.set('_vltd_r', String(Date.now()));
                            img.src = resolved.href;
                        } catch (ignore) {}
                    }, delayMs);
                } catch (ignore) {}
            }

            document.addEventListener('error', function(ev) {
                var target = ev && ev.target;
                if (target && target.tagName === 'IMG') {
                    scheduleImageRetry(target);
                }
            }, true);

            try {
                var imgs = document.images || [];
                for (var idx = 0; idx < imgs.length; idx++) {
                    if (imgs[idx].complete && imgs[idx].naturalWidth === 0) {
                        scheduleImageRetry(imgs[idx]);
                    }
                }
            } catch (ignore) {}

            // Mobile-fit responsive styling for PrimeFaces OTP / Save / Activation dialogs so everything fits above keyboard
            try {
                var vp = document.querySelector('meta[name="viewport"]');
                if (vp) {
                    vp.setAttribute('content', 'width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes');
                }
                if (!document.getElementById('vltd-mobile-fit')) {
                    var stEl = document.createElement('style');
                    stEl.id = 'vltd-mobile-fit';
                    stEl.textContent =
                        '.ui-dialog { max-width: 96vw !important; width: auto !important; left: 2vw !important; right: 2vw !important; top: 8px !important; max-height: 86vh !important; box-sizing: border-box !important; } ' +
                        '.ui-dialog .ui-dialog-content { max-height: 74vh !important; overflow-y: auto !important; overflow-x: auto !important; -webkit-overflow-scrolling: touch !important; padding: 8px !important; box-sizing: border-box !important; } ' +
                        '.ui-dialog input[type="text"], .ui-dialog input[type="password"], .ui-dialog input[type="tel"], .ui-dialog input[type="number"] { max-width: 100% !important; box-sizing: border-box !important; } ' +
                        '.ui-dialog table { max-width: 100% !important; } ' +
                        '#dialogOtpVerify, #dialogOtpVerifyIccid { max-width: 96vw !important; width: 96vw !important; left: 2vw !important; top: 8px !important; }';
                    (document.head || document.documentElement).appendChild(stEl);
                }
                document.addEventListener('focusin', function(ev) {
                    var t = ev && ev.target;
                    if (!t || (t.tagName !== 'INPUT' && t.tagName !== 'TEXTAREA' && t.tagName !== 'SELECT')) return;
                    setTimeout(function() {
                        try {
                            var dlg = t.closest ? t.closest('.ui-dialog') : null;
                            if (dlg) {
                                dlg.style.top = '6px';
                                dlg.style.left = '2vw';
                                dlg.style.right = '2vw';
                                dlg.style.maxWidth = '96vw';
                            }
                            try {
                                t.scrollIntoView({ behavior: 'smooth', block: 'center' });
                            } catch (e1) {
                                try { t.scrollIntoView(false); } catch (e2) {}
                            }
                        } catch (ignore) {}
                    }, 220);
                }, true);
            } catch (ignore) {}

            return 'INSTALLED';
        })();
    """.trimIndent()

    /**
     * Clears any stuck PrimeFaces BlockUI / ajaxStatusPanel overlay and resets a wedged
     * PrimeFaces.ajax.Queue after a transient 502/503/504/network error.
     */
    fun recoverFromVahanAjaxErrorJs(): String = """
        (function() {
            if (typeof window.__vltdUnblockStuckUi === 'function') {
                return JSON.stringify(window.__vltdUnblockStuckUi());
            }
            var unblocked = 0;
            var queueReset = false;
            try {
                if (window.PF && typeof window.PF === 'function') {
                    ['bui', 'statusDialog', 'ajaxStatus'].forEach(function(wv) {
                        try {
                            var w = PF(wv);
                            if (w && typeof w.hide === 'function') {
                                w.hide();
                                unblocked++;
                            }
                        } catch (ignore) {}
                    });
                }
            } catch (ignore) {}
            try {
                var overlays = document.querySelectorAll('.ui-blockui, .ui-blockui-content, .ui-ajax-status-start, #ajaxStatusPanel');
                for (var i = 0; i < overlays.length; i++) {
                    var el = overlays[i];
                    var st = window.getComputedStyle(el);
                    if (st && st.display !== 'none' && st.visibility !== 'hidden') {
                        el.style.display = 'none';
                        unblocked++;
                    }
                }
            } catch (ignore) {}
            try {
                var jqActive = (window.jQuery && typeof jQuery.active === 'number') ? jQuery.active : 0;
                if (jqActive === 0 && window.PrimeFaces && PrimeFaces.ajax && PrimeFaces.ajax.Queue) {
                    var q = PrimeFaces.ajax.Queue;
                    if (typeof q.isEmpty === 'function' && !q.isEmpty()) {
                        if (typeof q.abortAll === 'function') q.abortAll();
                        else if (Array.isArray(q.requests)) q.requests = [];
                        queueReset = true;
                    }
                }
            } catch (ignore) {}
            return JSON.stringify({ unblocked: unblocked, queueReset: queueReset });
        })();
    """.trimIndent()

    /**
     * Detects raw HAProxy / Nginx / Chromium gateway error pages (502/503/504/500) that have no
     * JSF ViewState or interactive form, so AutomationEngine can auto-retry navigation cleanly.
     */
    fun detectProxyErrorPageJs(): String = """
        (function() {
            var hasJsfViewState = !!document.querySelector('input[name="javax.faces.ViewState"]');
            var formCount = document.forms ? document.forms.length : 0;
            if (hasJsfViewState || formCount > 0) {
                return JSON.stringify({ isProxyError: false, code: 0, title: '' });
            }
            var title = (document.title || '').trim();
            var bodyText = (document.body ? (document.body.innerText || document.body.textContent || '') : '')
                .replace(/\s+/g, ' ').trim().slice(0, 600);
            var combined = title + ' ' + bodyText;
            var m = combined.match(/\b(502|503|504|500)\b\s*(?:bad\s+gateway|service\s+(?:temporarily\s+)?unavailable|gateway\s+time-?out|internal\s+server\s+error)/i) ||
                combined.match(/(?:bad\s+gateway|service\s+(?:temporarily\s+)?unavailable|gateway\s+time-?out|temporarily\s+unable\s+to\s+service|ERR_TIMED_OUT|ERR_CONNECTION_RESET|ERR_CONNECTION_REFUSED|ERR_CONNECTION_CLOSED|ERR_CONNECTION_ABORTED|ERR_EMPTY_RESPONSE|ERR_NAME_NOT_RESOLVED|ERR_INTERNET_DISCONNECTED|ERR_NETWORK_CHANGED|ERR_ADDRESS_UNREACHABLE|ERR_HTTP2_PROTOCOL_ERROR)/i);
            if (!m) {
                return JSON.stringify({ isProxyError: false, code: 0, title: title });
            }
            var codeMatch = combined.match(/\b(502|503|504|500)\b/);
            var code = codeMatch ? parseInt(codeMatch[1], 10) : 502;
            return JSON.stringify({
                isProxyError: true,
                code: code,
                title: (title || bodyText).slice(0, 140)
            });
        })();
    """.trimIndent()

    /**
     * Gentle foreground keep-alive for Vahan HttpOnly JSESSIONID without disturbing current form state.
     * Transient 5xx/408/429/0 errors are treated as temporary server blips (NOT session expiry);
     * only explicit login/sessionExpire redirects, 401/403, or expiry body markers flag expired session.
     */
    fun vahanKeepAliveJs(): String = """
        (function() {
            fetch('/vltdmaker/vahan/user/retrofitment/retrofitmenthome.xhtml', {
                method: 'GET',
                credentials: 'include',
                cache: 'no-store'
            }).then(function(resp) {
                var finalUrl = resp.url || '';
                var lowerUrl = finalUrl.toLowerCase();
                var st = resp.status || 0;
                if (st === 0 || st === 408 || st === 429 || st >= 500) {
                    if (window.AndroidBridge && window.AndroidBridge.onKeepAliveResult) {
                        window.AndroidBridge.onKeepAliveResult(true, 'transient_http_' + st);
                    }
                    return;
                }
                var urlExpired = st === 401 || st === 403 ||
                    lowerUrl.indexOf('welcome.xhtml') !== -1 ||
                    lowerUrl.indexOf('sessionexpire') !== -1 ||
                    lowerUrl.indexOf('login.xhtml') !== -1;
                if (urlExpired) {
                    if (window.AndroidBridge && window.AndroidBridge.onKeepAliveResult) {
                        window.AndroidBridge.onKeepAliveResult(false, finalUrl);
                    }
                    return;
                }
                return resp.text().then(function(body) {
                    var head = (body || '').slice(0, 6000).toLowerCase();
                    var bodyExpired = head.indexOf('sessionexpire') !== -1 ||
                        head.indexOf('session has expired') !== -1 ||
                        (head.indexOf('welcome.xhtml') !== -1 && head.indexOf('captcha') !== -1);
                    if (window.AndroidBridge && window.AndroidBridge.onKeepAliveResult) {
                        window.AndroidBridge.onKeepAliveResult(!bodyExpired, finalUrl);
                    }
                });
            }).catch(function(err) {
                if (window.AndroidBridge && window.AndroidBridge.onKeepAliveResult) {
                    window.AndroidBridge.onKeepAliveResult(true, 'network_skip');
                }
            });
        })();
    """.trimIndent()

    /**
     * Inspects Vahan message banners, upload widget errors, growl notifications, and #primefacesmessagedlg,
     * cleanly separating errors, warnings, and info/success notices by severity icon & CSS class.
     */
    fun readVahanErrorsJs(): String = """
        (function() {
            var errors = [];
            var warnings = [];
            var infos = [];
            function pushUnique(arr, text) {
                var t = (text || '').replace(/\s+/g, ' ').trim();
                if (t && arr.indexOf(t) === -1) arr.push(t);
            }
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }

            document.querySelectorAll(
                '#msg .ui-messages-error-summary, #msg .ui-messages-error-detail, ' +
                '#lbl_msg1 .ui-messages-error-summary, #lbl_msg1 .ui-messages-error-detail, #lbl_msg1 .ui-messages-error li, ' +
                '.ui-messages-error-summary, .ui-messages-error-detail, .ui-messages-error li, ' +
                '.ui-messages-fatal li, .ui-fileupload-messages .ui-messages-error li, ' +
                '.ui-fileupload-content .ui-messages-error li, ' +
                '.ui-fileupload-content .ui-messages-error-summary, .ui-fileupload-content .ui-messages-error-detail'
            ).forEach(function(n) {
                if (isVis(n)) pushUnique(errors, n.innerText || n.textContent);
            });

            document.querySelectorAll(
                '#msg .ui-messages-warn-summary, #msg .ui-messages-warn-detail, ' +
                '#lbl_msg1 .ui-messages-warn-summary, #lbl_msg1 .ui-messages-warn-detail, #lbl_msg1 .ui-messages-warn li, ' +
                '.ui-messages-warn-summary, .ui-messages-warn-detail, .ui-messages-warn li'
            ).forEach(function(n) {
                if (isVis(n)) pushUnique(warnings, n.innerText || n.textContent);
            });

            document.querySelectorAll(
                '#msg .ui-messages-info-summary, #msg .ui-messages-info-detail, ' +
                '#lbl_msg1 .ui-messages-info-summary, #lbl_msg1 .ui-messages-info-detail, #lbl_msg1 .ui-messages-info li, ' +
                '.ui-messages-info-summary, .ui-messages-info-detail, .ui-messages-info li'
            ).forEach(function(n) {
                if (isVis(n)) pushUnique(infos, n.innerText || n.textContent);
            });

            document.querySelectorAll('.ui-growl-item-container .ui-growl-item').forEach(function(item) {
                if (!isVis(item)) return;
                var txt = (item.innerText || item.textContent || '').trim();
                if (!txt) return;
                if (item.querySelector('.ui-growl-image-error, .ui-growl-image-fatal')) {
                    pushUnique(errors, txt);
                } else if (item.querySelector('.ui-growl-image-warn')) {
                    pushUnique(warnings, txt);
                } else {
                    pushUnique(infos, txt);
                }
            });

            var dialogOpen = false;
            var dialogSeverity = '';
            var dialogText = '';
            var dlg = document.getElementById('primefacesmessagedlg');
            if (dlg && isVis(dlg)) {
                dialogOpen = true;
                var contentEl = dlg.querySelector('.ui-dialog-content') || dlg;
                dialogText = (contentEl.innerText || contentEl.textContent || '').replace(/\s+/g, ' ').trim();
                var isInfoIcon = !!dlg.querySelector('.ui-messages-info-icon, .ui-icon-info');
                var isWarnIcon = !!dlg.querySelector('.ui-messages-warn-icon, .ui-icon-alert');
                var isErrIcon = !!dlg.querySelector('.ui-messages-error-icon, .ui-messages-fatal-icon');
                var looksSuccess = /\b(success(?:fully)?|uploaded|saved|submitted|completed)\b/i.test(dialogText) &&
                    !/\b(fail(?:ed|ure)?|error|not\s+(?:uploaded|saved|submitted|completed)|cannot|can't|unable|invalid|already|unsuccessful|rejected|denied)\b/i.test(dialogText);

                if (isErrIcon) {
                    dialogSeverity = 'error';
                    pushUnique(errors, dialogText);
                } else if (isInfoIcon || (!isWarnIcon && looksSuccess)) {
                    dialogSeverity = 'info';
                    pushUnique(infos, dialogText);
                } else if (isWarnIcon) {
                    dialogSeverity = 'warn';
                    pushUnique(warnings, dialogText);
                } else {
                    dialogSeverity = 'error';
                    pushUnique(errors, dialogText);
                }
            }

            return JSON.stringify({
                errors: errors,
                warnings: warnings,
                infos: infos,
                dialogOpen: dialogOpen,
                dialogSeverity: dialogSeverity,
                dialogText: dialogText
            });
        })();
    """.trimIndent()

    /**
     * Dismisses #primefacesmessagedlg if visibly open (used for stale or informational dialogs).
     */
    fun dismissPrimeFacesMessageDlgJs(): String = """
        (function() {
            var dlg = document.getElementById('primefacesmessagedlg');
            if (!dlg) return 'NOT_OPEN';
            var st = window.getComputedStyle(dlg);
            if (!st || st.display === 'none' || st.visibility === 'hidden') return 'NOT_OPEN';
            try {
                if (window.PF && PF('primefacesmessagedlg') && typeof PF('primefacesmessagedlg').hide === 'function') {
                    PF('primefacesmessagedlg').hide();
                    return 'DISMISSED';
                }
            } catch (e) {}
            var closeBtn = dlg.querySelector('.ui-dialog-titlebar-close, button');
            if (closeBtn) {
                closeBtn.click();
                return 'DISMISSED';
            }
            dlg.style.display = 'none';
            return 'DISMISSED';
        })();
    """.trimIndent()

    // ==================== WORKFLOW 1: ADD NEW VLTD (sldfittingDetails.xhtml) ====================

    fun selectAddNewVltdRadioJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var radio = document.getElementById('rb:0');
            var kitMaker = document.getElementById('kit_maker');
            if (isVis(kitMaker) && (!radio || radio.checked)) {
                return 'ALREADY_OPEN';
            }
            if (!radio) return 'NOT_FOUND';
            var wrap = radio.closest ? radio.closest('.ui-radiobutton') : null;
            var box = wrap ? wrap.querySelector('.ui-radiobutton-box') : null;
            if (box && isVis(box)) {
                box.click();
            } else {
                radio.checked = true;
                radio.dispatchEvent(new Event('change', { bubbles: true }));
                if (window.jQuery) {
                    try { jQuery(radio).trigger('change'); } catch (ignore) {}
                }
            }
            return 'CLICKED';
        })();
    """.trimIndent()

    fun checkElementExistsJs(elementId: String): String = """
        (function() {
            return document.getElementById(${q(elementId)}) ? 'YES' : 'NO';
        })();
    """.trimIndent()

    fun checkElementVisibleJs(elementId: String): String = """
        (function() {
            var el = document.getElementById(${q(elementId)});
            if (!el || el.disabled) return 'NO';
            var st = window.getComputedStyle(el);
            if (!st || st.display === 'none' || st.visibility === 'hidden') return 'NO';
            if (document.documentElement.clientWidth === 0) return 'YES';
            var r = el.getBoundingClientRect();
            return (r.width > 0 && r.height > 0) ? 'YES' : 'NO';
        })();
    """.trimIndent()

    fun selectPfOneMenuJs(
        widgetVar: String,
        selectInputId: String,
        value: String,
        fallbackLabel: String = "",
        forceTrigger: Boolean = false
    ): String = """
        (function() {
            var sel = document.getElementById(${q(selectInputId)});
            if (!sel) return 'NO_SELECT';
            var targetVal = ${q(value)};
            var targetLbl = ${q(fallbackLabel.trim().lowercase(Locale.ROOT))};
            var forceTrig = ${if (forceTrigger) "true" else "false"};
            var foundVal = null;
            for (var i = 0; i < sel.options.length; i++) {
                if (sel.options[i].value === targetVal) {
                    foundVal = sel.options[i].value;
                    break;
                }
            }
            if (foundVal === null && targetLbl) {
                for (var j = 0; j < sel.options.length; j++) {
                    var txt = (sel.options[j].text || '').trim().toLowerCase();
                    if (txt === targetLbl || txt.indexOf(targetLbl) !== -1) {
                        foundVal = sel.options[j].value;
                        break;
                    }
                }
            }
            if (foundVal === null) return 'OPTION_NOT_READY';
            if (!forceTrig && sel.value === foundVal) return 'OK_ALREADY';
            if (forceTrig && sel.value === foundVal) {
                if (window.jQuery) {
                    try {
                        jQuery(sel).val(foundVal).trigger('change');
                        return 'OK_FORCED';
                    } catch (ignore) {}
                }
                sel.dispatchEvent(new Event('change', { bubbles: true }));
                return 'OK_FORCED';
            }

            var w = null;
            try {
                if (window.PF && typeof window.PF === 'function') {
                    w = PF(${q(widgetVar)});
                }
            } catch (ignore) {}
            if (!w && window.PrimeFaces && PrimeFaces.widgets) {
                var baseId = ${q(selectInputId)}.replace(/_input$/, '');
                var keys = Object.keys(PrimeFaces.widgets);
                for (var k = 0; k < keys.length; k++) {
                    var cand = PrimeFaces.widgets[keys[k]];
                    if (cand && (cand.id === baseId || (cand.input && cand.input[0] === sel))) {
                        w = cand;
                        break;
                    }
                }
            }
            if (w && typeof w.selectValue === 'function') {
                try {
                    w.selectValue(foundVal);
                    if (sel.value === foundVal) return 'OK';
                } catch (ignore) {}
            }
            if (window.jQuery) {
                try {
                    jQuery(sel).val(foundVal).trigger('change');
                    return 'OK_FALLBACK';
                } catch (ignore) {}
            }
            sel.value = foundVal;
            sel.dispatchEvent(new Event('change', { bubbles: true }));
            return 'OK_FALLBACK';
        })();
    """.trimIndent()

    fun checkSelectHasOptionJs(
        selectInputId: String,
        value: String,
        fallbackLabel: String = ""
    ): String = """
        (function() {
            var sel = document.getElementById(${q(selectInputId)});
            if (!sel) return 'NO_SELECT';
            var targetVal = ${q(value)};
            var targetLbl = ${q(fallbackLabel.trim().lowercase(Locale.ROOT))};
            for (var i = 0; i < sel.options.length; i++) {
                if (sel.options[i].value === targetVal) return 'YES';
                if (targetLbl) {
                    var txt = (sel.options[i].text || '').trim().toLowerCase();
                    if (txt === targetLbl || txt.indexOf(targetLbl) !== -1) return 'YES';
                }
            }
            return 'NO';
        })();
    """.trimIndent()

    fun fillVltdSerialAndTriggerJs(serial: String): String {
        val clean = serial.trim().uppercase(Locale.US).replace(Regex("\\s+"), "")
        return """
            (function() {
                var el = document.getElementById('txt_SrNo');
                if (!el) return 'NO_INPUT';
                try {
                    el.scrollIntoView({ behavior: 'auto', block: 'center' });
                } catch (e1) {
                    try { el.scrollIntoView(false); } catch (e2) {}
                }
                el.focus();
                el.value = ${q(clean)};
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                var blurFired = false;
                var onBlurOnce = function() { blurFired = true; };
                el.addEventListener('blur', onBlurOnce);
                try { el.blur(); } catch (ignore) {}
                el.removeEventListener('blur', onBlurOnce);
                if (!blurFired) {
                    try {
                        el.dispatchEvent(new FocusEvent('blur', { bubbles: false }));
                        el.dispatchEvent(new FocusEvent('focusout', { bubbles: true }));
                    } catch (e) {
                        el.dispatchEvent(new Event('blur', { bubbles: false }));
                        el.dispatchEvent(new Event('focusout', { bubbles: true }));
                    }
                }
                return 'TRIGGERED';
            })();
        """.trimIndent()
    }

    fun readImeiIccidAndErrorsJs(): String = """
        (function() {
            var imeiEl = document.getElementById('tf_imei');
            var iccEl = document.getElementById('tf_iccID');
            var imei = imeiEl ? (imeiEl.value || '').trim() : '';
            var iccid = iccEl ? (iccEl.value || '').trim() : '';
            var errors = [];
            var warnings = [];
            function pushUnique(arr, text) {
                var t = (text || '').replace(/\s+/g, ' ').trim();
                if (t && arr.indexOf(t) === -1) arr.push(t);
            }
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            document.querySelectorAll('#msg .ui-messages-error-summary, #msg .ui-messages-error-detail, .ui-messages-error li, .ui-messages-fatal li').forEach(function(n) {
                if (isVis(n)) pushUnique(errors, n.innerText || n.textContent);
            });
            document.querySelectorAll('#msg .ui-messages-warn-summary, #msg .ui-messages-warn-detail, .ui-messages-warn li').forEach(function(n) {
                if (isVis(n)) pushUnique(warnings, n.innerText || n.textContent);
            });
            var dlg = document.getElementById('primefacesmessagedlg');
            if (dlg && isVis(dlg)) {
                var contentEl = dlg.querySelector('.ui-dialog-content') || dlg;
                var t = (contentEl.innerText || contentEl.textContent || '').trim();
                if (t) {
                    var isInfo = !!dlg.querySelector('.ui-messages-info-icon, .ui-icon-info');
                    var isWarn = !!dlg.querySelector('.ui-messages-warn-icon, .ui-icon-alert') &&
                        !dlg.querySelector('.ui-messages-error-icon, .ui-messages-fatal-icon');
                    if (!isInfo) {
                        if (isWarn) pushUnique(warnings, t); else pushUnique(errors, t);
                    }
                }
            }
            return JSON.stringify({
                imei: imei,
                iccid: iccid,
                errors: errors,
                warnings: warnings
            });
        })();
    """.trimIndent()

    /**
     * Selects Growspace in PrimeFaces 7.0 SelectCheckboxMenu (#tf_serPro) without calling
     * non-existent SelectOneMenu.selectValue() on SelectCheckboxMenu widgets.
     */
    fun selectGrowspaceServiceProviderJs(
        providerCode: String,
        forceTrigger: Boolean = false
    ): String = """
        (function() {
            var root = document.getElementById('tf_serPro');
            if (!root) return 'NO_WIDGET';
            var code = ${q(providerCode)};
            var forceTrig = ${if (forceTrigger) "true" else "false"};

            var w = null;
            try {
                if (window.PF && typeof window.PF === 'function') w = PF('widget_tf_serPro');
            } catch (ignore) {}
            if (!w && window.PrimeFaces && PrimeFaces.widgets) {
                var keys = Object.keys(PrimeFaces.widgets);
                for (var k = 0; k < keys.length; k++) {
                    var cand = PrimeFaces.widgets[keys[k]];
                    if (cand && cand.id === 'tf_serPro') {
                        w = cand;
                        break;
                    }
                }
            }

            if (w) {
                // Case 1: SelectOneMenu variant (actually defines selectValue)
                if (typeof w.selectValue === 'function') {
                    try {
                        w.selectValue(code);
                        if (typeof w.updateLabel === 'function') w.updateLabel();
                        return 'OK';
                    } catch (ignore) {}
                }

                // Case 2: PrimeFaces SelectCheckboxMenu (uses inputs + checkboxes + uncheckAll/check/updateLabel)
                try {
                    if (typeof w.uncheckAll === 'function') {
                        try { w.uncheckAll(); } catch (ignore) {}
                    }
                    var inputs = w.inputs;
                    if (inputs && inputs.length) {
                        var matchIdx = -1;
                        for (var i = 0; i < inputs.length; i++) {
                            if (String(inputs.eq(i).val()) === code) {
                                matchIdx = i;
                                break;
                            }
                        }
                        if (matchIdx === -1) return 'OPTION_NOT_FOUND';

                        var targetInput = inputs.eq(matchIdx);
                        var box = (w.checkboxes && w.checkboxes.length > matchIdx)
                            ? w.checkboxes.eq(matchIdx)
                            : (w.panel ? w.panel.find('.ui-selectcheckboxmenu-item .ui-chkbox-box').eq(matchIdx) : null);

                        if (!targetInput.prop('checked')) {
                            if (box && box.length && box[0]) {
                                box[0].click();
                            }
                            if (!targetInput.prop('checked') && typeof w.check === 'function' && box && box.length) {
                                try { w.check(box, true); } catch (ignore) {}
                            }
                            if (!targetInput.prop('checked')) {
                                targetInput.prop('checked', true).trigger('change');
                                if (box && box.length) {
                                    box.addClass('ui-state-active');
                                    box.find('.ui-chkbox-icon').removeClass('ui-icon-blank').addClass('ui-icon-check');
                                }
                            }
                        } else if (forceTrig) {
                            targetInput.trigger('change');
                        }
                        if (typeof w.updateLabel === 'function') {
                            try { w.updateLabel(); } catch (ignore) {}
                        }
                        if (targetInput.prop('checked')) {
                            return 'OK';
                        }
                    }
                } catch (ignore) {}
            }

            // DOM fallback
            var domInputs = document.querySelectorAll('input[name="tf_serPro"]');
            var matched = false;
            for (var m = 0; m < domInputs.length; m++) {
                var shouldCheck = domInputs[m].value === code;
                if (shouldCheck) matched = true;
                if (domInputs[m].checked !== shouldCheck) {
                    domInputs[m].checked = shouldCheck;
                    if (window.jQuery) {
                        try { jQuery(domInputs[m]).trigger('change'); } catch (ignore) {}
                    } else {
                        domInputs[m].dispatchEvent(new Event('change', { bubbles: true }));
                    }
                }
            }
            return matched ? 'OK_FALLBACK' : 'OPTION_NOT_FOUND';
        })();
    """.trimIndent()

    fun fillTextInputJs(
        elementId: String,
        value: String,
        fireBlur: Boolean,
        stripNonAlnum: Boolean = false
    ): String {
        val normalized = value.trim().uppercase(Locale.US).let {
            if (stripNonAlnum) it.replace(Regex("[^A-Z0-9]"), "") else it
        }
        return """
            (function() {
                var el = document.getElementById(${q(elementId)});
                if (!el) return 'NO_INPUT';
                try {
                    el.scrollIntoView({ behavior: 'auto', block: 'center' });
                } catch (e1) {
                    try { el.scrollIntoView(false); } catch (e2) {}
                }
                el.focus();
                el.value = ${q(normalized)};
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                if (${if (fireBlur) "true" else "false"}) {
                    var blurFired = false;
                    var onBlurOnce = function() { blurFired = true; };
                    el.addEventListener('blur', onBlurOnce);
                    try { el.blur(); } catch (ignore) {}
                    el.removeEventListener('blur', onBlurOnce);
                    if (!blurFired) {
                        try {
                            el.dispatchEvent(new FocusEvent('blur', { bubbles: false }));
                            el.dispatchEvent(new FocusEvent('focusout', { bubbles: true }));
                        } catch (e) {
                            el.dispatchEvent(new Event('blur', { bubbles: false }));
                            el.dispatchEvent(new Event('focusout', { bubbles: true }));
                        }
                    }
                }
                return 'OK';
            })();
        """.trimIndent()
    }

    fun clickGetDetailsButtonJs(): String = """
        (function() {
            function isVisEnabled(el) {
                if (!el || el.disabled) return false;
                if ((el.className || '').indexOf('ui-state-disabled') !== -1) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var btn = document.getElementById('j_idt143');
            if (!isVisEnabled(btn) || ((btn.innerText || btn.textContent || '').trim().toLowerCase().indexOf('get details') === -1)) {
                btn = null;
                var candidates = document.querySelectorAll('#serch_pnl button, #select_pnl button, button.ui-button, input[type="submit"], input[type="button"]');
                for (var i = 0; i < candidates.length; i++) {
                    if (!isVisEnabled(candidates[i])) continue;
                    var txt = (candidates[i].innerText || candidates[i].textContent || candidates[i].value || '').trim().toLowerCase();
                    if (txt === 'get details') {
                        btn = candidates[i];
                        break;
                    }
                }
            }
            if (!btn) return 'NO_BUTTON';
            try {
                btn.scrollIntoView({ behavior: 'auto', block: 'center' });
            } catch (e1) {
                try { btn.scrollIntoView(false); } catch (e2) {}
            }
            btn.click();
            return 'CLICKED';
        })();
    """.trimIndent()

    fun checkPostGetDetailsStateJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }

            var otpDlgOpen = false;
            ['dialogOtpVerify', 'dialogOtpVerifyIccid'].forEach(function(id) {
                if (isVis(document.getElementById(id))) otpDlgOpen = true;
            });

            var saveDlgOpen = false;
            try {
                if (window.PF && PF('dtlsDlg') && typeof PF('dtlsDlg').isVisible === 'function' && PF('dtlsDlg').isVisible()) {
                    saveDlgOpen = true;
                }
            } catch (ignore) {}
            if (!saveDlgOpen && isVis(document.getElementById('j_idt208'))) {
                saveDlgOpen = true;
            }

            var visibleDialogs = document.querySelectorAll('.ui-dialog');
            for (var i = 0; i < visibleDialogs.length; i++) {
                var d = visibleDialogs[i];
                if (!isVis(d) || d.id === 'primefacesmessagedlg' || d.id === 'ajaxStatusPanel') continue;
                var dText = (d.innerText || d.textContent || '').toLowerCase();
                if (!otpDlgOpen && (d.querySelector('input[id*="otp" i], input[name*="otp" i]') || dText.indexOf('enter otp') !== -1 || dText.indexOf('verify otp') !== -1)) {
                    otpDlgOpen = true;
                } else if (!saveDlgOpen && (dText.indexOf('save') !== -1 || dText.indexOf('vehicle details') !== -1 || dText.indexOf('fitment') !== -1)) {
                    saveDlgOpen = true;
                }
            }

            var errors = [];
            var warnings = [];
            function pushUnique(arr, text) {
                var t = (text || '').replace(/\s+/g, ' ').trim();
                if (t && arr.indexOf(t) === -1) arr.push(t);
            }
            document.querySelectorAll('#msg .ui-messages-error-summary, #msg .ui-messages-error-detail, .ui-messages-error li, .ui-messages-fatal li').forEach(function(n) {
                if (isVis(n)) pushUnique(errors, n.innerText || n.textContent);
            });
            document.querySelectorAll('#msg .ui-messages-warn-summary, #msg .ui-messages-warn-detail, .ui-messages-warn li').forEach(function(n) {
                if (isVis(n)) pushUnique(warnings, n.innerText || n.textContent);
            });
            var md = document.getElementById('primefacesmessagedlg');
            if (md && isVis(md)) {
                var contentEl = md.querySelector('.ui-dialog-content') || md;
                var t = (contentEl.innerText || contentEl.textContent || '').trim();
                if (t) {
                    var isInfo = !!md.querySelector('.ui-messages-info-icon, .ui-icon-info');
                    var isWarn = !!md.querySelector('.ui-messages-warn-icon, .ui-icon-alert') &&
                        !md.querySelector('.ui-messages-error-icon, .ui-messages-fatal-icon');
                    if (!isInfo) {
                        if (isWarn) pushUnique(warnings, t); else pushUnique(errors, t);
                    }
                }
            }
            return JSON.stringify({
                saveDlgOpen: saveDlgOpen,
                otpDlgOpen: otpDlgOpen,
                errors: errors,
                warnings: warnings
            });
        })();
    """.trimIndent()

    fun scrollToErrorBannerJs(): String = """
        (function() {
            function safeScroll(el, blockPos) {
                if (!el || typeof el.scrollIntoView !== 'function') return;
                try {
                    el.scrollIntoView({ behavior: 'auto', block: blockPos || 'center' });
                } catch (e1) {
                    try { el.scrollIntoView(blockPos === 'start'); } catch (e2) {}
                }
            }
            var el = document.getElementById('primefacesmessagedlg');
            if (el && window.getComputedStyle(el).display !== 'none' && window.getComputedStyle(el).visibility !== 'hidden') {
                safeScroll(el, 'center');
                return;
            }
            var msg = document.getElementById('msg') || document.getElementById('kitPanel');
            if (msg) safeScroll(msg, 'start');
        })();
    """.trimIndent()

    // ==================== WORKFLOW 2: VLTD ACTIVATION (vltdactivation.xhtml) ====================

    fun selectPendingStatusAndCheckReg1Js(forceReload: Boolean = false): String = """
        (function() {
            var reg = document.getElementById('reg_input');
            if (!reg) return 'NO_REG';
            var forceRel = ${if (forceReload) "true" else "false"};
            if (!forceRel && reg.value === 'P') {
                var reg1 = document.getElementById('reg1_input');
                if (reg1 && reg1.options.length > 1) return 'ALREADY_LOADED';
            }
            if (forceRel && reg.value === 'P') {
                if (window.jQuery) {
                    try {
                        jQuery(reg).val('P').trigger('change');
                        return 'TRIGGERED';
                    } catch (ignore) {}
                }
                reg.dispatchEvent(new Event('change', { bubbles: true }));
                return 'TRIGGERED';
            }
            var w = null;
            try {
                if (window.PF && typeof window.PF === 'function') w = PF('widget_reg');
            } catch (ignore) {}
            if (w && typeof w.selectValue === 'function') {
                w.selectValue('P');
                if (reg.value === 'P') return 'TRIGGERED';
            }
            if (window.jQuery) {
                try {
                    jQuery(reg).val('P').trigger('change');
                    return 'TRIGGERED';
                } catch (ignore) {}
            }
            reg.value = 'P';
            reg.dispatchEvent(new Event('change', { bubbles: true }));
            return 'TRIGGERED';
        })();
    """.trimIndent()

    fun selectVehicleInDropdownByPrefixJs(
        widgetVar: String,
        selectInputId: String,
        vehicleNo: String,
        forceTrigger: Boolean = false
    ): String {
        val targetClean = vehicleNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        return """
            (function() {
                var sel = document.getElementById(${q(selectInputId)});
                if (!sel) return JSON.stringify({ status: 'NO_SELECT' });
                if (sel.options.length <= 1) return JSON.stringify({ status: 'EMPTY_LIST', count: sel.options.length });

                var target = ${q(vehicleNo.trim().uppercase(Locale.US))};
                var targetClean = ${q(targetClean)};
                var forceTrig = ${if (forceTrigger) "true" else "false"};
                var matchedVal = null;
                var matchedText = null;
                for (var i = 0; i < sel.options.length; i++) {
                    var opt = sel.options[i];
                    var v = (opt.value || '').trim().toUpperCase();
                    var t = (opt.text || '').trim().toUpperCase();
                    var prefix = v.split('|')[0];
                    var tClean = t.replace(/[^A-Z0-9]/g, '');
                    var pClean = prefix.replace(/[^A-Z0-9]/g, '');
                    if (v === target || t === target || prefix === target ||
                        (targetClean && (tClean === targetClean || pClean === targetClean))) {
                        matchedVal = opt.value;
                        matchedText = opt.text;
                        break;
                    }
                }
                if (!matchedVal) {
                    return JSON.stringify({ status: 'VEHICLE_NOT_FOUND', count: sel.options.length - 1 });
                }
                if (!forceTrig && sel.value === matchedVal) {
                    return JSON.stringify({ status: 'ALREADY_SELECTED', value: matchedVal, text: matchedText });
                }
                if (forceTrig && sel.value === matchedVal) {
                    if (window.jQuery) {
                        try {
                            jQuery(sel).val(matchedVal).trigger('change');
                            return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
                        } catch (ignore) {}
                    }
                    sel.dispatchEvent(new Event('change', { bubbles: true }));
                    return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
                }
                var w = null;
                try {
                    if (window.PF && typeof window.PF === 'function') w = PF(${q(widgetVar)});
                } catch (ignore) {}
                if (w && typeof w.selectValue === 'function') {
                    try {
                        w.selectValue(matchedVal);
                        if (sel.value === matchedVal) {
                            return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
                        }
                    } catch (ignore) {}
                }
                if (window.jQuery) {
                    try {
                        jQuery(sel).val(matchedVal).trigger('change');
                        return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
                    } catch (ignore) {}
                }
                sel.value = matchedVal;
                sel.dispatchEvent(new Event('change', { bubbles: true }));
                return JSON.stringify({ status: 'SELECTED', value: matchedVal, text: matchedText });
            })();
        """.trimIndent()
    }

    /**
     * Closes the activation modal dialog (#dialog) cleanly when switching to a different vehicle.
     */
    fun closeActivationDialogJs(): String = """
        (function() {
            var dlg = document.getElementById('dialog');
            if (!dlg) return 'NOT_OPEN';
            var st = window.getComputedStyle(dlg);
            if (!st || st.display === 'none' || st.visibility === 'hidden') return 'NOT_OPEN';
            try {
                if (window.PF) {
                    if (PF('confirmDlg') && typeof PF('confirmDlg').hide === 'function') {
                        PF('confirmDlg').hide();
                        return 'CLOSED';
                    }
                    if (PF('dialog') && typeof PF('dialog').hide === 'function') {
                        PF('dialog').hide();
                        return 'CLOSED';
                    }
                }
            } catch (ignore) {}
            var closeIcon = dlg.querySelector('.ui-dialog-titlebar-close');
            if (closeIcon) {
                closeIcon.click();
                return 'CLOSED';
            }
            var btns = dlg.querySelectorAll('button');
            for (var i = 0; i < btns.length; i++) {
                var txt = (btns[i].innerText || btns[i].textContent || '').trim().toLowerCase();
                if (txt === 'close' || txt === 'cancel') {
                    btns[i].click();
                    return 'CLOSED';
                }
            }
            return 'NOT_CLOSED';
        })();
    """.trimIndent()

    fun clickViewActivationStatusJs(allowDialogRefresh: Boolean = true): String = """
        (function() {
            function isVisEnabled(el) {
                if (!el || el.disabled) return false;
                if ((el.className || '').indexOf('ui-state-disabled') !== -1) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }

            if (${if (allowDialogRefresh) "true" else "false"}) {
                var dlg = document.getElementById('dialog');
                if (dlg) {
                    var dst = window.getComputedStyle(dlg);
                    var dlgVis = dst && dst.display !== 'none' && dst.visibility !== 'hidden' &&
                        (document.documentElement.clientWidth === 0 || dlg.getBoundingClientRect().width > 0);
                    if (dlgVis) {
                        var refreshBtn = null;
                        var dlgBtns = dlg.querySelectorAll('button, input[type="submit"], input[type="button"]');
                        for (var r = 0; r < dlgBtns.length; r++) {
                            if (!isVisEnabled(dlgBtns[r])) continue;
                            var rtxt = (dlgBtns[r].innerText || dlgBtns[r].textContent || dlgBtns[r].value || '').trim().toLowerCase();
                            if (rtxt.indexOf('refresh') !== -1) {
                                refreshBtn = dlgBtns[r];
                                break;
                            }
                        }
                        if (!refreshBtn) {
                            var byId = document.getElementById('j_idt159');
                            if (isVisEnabled(byId)) {
                                var btxt = (byId.innerText || byId.textContent || '').trim().toLowerCase();
                                if (btxt.indexOf('close') === -1 && btxt.indexOf('cancel') === -1) {
                                    refreshBtn = byId;
                                }
                            }
                        }
                        if (refreshBtn) {
                            refreshBtn.click();
                            return 'CLICKED_DIALOG_REFRESH';
                        }
                    }
                }
            }

            var btn = null;
            var buttons = document.querySelectorAll('#datatable_model_table button, button.ui-button');
            for (var i = 0; i < buttons.length; i++) {
                if (!isVisEnabled(buttons[i])) continue;
                var txt = (buttons[i].innerText || buttons[i].textContent || '').trim().toLowerCase();
                if (txt.indexOf('view activation status') !== -1) {
                    btn = buttons[i];
                    break;
                }
            }
            if (!btn) {
                var idBtn = document.getElementById('datatable_model_table:0:j_idt108');
                if (isVisEnabled(idBtn)) btn = idBtn;
            }
            if (!btn) return 'NO_BUTTON';
            btn.click();
            return 'CLICKED_VIEW';
        })();
    """.trimIndent()

    fun scrapeActivationStatusJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var cur = el;
                while (cur && cur !== document.documentElement) {
                    var st = window.getComputedStyle(cur);
                    if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                    cur = cur.parentElement;
                }
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }

            var panel = document.getElementById('activationPanel');
            var panelVis = isVis(panel);
            var tableRow = document.querySelector('#datatable_model_table_data tr');
            var cells = tableRow ? Array.from(tableRow.querySelectorAll('td')).map(function(td) {
                return (td.innerText || td.textContent || '').trim();
            }) : [];

            var checks = [];
            if (panelVis) {
                var rows = panel.querySelectorAll('.ui-grid-row.row-gap');
                rows.forEach(function(row) {
                    var box = row.querySelector('.status-box');
                    var name = box ? (box.innerText || box.textContent || '').trim() : '';
                    var hasCheck = !!row.querySelector('i.fa-check-circle, i.fa-check, .pi-check-circle, .pi-check');
                    var hasFail = !!row.querySelector('i.fa-times-circle, i.fa-times, i.fa-close, .pi-times-circle, .pi-times');
                    var passed = hasCheck && !hasFail;
                    var rawEl = row.querySelector('.raw-text');
                    var msgEl = row.querySelector('.ui-grid-col-4.time-text');
                    var timeEl = row.querySelector('.ui-grid-col-1.time-text');
                    checks.push({
                        name: name,
                        passed: passed,
                        rawPacket: rawEl ? (rawEl.innerText || rawEl.textContent || '').trim() : '',
                        message: msgEl ? (msgEl.innerText || msgEl.textContent || '').trim() : '',
                        timeOrValidity: timeEl ? (timeEl.innerText || timeEl.textContent || '').trim() : '',
                        fullRowText: (row.innerText || row.textContent || '').replace(/\s+/g, ' ').trim()
                    });
                });
            }

            var finalCheckboxes = document.querySelectorAll('#activationPanel input[type="checkbox"], #mainPnl .ui-chkbox input[type="checkbox"], #dialog input[type="checkbox"]');
            var finalInputs = document.querySelectorAll('#activationPanel input[type="text"], #activationPanel input[type="tel"], #mainPnl input[type="text"], #mainPnl input[type="tel"], #dialog input[type="text"], #dialog input[type="tel"]');
            var hasFinalForm = finalCheckboxes.length >= 2 || finalInputs.length >= 2;

            var selVeh = document.getElementById('reg1_input');
            var vehicleKey = selVeh ? (selVeh.value || '').split('|')[0] : '';
            var vehicleLabel = '';
            if (selVeh && selVeh.selectedIndex >= 0 && selVeh.options[selVeh.selectedIndex]) {
                vehicleLabel = (selVeh.options[selVeh.selectedIndex].text || '').trim();
            }

            return JSON.stringify({
                hasPanel: panelVis && checks.length > 0,
                vehicleKey: vehicleKey,
                vehicleLabel: vehicleLabel,
                deviceSrNo: cells.length > 5 ? (cells[1] || '') : '',
                imei: cells.length > 5 ? (cells[3] || '') : '',
                iccid: cells.length > 5 ? (cells[4] || '') : '',
                serviceProvider: cells.length > 5 ? (cells[5] || '') : '',
                tableCells: cells,
                checks: checks,
                hasFinalForm: hasFinalForm
            });
        })();
    """.trimIndent()

    /**
     * Step 1 of 7/7 final form: ticks visible, enabled consent checkboxes across #dialog / #activationPanel / #mainPnl
     * (excluding #datatable_model_table) so Kotlin can await any PrimeFaces AJAX before filling inputs.
     */
    fun tickFinalActivationCheckboxesJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            function inExcludedTable(el) {
                return !!(el && el.closest && el.closest('#datatable_model_table'));
            }

            var roots = [];
            var dlg = document.getElementById('dialog');
            if (dlg && isVis(dlg) && dlg.querySelector('input[type="checkbox"]')) {
                roots.push(dlg);
            } else {
                var act = document.getElementById('activationPanel');
                var main = document.getElementById('mainPnl');
                if (act) roots.push(act);
                if (main && main !== act) roots.push(main);
                if (roots.length === 0) roots.push(document);
            }

            var seen = [];
            var totalFound = 0;
            var tickedNow = 0;
            var totalChecked = 0;

            roots.forEach(function(root) {
                var pfBoxes = root.querySelectorAll('.ui-chkbox');
                pfBoxes.forEach(function(wrap) {
                    if (inExcludedTable(wrap)) return;
                    var cb = wrap.querySelector('input[type="checkbox"]');
                    var box = wrap.querySelector('.ui-chkbox-box');
                    if (!cb || seen.indexOf(cb) !== -1) return;
                    seen.push(cb);
                    if (cb.disabled || (box && (box.className || '').indexOf('ui-state-disabled') !== -1)) return;
                    if (!isVis(box || wrap)) return;

                    totalFound++;
                    if (!cb.checked) {
                        if (box) {
                            box.click();
                        } else {
                            cb.checked = true;
                            cb.dispatchEvent(new Event('change', { bubbles: true }));
                        }
                        tickedNow++;
                    }
                    if (cb.checked || (box && box.classList.contains('ui-state-active'))) {
                        totalChecked++;
                    }
                });

                root.querySelectorAll('input[type="checkbox"]').forEach(function(cb) {
                    if (inExcludedTable(cb) || seen.indexOf(cb) !== -1) return;
                    seen.push(cb);
                    if (cb.disabled || !isVis(cb)) return;
                    totalFound++;
                    if (!cb.checked) {
                        cb.click();
                        tickedNow++;
                    }
                    if (cb.checked) totalChecked++;
                });
            });

            return JSON.stringify({
                totalFound: totalFound,
                tickedNow: tickedNow,
                totalChecked: totalChecked
            });
        })();
    """.trimIndent()

    /**
     * Step 2 of 7/7 final form: fills Customer Name & Mobile without container-text cross-contamination.
     * Matches own attributes + safe label[for] map + type/maxlength BEFORE immediate single-input sibling.
     */
    fun fillFinalActivationInputsJs(customerName: String, customerMobile: String): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            function inExcludedTable(el) {
                return !!(el && el.closest && el.closest('#datatable_model_table'));
            }

            var labelMap = {};
            var allLabels = document.getElementsByTagName('label');
            for (var li = 0; li < allLabels.length; li++) {
                var lf = allLabels[li].htmlFor || allLabels[li].getAttribute('for') || '';
                if (lf) {
                    labelMap[lf] = (labelMap[lf] ? labelMap[lf] + ' ' : '') + (allLabels[li].innerText || allLabels[li].textContent || '');
                }
            }

            var roots = [];
            var dlg = document.getElementById('dialog');
            if (dlg && isVis(dlg) && dlg.querySelector('input[type="text"], input[type="tel"], input[type="number"]')) {
                roots.push(dlg);
            } else {
                var act = document.getElementById('activationPanel');
                var main = document.getElementById('mainPnl');
                if (act) roots.push(act);
                if (main && main !== act) roots.push(main);
                if (roots.length === 0) roots.push(document);
            }

            var textInputs = [];
            roots.forEach(function(root) {
                root.querySelectorAll('input[type="text"], input[type="tel"], input[type="number"], input:not([type])').forEach(function(el) {
                    if (textInputs.indexOf(el) !== -1) return;
                    if (inExcludedTable(el)) return;
                    if (el.disabled || el.readOnly || !isVis(el)) return;
                    if (el.id === 'reg_filter' || el.id === 'reg1_filter') return;
                    textInputs.push(el);
                });
            });

            function ownContext(el) {
                var parts = [
                    el.id || '',
                    el.name || '',
                    el.placeholder || '',
                    el.getAttribute('aria-label') || '',
                    (el.id && labelMap[el.id]) ? labelMap[el.id] : ''
                ];
                return parts.join(' ').toLowerCase();
            }

            function safeSiblingText(node) {
                if (!node) return '';
                if (node.querySelector && node.querySelector('input, select, textarea')) return '';
                return (node.innerText || node.textContent || '').trim();
            }

            function nearContext(el) {
                var parts = [];
                parts.push(safeSiblingText(el.previousElementSibling));
                var td = el.closest ? el.closest('td, .ui-grid-col-6, .ui-grid-col-4, .ui-grid-col-3, .ui-grid-col-2') : null;
                if (td) {
                    parts.push(safeSiblingText(td.previousElementSibling));
                } else if (el.parentElement) {
                    var parentInputs = el.parentElement.querySelectorAll('input[type="text"], input[type="tel"], input[type="number"], input:not([type])');
                    if (parentInputs.length === 1) {
                        parts.push(el.parentElement.innerText || '');
                    }
                    parts.push(safeSiblingText(el.parentElement.previousElementSibling));
                }
                return parts.join(' ').toLowerCase();
            }

            var hardSkipRe = /\b(captcha|imei|iccid|serial|srno|chassis|reg\s*no|filter|search)\b|captcha/i;
            var otpOnlyRe = /\b(enter\s*otp|verify\s*otp|otp\s*(?:code|no\.?|number|pin|val))\b/i;
            var otpWordRe = /otp/i;
            var mobileRe = /mobile|phone|contact|\bmob\b/i;
            var nameRe = /name|owner|customer|person|holder/i;

            function setVal(el, val) {
                el.focus();
                el.value = val;
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                var blurFired = false;
                var onBlurOnce = function() { blurFired = true; };
                el.addEventListener('blur', onBlurOnce);
                try { el.blur(); } catch (ignore) {}
                el.removeEventListener('blur', onBlurOnce);
                if (!blurFired) {
                    try {
                        el.dispatchEvent(new FocusEvent('blur', { bubbles: false }));
                        el.dispatchEvent(new FocusEvent('focusout', { bubbles: true }));
                    } catch (e) {
                        el.dispatchEvent(new Event('blur', { bubbles: false }));
                        el.dispatchEvent(new Event('focusout', { bubbles: true }));
                    }
                }
            }

            var cleanName = ${q(customerName.trim())};
            var cleanMobile = ${q(
                customerMobile.trim().replace(Regex("[^0-9]"), "").let { d ->
                    when {
                        d.length == 12 && d.startsWith("91") -> d.substring(2)
                        d.length == 11 && d.startsWith("0") -> d.substring(1)
                        else -> d
                    }
                }
            )};
            var nameFilled = false;
            var mobileFilled = false;
            var used = [];

            var meta = textInputs.map(function(el) {
                var own = ownContext(el);
                var near = nearContext(el);
                var isNumericType = el.type === 'tel' || el.type === 'number' || el.maxLength === 10;
                var hasMobileOrNameOwn = mobileRe.test(own) || nameRe.test(own);
                var hasMobileOrNameNear = mobileRe.test(near) || nameRe.test(near);
                var excluded = hardSkipRe.test(own) || hardSkipRe.test(near) ||
                    otpOnlyRe.test(own) || otpOnlyRe.test(near) ||
                    (otpWordRe.test(own) && !hasMobileOrNameOwn) ||
                    (otpWordRe.test(near) && !hasMobileOrNameNear && !hasMobileOrNameOwn);
                return { el: el, own: own, near: near, isNumericType: isNumericType, excluded: excluded };
            });

            // Pass 1: high-confidence own attributes / label[for] / tel-maxLength10
            meta.forEach(function(m) {
                if (m.excluded || used.indexOf(m.el) !== -1) return;
                if (!mobileFilled && cleanMobile.length > 0 && (mobileRe.test(m.own) || (m.isNumericType && !nameRe.test(m.own)))) {
                    setVal(m.el, cleanMobile);
                    mobileFilled = true;
                    used.push(m.el);
                } else if (!nameFilled && cleanName.length > 0 && nameRe.test(m.own) && !m.isNumericType) {
                    setVal(m.el, cleanName);
                    nameFilled = true;
                    used.push(m.el);
                }
            });

            // Pass 2: single-input sibling label fallback for any remaining field
            meta.forEach(function(m) {
                if (m.excluded || used.indexOf(m.el) !== -1) return;
                if (!mobileFilled && cleanMobile.length > 0 && mobileRe.test(m.near)) {
                    setVal(m.el, cleanMobile);
                    mobileFilled = true;
                    used.push(m.el);
                } else if (!nameFilled && cleanName.length > 0 && nameRe.test(m.near) && !m.isNumericType) {
                    setVal(m.el, cleanName);
                    nameFilled = true;
                    used.push(m.el);
                }
            });

            var scrollTarget = used.length > 0 ? used[used.length - 1] : (textInputs.length > 0 ? textInputs[textInputs.length - 1] : null);
            if (scrollTarget && typeof scrollTarget.scrollIntoView === 'function') {
                try {
                    scrollTarget.scrollIntoView({ behavior: 'smooth', block: 'center' });
                } catch (e1) {
                    try { scrollTarget.scrollIntoView(false); } catch (e2) {}
                }
            }

            return JSON.stringify({
                nameFilled: nameFilled,
                mobileFilled: mobileFilled,
                visibleInputCount: textInputs.length
            });
        })();
    """.trimIndent()

    // ==================== GPSBULL OTA PORTAL (React + Mantine Desktop & Mobile UI) ====================

    /**
     * Ensures Mantine v7 <Transition> modals, bottom drawers, and combobox dropdowns mount cleanly
     * even while gpsBullWebView is behind the Automate tab (View.INVISIBLE pauses Chromium's native
     * requestAnimationFrame). Races native rAF against a 32ms setTimeout fallback.
     */
    fun installGpsBullBackgroundRafFixJs(): String = """
        (function() {
            if (window.__vltdRafFix) return 'ALREADY_INSTALLED';
            window.__vltdRafFix = true;
            var origRaf = typeof window.requestAnimationFrame === 'function'
                ? window.requestAnimationFrame.bind(window)
                : null;
            var origCancel = typeof window.cancelAnimationFrame === 'function'
                ? window.cancelAnimationFrame.bind(window)
                : null;
            var seq = 1;
            var active = {};
            window.requestAnimationFrame = function(cb) {
                var id = seq++;
                var entry = { done: false, rafId: 0, timerId: 0 };
                active[id] = entry;
                function fire(ts) {
                    if (entry.done) return;
                    entry.done = true;
                    delete active[id];
                    if (entry.rafId && origCancel) {
                        try { origCancel(entry.rafId); } catch (ignore) {}
                    }
                    if (entry.timerId) {
                        clearTimeout(entry.timerId);
                    }
                    cb(typeof ts === 'number' ? ts : (window.performance ? performance.now() : Date.now()));
                }
                if (origRaf) {
                    try { entry.rafId = origRaf(fire); } catch (ignore) {}
                }
                entry.timerId = setTimeout(function() { fire(); }, 32);
                return id;
            };
            window.cancelAnimationFrame = function(id) {
                var entry = active[id];
                if (!entry) return;
                entry.done = true;
                delete active[id];
                if (entry.rafId && origCancel) {
                    try { origCancel(entry.rafId); } catch (ignore) {}
                }
                if (entry.timerId) {
                    clearTimeout(entry.timerId);
                }
            };
            return 'INSTALLED';
        })();
    """.trimIndent()

    /**
     * Switches between 'send' and 'recent' tabs on GPSBull's mobile SegmentedControl (no-op on desktop).
     */
    fun gpsBullSelectTabJs(tabValue: String): String = """
        (function() {
            var target = ${q(tabValue.trim().lowercase(Locale.ROOT))};
            var radio = document.querySelector('input[type="radio"][value="' + target + '"]');
            if (radio) {
                if (radio.checked) return 'ALREADY_ON_TAB';
                var lbl = radio.id ? document.querySelector('label[for="' + radio.id + '"]') : null;
                if (!lbl && radio.closest) lbl = radio.closest('label');
                if (lbl) lbl.click();
                else radio.click();
                return 'SWITCHED';
            }
            var labels = document.querySelectorAll('.mantine-SegmentedControl-label, [role="tab"]');
            for (var i = 0; i < labels.length; i++) {
                var txt = (labels[i].innerText || labels[i].textContent || '').trim().toLowerCase();
                if (txt === target || txt.indexOf(target + ' ') === 0 || txt.indexOf(target + '(') === 0) {
                    labels[i].click();
                    return 'SWITCHED';
                }
            }
            return 'NO_TABS';
        })();
    """.trimIndent()

    fun checkGpsBullStateJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var hasJwt = false;
            var jwtExpired = false;
            try {
                var rawJwt = localStorage.getItem('gpsbull_jwt');
                hasJwt = !!rawJwt;
                if (rawJwt && rawJwt.split('.').length >= 2) {
                    var payloadB64 = rawJwt.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
                    while (payloadB64.length % 4 !== 0) payloadB64 += '=';
                    var payload = JSON.parse(atob(payloadB64));
                    if (payload && typeof payload.exp === 'number') {
                        jwtExpired = (payload.exp * 1000) <= (Date.now() + 30000);
                    }
                }
            } catch (e) {}

            var imeiTa = document.querySelector('textarea[placeholder*="Paste IMEIs" i], textarea[placeholder*="IMEI" i]');
            var segSend = document.querySelector('input[type="radio"][value="send"]');
            var segRecent = document.querySelector('input[type="radio"][value="recent"]');
            var passInput = document.querySelector('input[type="password"]');
            var errorAlert = '';
            var alerts = document.querySelectorAll('[role="alert"], .mantine-Notification-root, .mantine-Alert-root');
            for (var i = 0; i < alerts.length; i++) {
                if (!isVis(alerts[i])) continue;
                var txt = (alerts[i].innerText || alerts[i].textContent || '').replace(/\s+/g, ' ').trim();
                if (txt && /unauthori|expired|invalid|failed|error|denied|forbidden|activation command was sent|wait a few minutes|before sending again/i.test(txt)) {
                    errorAlert = txt;
                    break;
                }
            }

            return JSON.stringify({
                hasJwt: hasJwt,
                jwtExpired: jwtExpired,
                hasSendPanel: isVis(imeiTa) || !!segSend,
                isMobileSegmented: !!(segSend && segRecent),
                hasLoginForm: isVis(passInput),
                errorAlert: errorAlert,
                origin: window.location.origin || '',
                url: window.location.href
            });
        })();
    """.trimIndent()

    /**
     * Clears an expired gpsbull_jwt from localStorage so reloading /ota/send cleanly triggers login.
     */
    fun gpsBullClearExpiredJwtJs(): String = """
        (function() {
            try { localStorage.removeItem('gpsbull_jwt'); } catch (e) {}
            return 'CLEARED';
        })();
    """.trimIndent()

    /**
     * Generic React/Mantine login helper using user's encrypted Settings credentials (never hardcoded).
     * Strictly asserts exact GPSBull origin before touching any input.
     */
    fun gpsBullAutoLoginJs(username: String, password: String): String = """
        (function() {
            if (window.location.origin !== ${q(VahanConstants.GPSBULL_ORIGIN)}) {
                return 'WRONG_ORIGIN';
            }
            function isVis(el) {
                if (!el || el.disabled) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }

            var passInput = document.querySelector('input[type="password"]');
            if (!isVis(passInput)) return 'NO_LOGIN_FORM';

            var scope = passInput.form || (passInput.closest ? passInput.closest('form') : null) || document;
            var userSelectors = [
                'input[name*="user" i]',
                'input[name*="email" i]',
                'input[placeholder*="user" i]',
                'input[placeholder*="email" i]',
                'input[placeholder*="id" i]',
                'input[type="email"]',
                'input[type="text"]'
            ];
            function findUserInputIn(root) {
                for (var s = 0; s < userSelectors.length; s++) {
                    var list = root.querySelectorAll(userSelectors[s]);
                    for (var i = 0; i < list.length; i++) {
                        if (list[i] !== passInput && isVis(list[i])) {
                            return list[i];
                        }
                    }
                }
                return null;
            }
            var userInput = findUserInputIn(scope);
            if (!userInput && scope !== document) {
                userInput = findUserInputIn(document);
            }
            if (!userInput) return 'NO_USER_INPUT';

            var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
            nativeSetter.call(userInput, ${q(username)});
            userInput.dispatchEvent(new Event('input', { bubbles: true }));
            userInput.dispatchEvent(new Event('change', { bubbles: true }));

            nativeSetter.call(passInput, ${q(password)});
            passInput.dispatchEvent(new Event('input', { bubbles: true }));
            passInput.dispatchEvent(new Event('change', { bubbles: true }));

            var submitBtn = scope.querySelector('button[type="submit"]') || document.querySelector('button[type="submit"]');
            if (!isVis(submitBtn)) {
                submitBtn = Array.from((scope || document).querySelectorAll('button')).find(function(b) {
                    if (!isVis(b)) return false;
                    var t = (b.innerText || '').trim().toLowerCase();
                    return t.indexOf('login') !== -1 || t.indexOf('sign in') !== -1;
                });
            }
            if (!submitBtn && scope !== document) {
                submitBtn = Array.from(document.querySelectorAll('button')).find(function(b) {
                    if (!isVis(b)) return false;
                    var t = (b.innerText || '').trim().toLowerCase();
                    return t.indexOf('login') !== -1 || t.indexOf('sign in') !== -1;
                });
            }
            if (!submitBtn) return 'NO_SUBMIT_BTN';
            submitBtn.click();
            return 'SUBMITTED';
        })();
    """.trimIndent()

    fun gpsBullFillImeiAndOpenCommandSetJs(imei: String): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            function findControlByLabel(re) {
                var labels = document.querySelectorAll('label, .mantine-InputWrapper-label');
                for (var i = 0; i < labels.length; i++) {
                    var txt = (labels[i].innerText || labels[i].textContent || '').replace(/\s+/g, ' ').trim();
                    if (!re.test(txt)) continue;
                    var htmlFor = labels[i].htmlFor || labels[i].getAttribute('for');
                    if (htmlFor) {
                        var byFor = document.getElementById(htmlFor);
                        if (byFor && isVis(byFor)) return byFor;
                    }
                    var wrap = labels[i].closest ? labels[i].closest('.mantine-InputWrapper-root, div') : labels[i].parentElement;
                    if (wrap) {
                        var ctrl = wrap.querySelector('button[aria-haspopup="dialog"], button.mantine-Input-input, input[placeholder], input[role="combobox"], button');
                        if (ctrl && isVis(ctrl)) return ctrl;
                    }
                }
                return null;
            }

            var ta = document.querySelector('textarea[placeholder*="Paste IMEIs" i], textarea[placeholder*="IMEI" i]');
            if (!ta || !isVis(ta)) return 'NO_IMEI_BOX';
            var nativeTaSetter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
            nativeTaSetter.call(ta, ${q(imei.trim())});
            ta.dispatchEvent(new Event('input', { bubbles: true }));
            ta.dispatchEvent(new Event('change', { bubbles: true }));

            var cmdCtrl = document.querySelector('input[placeholder*="Pick a saved set" i], input[placeholder*="command set" i]') ||
                findControlByLabel(/command\s*set/i);
            if (!cmdCtrl) {
                var btns = document.querySelectorAll('button[aria-haspopup="dialog"], button.mantine-Input-input');
                for (var b = 0; b < btns.length; b++) {
                    if (!isVis(btns[b])) continue;
                    var bt = (btns[b].innerText || btns[b].textContent || '').trim().toLowerCase();
                    if (bt.indexOf('pick a saved set') !== -1 ||
                        bt.indexOf('manual entry') !== -1 ||
                        bt.indexOf('vltd activation') !== -1 ||
                        bt.indexOf('loading') !== -1) {
                        cmdCtrl = btns[b];
                        break;
                    }
                }
            }
            if (!cmdCtrl) return 'NO_CMD_SET';
            if (cmdCtrl.disabled) return 'LOADING';

            var curVal = ((cmdCtrl.tagName === 'INPUT' ? cmdCtrl.value : (cmdCtrl.innerText || cmdCtrl.textContent)) || '')
                .trim().replace(/\s+/g, ' ').toLowerCase();
            if (curVal.indexOf('loading') !== -1) return 'LOADING';
            if (curVal === 'vltd activation' ||
                curVal.indexOf('vltd activation ') === 0 ||
                curVal.indexOf('vltd activation·') === 0 ||
                curVal.indexOf('vltd activation ·') === 0) {
                return 'ALREADY_VLTD_ACTIVATION';
            }
            try {
                cmdCtrl.scrollIntoView({ behavior: 'auto', block: 'center' });
            } catch (e1) {
                try { cmdCtrl.scrollIntoView(false); } catch (e2) {}
            }
            // Avoid accidentally closing an already-open visible combobox/modal on retry
            var openPopups = document.querySelectorAll('[role="listbox"], [data-combobox-dropdown], .mantine-Combobox-dropdown, [role="dialog"], .mantine-Drawer-content, .mantine-Modal-content');
            var alreadyExpanded = cmdCtrl.getAttribute('aria-expanded') === 'true' ||
                Array.from(openPopups).some(function(el) { return isVis(el); });
            if (!alreadyExpanded) {
                try { cmdCtrl.focus(); } catch (ignore) {}
                try {
                    if (typeof PointerEvent === 'function') {
                        cmdCtrl.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true }));
                    }
                    cmdCtrl.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                    if (typeof PointerEvent === 'function') {
                        cmdCtrl.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true }));
                    }
                    cmdCtrl.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                } catch (ignore) {}
                cmdCtrl.click();
                if (cmdCtrl.tagName === 'INPUT') {
                    try {
                        cmdCtrl.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true }));
                    } catch (ignore) {}
                }
            }
            return 'OPENED_CMD_SET';
        })();
    """.trimIndent()

    /**
     * Scrolls to & clicks an option inside Desktop Mantine [role="listbox"] / Combobox / Select /
     * Popover dropdowns, Mobile Mantine Modals / Drawers / Portals, or inline scrollable lists.
     * Tolerates transitioning opacity: 0 on background WebViews, waits past GPSBull's Td()
     * pointer-events tap-guard, auto-scrolls ScrollArea viewports, and falls back to modal Search.
     */
    fun gpsBullClickListboxOptionJs(
        optionValue: String,
        optionText: String,
        altText: String = "",
        dialogHint: String = ""
    ): String = """
        (function() {
            function isNotHidden(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (el.getAttribute('aria-hidden') === 'true') return false;
                return true;
            }
            function isContainerOpen(el) {
                if (!isNotHidden(el)) return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return (r.width > 0 && r.height > 0) || (el.scrollHeight > 0 && el.scrollWidth > 0);
            }
            function matchesText(txtLower, t1, t2) {
                if (!txtLower) return false;
                if (t1 && (txtLower === t1 ||
                    txtLower.indexOf(t1 + ' ') === 0 ||
                    txtLower.indexOf(t1 + '\u00b7') === 0 ||
                    txtLower.indexOf(t1 + ' \u00b7') === 0 ||
                    txtLower.indexOf(t1) !== -1)) {
                    return true;
                }
                if (t2 && (txtLower === t2 ||
                    txtLower.indexOf(t2 + ' ') === 0 ||
                    txtLower.indexOf(t2 + '\u00b7') === 0 ||
                    txtLower.indexOf(t2 + ' \u00b7') === 0 ||
                    txtLower.indexOf(t2) !== -1)) {
                    return true;
                }
                return false;
            }
            function scrollOptionIntoView(el) {
                try {
                    var parent = el.parentElement;
                    while (parent && parent !== document.body) {
                        var pst = window.getComputedStyle(parent);
                        var ov = (pst && (pst.overflowY || pst.overflow)) || '';
                        if ((parent.scrollHeight > parent.clientHeight + 2) &&
                            (ov.indexOf('auto') !== -1 || ov.indexOf('scroll') !== -1 ||
                             (parent.className && String(parent.className).indexOf('ScrollArea') !== -1))) {
                            var pRect = parent.getBoundingClientRect();
                            var eRect = el.getBoundingClientRect();
                            parent.scrollTop += (eRect.top - pRect.top) - Math.max(0, (parent.clientHeight - eRect.height) / 2);
                        }
                        parent = parent.parentElement;
                    }
                } catch (ignore) {}
                try {
                    el.scrollIntoView({ behavior: 'auto', block: 'center' });
                } catch (e1) {
                    try { el.scrollIntoView(false); } catch (e2) {}
                }
            }
            function fireClick(el) {
                scrollOptionIntoView(el);
                try {
                    if (typeof PointerEvent === 'function') {
                        el.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true }));
                    }
                    el.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                    if (typeof PointerEvent === 'function') {
                        el.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true }));
                    }
                    el.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                } catch (ignore) {}
                el.click();
            }

            var targetVal = ${q(optionValue.trim())};
            var targetTxt = ${q(optionText.trim().lowercase(Locale.ROOT))};
            var altTxt = ${q(altText.trim().lowercase(Locale.ROOT))};
            var dlgHint = ${q(dialogHint.trim().lowercase(Locale.ROOT))};

            // 1. Desktop & Mantine v7 Combobox / Select / Popover / Listbox dropdowns
            var lbSelectors = '[role="listbox"], [data-combobox-dropdown], .mantine-Combobox-dropdown, .mantine-Select-dropdown, .mantine-Popover-dropdown';
            var listboxes = document.querySelectorAll(lbSelectors);
            var visibleCount = 0;
            var scrollableAreas = [];
            for (var lbIdx = 0; lbIdx < listboxes.length; lbIdx++) {
                var lb = listboxes[lbIdx];
                if (!isContainerOpen(lb)) continue;
                visibleCount++;
                var opts = lb.querySelectorAll('[role="option"], [data-combobox-option], .mantine-Combobox-option, .mantine-Select-option, [role="menuitem"], button');
                for (var i = 0; i < opts.length; i++) {
                    var opt = opts[i];
                    if (opt.disabled || !isNotHidden(opt)) continue;
                    var val = (opt.getAttribute('value') || opt.getAttribute('data-value') || '').trim();
                    var txtLower = (opt.innerText || opt.textContent || '').trim().replace(/\s+/g, ' ').toLowerCase();
                    if ((targetVal && val === targetVal) || matchesText(txtLower, targetTxt, altTxt)) {
                        if (opt.getAttribute('aria-selected') === 'true' || opt.hasAttribute('data-combobox-selected')) {
                            try {
                                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
                                if (document.activeElement && document.activeElement.blur) document.activeElement.blur();
                            } catch (ignore) {}
                            return 'ALREADY_SELECTED';
                        }
                        fireClick(opt);
                        return 'SELECTED';
                    }
                }
                var vp = lb.querySelector('.mantine-ScrollArea-viewport') || lb;
                if (vp && vp.scrollHeight > vp.clientHeight + 4) scrollableAreas.push(vp);
            }

            // 2. Mobile Mantine Full-Screen Modal & Bottom Drawer & Portal pickers
            var rawDialogs = Array.from(document.querySelectorAll(
                '[role="dialog"], [data-modal-content], [data-drawer-content], .mantine-Drawer-content, .mantine-Modal-content, [data-portal] [role="presentation"]'
            ));
            var uniqueDialogs = [];
            for (var rIdx = 0; rIdx < rawDialogs.length; rIdx++) {
                if (uniqueDialogs.indexOf(rawDialogs[rIdx]) === -1 && isContainerOpen(rawDialogs[rIdx])) {
                    uniqueDialogs.push(rawDialogs[rIdx]);
                }
            }
            if (dlgHint && uniqueDialogs.length > 1) {
                uniqueDialogs.sort(function(a, b) {
                    var aLbl = ((a.getAttribute('aria-label') || '') + ' ' + (a.innerText || '').slice(0, 60)).toLowerCase();
                    var bLbl = ((b.getAttribute('aria-label') || '') + ' ' + (b.innerText || '').slice(0, 60)).toLowerCase();
                    var aHit = aLbl.indexOf(dlgHint) !== -1 ? 0 : 1;
                    var bHit = bLbl.indexOf(dlgHint) !== -1 ? 0 : 1;
                    return aHit - bHit;
                });
            }

            var sawAnimating = false;
            var searchInputToUse = null;
            for (var dIdx = 0; dIdx < uniqueDialogs.length; dIdx++) {
                var dlg = uniqueDialogs[dIdx];
                visibleCount++;
                var items = dlg.querySelectorAll(
                    '[role="option"], [data-combobox-option], .mantine-Combobox-option, .mantine-Select-option, ' +
                    'button, [role="button"], .mantine-UnstyledButton-root, [role="menuitem"], li'
                );
                for (var j = 0; j < items.length; j++) {
                    var it = items[j];
                    if (it.disabled || !isNotHidden(it)) continue;
                    var itVal = (it.getAttribute('value') || it.getAttribute('data-value') || '').trim();
                    var itTxt = (it.innerText || it.textContent || '').trim().replace(/\s+/g, ' ').toLowerCase();
                    if (!itTxt || itTxt === 'back' || itTxt === 'close') continue;
                    if ((targetVal && itVal === targetVal) ||
                        (matchesText(itTxt, targetTxt, altTxt) && itTxt.length <= Math.max(targetTxt.length, altTxt.length) + 48)) {
                        var itStyle = window.getComputedStyle(it);
                        if (itStyle && itStyle.pointerEvents === 'none') {
                            sawAnimating = true;
                            continue;
                        }
                        fireClick(it);
                        return 'SELECTED';
                    }
                }
                if (!searchInputToUse) {
                    var si = dlg.querySelector('input[aria-label*="Search" i], input[placeholder*="Search" i], input[type="search"]');
                    if (si && isNotHidden(si)) searchInputToUse = si;
                }
                var dvp = dlg.querySelector('.mantine-ScrollArea-viewport, .mantine-Modal-body, .mantine-Drawer-body') || dlg;
                if (dvp && dvp.scrollHeight > dvp.clientHeight + 4) scrollableAreas.push(dvp);
            }

            if (sawAnimating) return 'ANIMATING';

            // 3. Direct portal/document option scan (handles custom Mantine portals or inline scrollable lists)
            var looseOpts = document.querySelectorAll('[data-combobox-option], [role="option"], .mantine-Combobox-option, .mantine-Select-option');
            for (var k = 0; k < looseOpts.length; k++) {
                var lo = looseOpts[k];
                if (lo.disabled || !isNotHidden(lo)) continue;
                var loVal = (lo.getAttribute('value') || lo.getAttribute('data-value') || '').trim();
                var loTxt = (lo.innerText || lo.textContent || '').trim().replace(/\s+/g, ' ').toLowerCase();
                if ((targetVal && loVal === targetVal) || matchesText(loTxt, targetTxt, altTxt)) {
                    fireClick(lo);
                    return 'SELECTED';
                }
            }

            // 4. Mobile searchable modal fallback: type optionText into Search box so list filters down
            if (searchInputToUse && targetTxt) {
                var curSearch = (searchInputToUse.value || '').trim().toLowerCase();
                if (curSearch !== targetTxt) {
                    var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                    nativeSetter.call(searchInputToUse, ${q(optionText.trim())});
                    searchInputToUse.dispatchEvent(new Event('input', { bubbles: true }));
                    searchInputToUse.dispatchEvent(new Event('change', { bubbles: true }));
                    return 'FILTERED';
                }
            }

            // 5. Incremental scroll inside open ScrollArea / modal list for virtualized / below-the-fold options
            for (var sIdx = 0; sIdx < scrollableAreas.length; sIdx++) {
                var area = scrollableAreas[sIdx];
                var maxScroll = area.scrollHeight - area.clientHeight;
                if (area.scrollTop < maxScroll - 4) {
                    area.scrollTop = Math.min(maxScroll, area.scrollTop + 260);
                    return 'SCROLLED';
                }
            }

            return visibleCount === 0 ? 'NO_VISIBLE_LISTBOX' : 'OPTION_NOT_FOUND';
        })();
    """.trimIndent()

    fun gpsBullOpenStateSelectJs(targetState: String, altState: String = ""): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var t1 = ${q(targetState.trim().lowercase(Locale.ROOT))};
            var t2 = ${q(altState.trim().lowercase(Locale.ROOT))};

            var stateCtrl = document.querySelector('input[placeholder*="Select state" i]');
            if (!stateCtrl || !isVis(stateCtrl)) {
                var labels = document.querySelectorAll('label, .mantine-InputWrapper-label');
                for (var i = 0; i < labels.length; i++) {
                    var ltxt = (labels[i].innerText || labels[i].textContent || '').replace(/\s+/g, ' ').trim();
                    if (!/^\s*state\b/i.test(ltxt)) continue;
                    var htmlFor = labels[i].htmlFor || labels[i].getAttribute('for');
                    if (htmlFor) {
                        var byFor = document.getElementById(htmlFor);
                        if (byFor && isVis(byFor)) { stateCtrl = byFor; break; }
                    }
                    var wrap = labels[i].closest ? labels[i].closest('.mantine-InputWrapper-root, div') : labels[i].parentElement;
                    if (wrap) {
                        var c = wrap.querySelector('button[aria-haspopup="dialog"], button.mantine-Input-input, input, button');
                        if (c && isVis(c)) { stateCtrl = c; break; }
                    }
                }
            }
            if (!stateCtrl || !isVis(stateCtrl)) {
                var btns = document.querySelectorAll('button[aria-haspopup="dialog"], button.mantine-Input-input');
                for (var b = 0; b < btns.length; b++) {
                    if (!isVis(btns[b])) continue;
                    var bt = (btns[b].innerText || btns[b].textContent || '').trim().toLowerCase();
                    if (bt.indexOf('select state') !== -1 || bt === t1 || (t2 && bt === t2)) {
                        stateCtrl = btns[b];
                        break;
                    }
                }
            }
            if (!stateCtrl || !isVis(stateCtrl)) return 'NO_STATE_INPUT';

            var cur = ((stateCtrl.tagName === 'INPUT' ? stateCtrl.value : (stateCtrl.innerText || stateCtrl.textContent)) || '')
                .trim().toLowerCase();
            if (cur === t1 || (t2 && cur === t2)) {
                return 'ALREADY_SELECTED';
            }
            try {
                stateCtrl.scrollIntoView({ behavior: 'auto', block: 'center' });
            } catch (e1) {
                try { stateCtrl.scrollIntoView(false); } catch (e2) {}
            }
            var openPopups = document.querySelectorAll('[role="listbox"], [data-combobox-dropdown], .mantine-Combobox-dropdown, [role="dialog"], .mantine-Drawer-content, .mantine-Modal-content');
            var alreadyExpanded = stateCtrl.getAttribute('aria-expanded') === 'true' ||
                Array.from(openPopups).some(function(el) { return isVis(el); });
            if (!alreadyExpanded) {
                try { stateCtrl.focus(); } catch (ignore) {}
                try {
                    if (typeof PointerEvent === 'function') {
                        stateCtrl.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true }));
                    }
                    stateCtrl.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                    if (typeof PointerEvent === 'function') {
                        stateCtrl.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, cancelable: true }));
                    }
                    stateCtrl.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                } catch (ignore) {}
                stateCtrl.click();
                if (stateCtrl.tagName === 'INPUT') {
                    try {
                        stateCtrl.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true }));
                    } catch (ignore) {}
                }
            }
            return 'OPENED_STATE';
        })();
    """.trimIndent()

    fun gpsBullFillUniqueCodeJs(code6: String): String = """
        (function() {
            function isVis(el) {
                if (!el || el.disabled || el.readOnly) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var candidates = document.querySelectorAll('input[placeholder*="6-digit" i], input[maxlength="6"]');
            var codeInput = null;
            for (var i = 0; i < candidates.length; i++) {
                if (isVis(candidates[i])) {
                    codeInput = candidates[i];
                    break;
                }
            }
            if (!codeInput) return 'NO_CODE_INPUT';
            var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
            nativeSetter.call(codeInput, ${q(code6.trim())});
            codeInput.dispatchEvent(new Event('input', { bubbles: true }));
            codeInput.dispatchEvent(new Event('change', { bubbles: true }));
            return 'FILLED';
        })();
    """.trimIndent()

    /**
     * Verifies React 18 committed state after filling the 6-digit code:
     * button enabled, exact "Send to 1 device" target, and command preview contains code6.
     */
    fun gpsBullVerifySendReadyJs(code6: String): String = """
        (function() {
            var sendBtn = Array.from(document.querySelectorAll('button')).find(function(b) {
                return /send to \d+ device/i.test((b.innerText || '').trim());
            });
            var btnText = sendBtn ? (sendBtn.innerText || '').trim() : '';
            var countMatch = btnText.match(/send to (\d+) device/i);
            var deviceCount = countMatch ? parseInt(countMatch[1], 10) : 0;
            var disabled = sendBtn ? !!sendBtn.disabled : true;

            var readonlyCmd = document.querySelector('input[readonly][style*="monospace" i], textarea[readonly]');
            var preview = readonlyCmd ? (readonlyCmd.value || '') : '';
            var targetCode = ${q(code6.trim())};
            var codeInPreview = preview === '' || preview.indexOf(targetCode) !== -1;

            return JSON.stringify({
                ready: !disabled && deviceCount === 1 && codeInPreview,
                buttonText: btnText,
                deviceCount: deviceCount,
                buttonDisabled: disabled,
                preview: preview,
                codeInPreview: codeInPreview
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
            try { window.dispatchEvent(new Event('focus')); } catch (ignore) {}
            var btn = Array.from(document.querySelectorAll('button')).find(function(b) {
                var txt = (b.innerText || b.textContent || '').trim().toLowerCase();
                var aria = (b.getAttribute('aria-label') || b.getAttribute('title') || '').trim().toLowerCase();
                return txt === 'refresh' || aria.indexOf('refresh') !== -1;
            });
            if (btn && !btn.disabled) {
                btn.click();
                return 'CLICKED';
            }
            return btn ? 'BUSY' : 'REFETCH_SIGNALLED';
        })();
    """.trimIndent()

    /**
     * Snapshots existing Recent Commands across BOTH desktop tables AND mobile card lists (dc)
     * BEFORE clicking Send to Device, so polling ignores pre-existing completed/failed rows.
     */
    fun gpsBullSnapshotRecentCommandsJs(imei: String, code6: String): String = """
        (function() {
            function stripVolatileTime(s) {
                return String(s || '')
                    .replace(/\b(?:just\s*now|a\s+few\s+seconds?\s+ago|\d+\s*(?:sec(?:ond)?s?|min(?:ute)?s?|hr?s?|hours?|days?|[smhd])\s*ago)\b/gi, '')
                    .replace(/\s+/g, ' ')
                    .trim();
            }
            var targetImei = ${q(imei.trim())};
            var targetCode = ${q(code6.trim())};
            var whenKeys = [];
            var loaded = false;

            var table = document.querySelector('.mantine-datatable-table, table');
            if (table) {
                var cols = { when: 0, imei: 1, cmd: 2, status: 3, ack: 5 };
                var ths = table.querySelectorAll('thead th');
                for (var hIdx = 0; hIdx < ths.length; hIdx++) {
                    var h = (ths[hIdx].innerText || ths[hIdx].textContent || '').trim().toLowerCase();
                    if (/when|time|date|created/.test(h)) cols.when = hIdx;
                    else if (/imei|device/.test(h)) cols.imei = hIdx;
                    else if (/command|cmd|payload/.test(h)) cols.cmd = hIdx;
                    else if (/status|state/.test(h)) cols.status = hIdx;
                    else if (/ack|resp|reply|result/.test(h)) cols.ack = hIdx;
                }
                var rows = table.querySelectorAll('tbody tr');
                loaded = rows.length > 0 || !document.querySelector('.mantine-Loader-root, .mantine-Skeleton-root');
                for (var i = 0; i < rows.length; i++) {
                    var cells = Array.from(rows[i].querySelectorAll('td')).map(function(td) {
                        return (td.innerText || td.textContent || '').trim();
                    });
                    if (cells.length <= Math.max(cols.imei, cols.cmd, cols.status)) continue;
                    var rowImei = cells[cols.imei] || '';
                    var rowCmd = cells[cols.cmd] || '';
                    if (rowImei.indexOf(targetImei) !== -1 && (targetCode === '' || rowCmd.indexOf(targetCode) !== -1)) {
                        var whenVal = stripVolatileTime(cells[cols.when] || '');
                        whenKeys.push(whenVal + '|' + rowImei + '|' + rowCmd);
                    }
                }
            } else {
                // Mobile card layout (dc cards under Recent tab)
                var hasLoader = !!document.querySelector('.mantine-Loader-root, .mantine-Skeleton-root');
                var allEls = Array.from(document.querySelectorAll('button, [role="button"], .mantine-Paper-root, .mantine-Card-root, div'));
                var anyCommandCard = false;
                function isMatchingCard(el) {
                    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                    if (!txt || txt.length > 480) return false;
                    if (/\b(queued|sent|completed|failed|retries)\b/i.test(txt) && /\d{15}/.test(txt)) {
                        anyCommandCard = true;
                    }
                    if (txt.indexOf(targetImei) === -1) return false;
                    if (targetCode !== '' && txt.indexOf(targetCode) === -1) return false;
                    if (!/\b(queued|sent|completed|failed|retries)\b/i.test(txt)) return false;
                    return !(el.querySelector && el.querySelectorAll('div, span').length > 40);
                }
                var candidates = allEls.filter(isMatchingCard);
                var seenCards = [];
                for (var c = 0; c < candidates.length; c++) {
                    var el = candidates[c];
                    var hasMatchingChild = candidates.some(function(other) {
                        return other !== el && el.contains(other);
                    });
                    if (hasMatchingChild) continue;
                    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                    if (seenCards.indexOf(txt) === -1) {
                        seenCards.push(txt);
                        whenKeys.push(stripVolatileTime(txt).slice(0, 120));
                    }
                }
                var bodyText = (document.body ? (document.body.innerText || document.body.textContent || '') : '').toLowerCase();
                var hasEmptyNotice = bodyText.indexOf('no commands') !== -1 || bodyText.indexOf('no recent') !== -1;
                loaded = !hasLoader && (anyCommandCard || hasEmptyNotice || whenKeys.length > 0);
            }
            return JSON.stringify({
                loaded: loaded,
                matchCount: whenKeys.length,
                whenKeys: whenKeys
            });
        })();
    """.trimIndent()

    /**
     * Reads ONLY a newly created Recent Commands row/card (compared against preSnapshotJson)
     * across BOTH desktop tables AND mobile cards (`dc`: `completed` + `aria-label="Ack OK"` / `ACK ✓` / `\bOK\b`).
     */
    fun gpsBullReadNewRecentCommandStatusJs(
        imei: String,
        code6: String,
        preSnapshotJson: String
    ): String = """
        (function() {
            function stripVolatileTime(s) {
                return String(s || '')
                    .replace(/\b(?:just\s*now|a\s+few\s+seconds?\s+ago|\d+\s*(?:sec(?:ond)?s?|min(?:ute)?s?|hr?s?|hours?|days?|[smhd])\s*ago)\b/gi, '')
                    .replace(/\s+/g, ' ')
                    .trim();
            }
            function hasRelativeTime(s) {
                return /\b(?:just\s*now|a\s+few\s+seconds?\s+ago|\d+\s*(?:sec(?:ond)?s?|min(?:ute)?s?|hr?s?|hours?|days?|[smhd])\s*ago)\b/i.test(String(s || ''));
            }
            function isFreshRelativeTime(s) {
                var t = String(s || '').toLowerCase();
                if (/\b(?:just\s*now|a\s+few\s+seconds?\s+ago)\b/.test(t)) return true;
                var m = t.match(/\b(\d+)\s*(?:s|sec(?:ond)?s?)\s*ago\b/);
                return !!(m && parseInt(m[1], 10) <= 20);
            }

            var preCount = 0;
            var preKeys = {};
            try {
                var snap = JSON.parse(${q(preSnapshotJson)});
                preCount = snap.matchCount || 0;
                (snap.whenKeys || []).forEach(function(k) {
                    preKeys[k] = true;
                    preKeys[stripVolatileTime(k)] = true;
                });
            } catch (e) {}

            var targetImei = ${q(imei.trim())};
            var targetCode = ${q(code6.trim())};
            var matches = [];

            var table = document.querySelector('.mantine-datatable-table, table');
            if (table) {
                var cols = { when: 0, imei: 1, cmd: 2, status: 3, ack: 5 };
                var ths = table.querySelectorAll('thead th');
                for (var hIdx = 0; hIdx < ths.length; hIdx++) {
                    var h = (ths[hIdx].innerText || ths[hIdx].textContent || '').trim().toLowerCase();
                    if (/when|time|date|created/.test(h)) cols.when = hIdx;
                    else if (/imei|device/.test(h)) cols.imei = hIdx;
                    else if (/command|cmd|payload/.test(h)) cols.cmd = hIdx;
                    else if (/status|state/.test(h)) cols.status = hIdx;
                    else if (/ack|resp|reply|result/.test(h)) cols.ack = hIdx;
                }
                var rows = table.querySelectorAll('tbody tr');
                for (var i = 0; i < rows.length; i++) {
                    var cells = Array.from(rows[i].querySelectorAll('td')).map(function(td) {
                        return (td.innerText || td.textContent || '').trim();
                    });
                    if (cells.length <= Math.max(cols.imei, cols.cmd, cols.status)) continue;
                    var rowImei = cells[cols.imei] || '';
                    var rowCmd = cells[cols.cmd] || '';
                    if (rowImei.indexOf(targetImei) !== -1 && (targetCode === '' || rowCmd.indexOf(targetCode) !== -1)) {
                        var rowWhen = cells[cols.when] || '';
                        var rowStatus = (cells[cols.status] || '').toLowerCase();
                        var rowAck = (cells.length > cols.ack ? cells[cols.ack] : '') || '';
                        matches.push({
                            when: rowWhen,
                            imei: rowImei,
                            command: rowCmd,
                            status: rowStatus,
                            ackText: rowAck.trim(),
                            ackOkAria: !!rows[i].querySelector('[aria-label="Ack OK"]'),
                            nackAria: !!rows[i].querySelector('[aria-label="NACK"]'),
                            rawTimeSource: rowWhen,
                            key: stripVolatileTime(rowWhen) + '|' + rowImei + '|' + rowCmd
                        });
                    }
                }
            } else {
                // Mobile card layout (dc cards under Recent tab)
                var allEls = Array.from(document.querySelectorAll('button, [role="button"], .mantine-Paper-root, .mantine-Card-root, div'));
                function isMatchingCard(el) {
                    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                    if (!txt || txt.length > 480) return false;
                    if (txt.indexOf(targetImei) === -1) return false;
                    if (targetCode !== '' && txt.indexOf(targetCode) === -1) return false;
                    if (!/\b(queued|sent|completed|failed|retries)\b/i.test(txt)) return false;
                    return !(el.querySelector && el.querySelectorAll('div, span').length > 40);
                }
                var candidates = allEls.filter(isMatchingCard);
                var seenCards = [];
                for (var c = 0; c < candidates.length; c++) {
                    var el = candidates[c];
                    var hasMatchingChild = candidates.some(function(other) {
                        return other !== el && el.contains(other);
                    });
                    if (hasMatchingChild) continue;
                    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                    if (seenCards.indexOf(txt) !== -1) continue;
                    seenCards.push(txt);
                    var lower = txt.toLowerCase();
                    var stVal = lower.indexOf('completed') !== -1 ? 'completed' :
                        (lower.indexOf('fail') !== -1 ? 'failed' :
                            (lower.indexOf('sent') !== -1 ? 'sent' : 'queued'));
                    matches.push({
                        when: '',
                        imei: targetImei,
                        command: targetCode,
                        status: stVal,
                        ackText: txt,
                        ackOkAria: !!el.querySelector('[aria-label="Ack OK"]'),
                        nackAria: !!el.querySelector('[aria-label="NACK"]'),
                        rawTimeSource: txt,
                        key: stripVolatileTime(txt).slice(0, 120)
                    });
                }
            }

            var picked = null;
            if (matches.length > preCount) {
                picked = matches[0];
            } else {
                for (var m = 0; m < matches.length; m++) {
                    var cand = matches[m];
                    if (!preKeys[cand.key] && (!hasRelativeTime(cand.rawTimeSource) || isFreshRelativeTime(cand.rawTimeSource))) {
                        picked = cand;
                        break;
                    }
                }
            }

            if (!picked) {
                return JSON.stringify({ found: false, foundNew: false, totalMatches: matches.length });
            }

            var okRe = /\bOK\b/i;
            var ackTickRe = /\back\s*\u2713/i;
            var ackCrossRe = /\back\s*\u2717/i;
            var ackTick = !!picked.ackOkAria || ackTickRe.test(picked.ackText);
            var ackCross = !!picked.nackAria || ackCrossRe.test(picked.ackText);
            var badAckRe = /\b(NOT\s*OK|NOK|NACK|FAIL(?:ED)?|ERROR|INVALID|DENIED|TIMEOUT)\b/i;
            var isOk = picked.status.indexOf('completed') !== -1 &&
                !ackCross &&
                (ackTick || okRe.test(picked.ackText)) &&
                !badAckRe.test(picked.ackText);
            var isFailed = picked.status.indexOf('fail') !== -1 ||
                picked.status.indexOf('error') !== -1 ||
                (picked.status.indexOf('completed') !== -1 && (ackCross || badAckRe.test(picked.ackText)));

            return JSON.stringify({
                found: true,
                foundNew: true,
                when: picked.when,
                imei: picked.imei,
                command: picked.command,
                status: picked.status,
                ackText: picked.ackText,
                isOk: isOk,
                isFailed: isFailed
            });
        })();
    """.trimIndent()

    /**
     * Checks whether GPSBull Remote Access (/ota/remote) is mounted, login is required,
     * or JWT has expired.
     */
    fun checkGpsBullRemoteStateJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var hasJwt = false;
            var jwtExpired = false;
            try {
                var rawJwt = localStorage.getItem('gpsbull_jwt');
                hasJwt = !!rawJwt;
                if (rawJwt && rawJwt.split('.').length >= 2) {
                    var payloadB64 = rawJwt.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
                    while (payloadB64.length % 4 !== 0) payloadB64 += '=';
                    var payload = JSON.parse(atob(payloadB64));
                    if (payload && typeof payload.exp === 'number') {
                        jwtExpired = (payload.exp * 1000) <= (Date.now() + 30000);
                    }
                }
            } catch (e) {}

            var findInput = document.querySelector('input[placeholder*="IMEI, UID" i], input[placeholder*="IMEI" i]');
            var hasActionBtn = Array.from(document.querySelectorAll('button')).some(function(b) {
                if (!isVis(b)) return false;
                var t = (b.innerText || b.textContent || '').trim().toLowerCase();
                return t === 'connect' || t === 'disconnect';
            });
            var bodyTxt = (document.body ? (document.body.innerText || document.body.textContent || '') : '');
            var hasRemoteCopy = /signalr|live console|find a device/i.test(bodyTxt);
            var passInput = document.querySelector('input[type="password"]');
            var errorAlert = '';
            var alerts = document.querySelectorAll('[role="alert"], .mantine-Notification-root, .mantine-Alert-root');
            for (var i = 0; i < alerts.length; i++) {
                if (!isVis(alerts[i])) continue;
                var txt = (alerts[i].innerText || alerts[i].textContent || '').replace(/\s+/g, ' ').trim();
                if (txt && /unauthori|expired|invalid|failed|error|denied|forbidden|not allowed/i.test(txt)) {
                    errorAlert = txt;
                    break;
                }
            }

            return JSON.stringify({
                hasJwt: hasJwt,
                jwtExpired: jwtExpired,
                hasRemotePanel: isVis(findInput) || (hasActionBtn && hasRemoteCopy),
                hasLoginForm: isVis(passInput),
                errorAlert: errorAlert,
                origin: window.location.origin || '',
                url: window.location.href || ''
            });
        })();
    """.trimIndent()

    /**
     * Fills the 15-digit IMEI into GPSBull Remote Access ("Find a device" / "IMEI, UID or dealer…")
     * and clicks Connect to start the live SignalR GETLIVE probe & Live Console stream.
     * Works identically on desktop (>= 768px) and mobile (< 768px PhoneActionBar).
     */
    fun gpsBullRemoteFillImeiAndConnectJs(imei: String): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var targetImei = ${q(imei.trim())};
            var allBtns = Array.from(document.querySelectorAll('button'));
            var disconnectBtn = allBtns.find(function(b) {
                return isVis(b) && (b.innerText || b.textContent || '').trim().toLowerCase() === 'disconnect';
            });
            if (disconnectBtn) {
                var pageTxt = (document.body ? (document.body.innerText || document.body.textContent || '') : '');
                if (pageTxt.indexOf(targetImei) !== -1) {
                    return 'ALREADY_CONNECTED';
                }
                if (!disconnectBtn.disabled) {
                    disconnectBtn.click();
                    return 'DISCONNECTED_OTHER';
                }
            }

            var input = document.querySelector('input[placeholder*="IMEI, UID" i], input[placeholder*="IMEI" i]');
            if (!input || !isVis(input)) {
                var labels = document.querySelectorAll('label, .mantine-InputWrapper-label');
                for (var i = 0; i < labels.length; i++) {
                    var ltxt = (labels[i].innerText || labels[i].textContent || '').trim().toLowerCase();
                    if (ltxt.indexOf('find a device') === -1) continue;
                    var htmlFor = labels[i].htmlFor || labels[i].getAttribute('for');
                    if (htmlFor) {
                        var byFor = document.getElementById(htmlFor);
                        if (byFor && isVis(byFor)) { input = byFor; break; }
                    }
                    var wrap = labels[i].closest ? labels[i].closest('.mantine-InputWrapper-root, div') : labels[i].parentElement;
                    if (wrap) {
                        var cand = wrap.querySelector('input');
                        if (cand && isVis(cand)) { input = cand; break; }
                    }
                }
            }
            if (!input || !isVis(input)) return 'NO_IMEI_INPUT';
            if (input.disabled) return 'ALREADY_CONNECTED';

            if ((input.value || '').trim() !== targetImei) {
                var nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                nativeSetter.call(input, targetImei);
                input.dispatchEvent(new Event('input', { bubbles: true }));
                input.dispatchEvent(new Event('change', { bubbles: true }));
            }

            var connectBtn = Array.from(document.querySelectorAll('button')).find(function(b) {
                return isVis(b) && (b.innerText || b.textContent || '').trim().toLowerCase() === 'connect';
            });
            if (!connectBtn) return 'NO_CONNECT_BTN';
            if (connectBtn.disabled) {
                // If Connect waits for a search row selection, click matching device row if present
                var rows = document.querySelectorAll('button.mantine-UnstyledButton-root');
                for (var r = 0; r < rows.length; r++) {
                    if (!isVis(rows[r]) || rows[r].disabled) continue;
                    var rt = (rows[r].innerText || rows[r].textContent || '');
                    if (rt.indexOf(targetImei) !== -1) {
                        rows[r].click();
                        return 'SELECTED_DEVICE';
                    }
                }
                return 'CONNECT_DISABLED';
            }

            try {
                connectBtn.scrollIntoView({ behavior: 'auto', block: 'center' });
            } catch (e1) {
                try { connectBtn.scrollIntoView(false); } catch (e2) {}
            }
            connectBtn.click();
            return 'CLICKED_CONNECT';
        })();
    """.trimIndent()

    /**
     * Reads live device connection status & Live Console OK state on GPSBull /ota/remote.
     * Detects:
     * - SignalR indicator ("Connected — device live" vs "Connecting…" / "Probing device" vs "appears offline")
     * - Live Console header dot badge ("live" | "connecting" | "reconnecting" | "error" | "idle")
     * - Live Console log lines ("← OK", "Device is live — console ready.", raw OK reply, or "← ERR")
     */
    fun gpsBullRemoteReadStatusJs(imei: String): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var targetImei = ${q(imei.trim())};
            var jwtExpired = false;
            try {
                var rawJwt = localStorage.getItem('gpsbull_jwt');
                if (rawJwt && rawJwt.split('.').length >= 2) {
                    var payloadB64 = rawJwt.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
                    while (payloadB64.length % 4 !== 0) payloadB64 += '=';
                    var payload = JSON.parse(atob(payloadB64));
                    if (payload && typeof payload.exp === 'number') {
                        jwtExpired = (payload.exp * 1000) <= (Date.now() + 30000);
                    }
                }
            } catch (e) {}

            var hasLoginForm = isVis(document.querySelector('input[type="password"]'));
            var bodyTxt = (document.body ? (document.body.innerText || document.body.textContent || '') : '')
                .replace(/\s+/g, ' ').trim();
            var bodyLower = bodyTxt.toLowerCase();

            var consoleBadge = '';
            var badges = document.querySelectorAll('.mantine-Badge-root[data-variant="dot"] .mantine-Badge-label, .mantine-Badge-root[data-variant="dot"]');
            for (var b = 0; b < badges.length; b++) {
                if (!isVis(badges[b])) continue;
                var bt = (badges[b].innerText || badges[b].textContent || '').trim().toLowerCase();
                if (bt === 'live' || bt === 'connecting' || bt === 'reconnecting' || bt === 'error' || bt === 'idle') {
                    consoleBadge = bt;
                    break;
                }
            }

            var consoleMatchesImei = false;
            var allPs = document.querySelectorAll('p, div');
            for (var p = 0; p < allPs.length; p++) {
                var pt = (allPs[p].innerText || allPs[p].textContent || '').trim();
                if (pt.length <= 64 && /live\s*console/i.test(pt) && pt.indexOf(targetImei) !== -1) {
                    consoleMatchesImei = true;
                    break;
                }
            }

            // Scan Live Console log entries (← OK, "Device is live — console ready.", reply OK, ← ERR)
            var hasConsoleOk = false;
            var hasConsoleErr = false;
            var lastLogLine = '';
            var badAckRe = /\b(NOT\s*OK|NOK|NACK|FAIL(?:ED)?|ERROR|ERR|INVALID|DENIED|TIMEOUT)\b/i;
            var logContainers = document.querySelectorAll('.mantine-ScrollArea-viewport, div[style*="0f172a"], div[style*="rgb(15, 23, 42)"]');
            for (var lc = 0; lc < logContainers.length; lc++) {
                var cont = logContainers[lc];
                var bg = '';
                try { bg = window.getComputedStyle(cont).backgroundColor || ''; } catch (ignore) {}
                var parentBg = '';
                try { parentBg = cont.parentElement ? (window.getComputedStyle(cont.parentElement).backgroundColor || '') : ''; } catch (ignore) {}
                var isDarkConsole = bg.indexOf('15, 23, 42') !== -1 || parentBg.indexOf('15, 23, 42') !== -1 ||
                    (cont.getAttribute('style') || '').indexOf('0f172a') !== -1;
                if (!isDarkConsole) continue;
                var rows = cont.querySelectorAll('div[style*="flex"], div');
                for (var r = 0; r < rows.length; r++) {
                    var spans = rows[r].querySelectorAll(':scope > span');
                    if (spans.length < 2) continue;
                    var msg = (spans[spans.length - 1].innerText || spans[spans.length - 1].textContent || '').replace(/\s+/g, ' ').trim();
                    if (!msg) continue;
                    lastLogLine = msg;
                    if (/\u2190\s*ok\b/i.test(msg) || /device\s+is\s+live/i.test(msg) ||
                        (/\bok\b/i.test(msg) && !badAckRe.test(msg) && msg.indexOf('\u2192') !== 0)) {
                        hasConsoleOk = true;
                    }
                    if (/\u2190\s*err\b/i.test(msg)) {
                        hasConsoleErr = true;
                    }
                }
            }
            if (!hasConsoleOk && (/\u2190\s*ok\b/i.test(bodyTxt) || /device\s+is\s+live\s*[\u2014\-]\s*console\s+ready/i.test(bodyLower))) {
                hasConsoleOk = true;
            }

            var isConnectedLive = /connected\s*[\u2014\-]\s*device\s+live/i.test(bodyLower) || consoleBadge === 'live';
            var isProbing = !isConnectedLive && (
                consoleBadge === 'connecting' ||
                consoleBadge === 'reconnecting' ||
                /connecting to server|probing device|joining device channel|sending getlive probe|reconnecting/i.test(bodyLower)
            );

            var errorAlert = '';
            var alerts = document.querySelectorAll('[role="alert"], .mantine-Notification-root, .mantine-Alert-root');
            for (var a = 0; a < alerts.length; a++) {
                if (!isVis(alerts[a])) continue;
                var at = (alerts[a].innerText || alerts[a].textContent || '').replace(/\s+/g, ' ').trim();
                if (at && /unauthori|expired|invalid|failed|error|denied|forbidden|not allowed/i.test(at)) {
                    errorAlert = at.slice(0, 180);
                    break;
                }
            }

            // Only treat as "Not allowed" when NOT actively connecting/probing/live AND an actual error banner/state reports it
            var notAllowedRe = /not allowed\s*[\u2014\-]\s*you can connect only|allocated\s*\/\s*sold to you/i;
            var isNotAllowed = !isProbing && !isConnectedLive && (
                (errorAlert !== '' && /not allowed|allocated\s*\/\s*sold to you|forbidden/i.test(errorAlert)) ||
                (consoleBadge === 'error' && (notAllowedRe.test(bodyLower) || /forbidden/i.test(bodyLower))) ||
                notAllowedRe.test(bodyLower)
            );

            var isOfflineError = !isNotAllowed && !isProbing && !isConnectedLive && (
                /did not answer the live probe|appears offline|connection closed|session ended by server/i.test(bodyLower) ||
                consoleBadge === 'error'
            );

            var allBtns = Array.from(document.querySelectorAll('button'));
            var hasDisconnectBtn = allBtns.some(function(b) {
                return isVis(b) && (b.innerText || b.textContent || '').trim().toLowerCase() === 'disconnect';
            });
            var hasConnectBtn = allBtns.some(function(b) {
                return isVis(b) && (b.innerText || b.textContent || '').trim().toLowerCase() === 'connect';
            });

            var statusDetail = '';
            var mStatus = bodyTxt.match(/(?:Connected\s*[\u2014\-]\s*device\s+live|Device did not answer[^.\u2026\n]{0,100}|Not allowed[^.\u2026\n]{0,100}|Probing device[^.\u2026\n]{0,80}|Connecting to server[^.\u2026\n]{0,80}|Connection closed|Not connected)/i);
            if (mStatus && mStatus[0]) statusDetail = mStatus[0].trim();

            var onlineAndOk = !hasLoginForm && !jwtExpired && !isNotAllowed && !isOfflineError &&
                ((isConnectedLive && (hasConsoleOk || !hasConsoleErr)) || (consoleBadge === 'live' && hasConsoleOk));

            return JSON.stringify({
                onlineAndOk: onlineAndOk,
                isConnectedLive: isConnectedLive,
                hasConsoleOk: hasConsoleOk,
                hasConsoleErr: hasConsoleErr,
                isProbing: isProbing,
                isOfflineError: isOfflineError,
                isNotAllowed: isNotAllowed,
                consoleBadge: consoleBadge,
                consoleMatchesImei: consoleMatchesImei,
                hasDisconnectBtn: hasDisconnectBtn,
                hasConnectBtn: hasConnectBtn,
                statusDetail: statusDetail,
                lastLogLine: lastLogLine,
                hasLoginForm: hasLoginForm,
                jwtExpired: jwtExpired,
                errorAlert: errorAlert
            });
        })();
    """.trimIndent()

    /**
     * Cleanly clicks Disconnect on GPSBull /ota/remote so no orphan SignalR device session lingers.
     */
    fun gpsBullRemoteDisconnectJs(): String = """
        (function() {
            function isVis(el) {
                if (!el) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var btn = Array.from(document.querySelectorAll('button')).find(function(b) {
                return isVis(b) && !b.disabled && (b.innerText || b.textContent || '').trim().toLowerCase() === 'disconnect';
            });
            if (!btn) return 'NOT_CONNECTED';
            btn.click();
            return 'CLICKED_DISCONNECT';
        })();
    """.trimIndent()

    // ==================== WORKFLOW 3: RECEIPT DOWNLOAD & LETTER UPLOAD ====================

    /**
     * Installs window.open AND window.print hooks on fitmentReceipt.xhtml to capture both
     * popup certificate URLs and HTML window.print() Fitment Receipts cleanly.
     */
    fun installReceiptInterceptorJs(): String = """
        (function() {
            if (window.__vltdReceiptHooked) return 'ALREADY_HOOKED';
            window.__vltdReceiptHooked = true;
            var origOpen = window.open;
            window.open = function(url, name, specs) {
                try {
                    if (url && String(url).trim() !== '' && String(url).trim().toLowerCase() !== 'about:blank' &&
                        window.AndroidBridge && window.AndroidBridge.onReceiptPopupUrl) {
                        var absUrl = new URL(String(url), window.location.href).href;
                        window.AndroidBridge.onReceiptPopupUrl(absUrl);
                    }
                } catch (e) {}
                return origOpen ? origOpen.apply(window, arguments) : null;
            };
            var origPrint = window.print;
            window.print = function() {
                try {
                    if (window.AndroidBridge && window.AndroidBridge.onReceiptPrintRequested) {
                        window.AndroidBridge.onReceiptPrintRequested(window.location.href);
                    }
                } catch (e) {}
                if (origPrint) {
                    try { return origPrint.apply(window, arguments); } catch (ignore) {}
                }
            };
            return 'HOOKED';
        })();
    """.trimIndent()

    /**
     * Detects whether Vahan rendered a printable HTML Fitment Receipt / Certificate on the current
     * page (either navigated to a certificate view or opened a print dialog), while strictly
     * rejecting error/warning dialogs that mention "fitment" or "certificate".
     */
    fun checkPrintableReceiptPageJs(): String = """
        (function() {
            var url = (window.location.href || '').toLowerCase();
            var onSearchForm = url.indexOf('fitmentreceipt.xhtml') !== -1 && !!document.getElementById('kitserial');
            var bodyTxt = (document.body ? (document.body.innerText || document.body.textContent || '') : '')
                .replace(/\s+/g, ' ').trim();
            var looksErrorText = /\b(not\s+found|no\s+record(?:s)?|no\s+data|invalid|expired|unsuccessful|rejected|session\s+expired|access\s+denied|something\s+went\s+wrong|unable\s+to\s+find|failed\s+to)\b/i;
            var hasCertKeywords = /fitment\s*(certificate|receipt)|vehicle\s*location\s*tracking\s*device|certificate\s*no|vltd\s*serial/i;
            var hasCertDetail = /\b(imei|iccid|chassis|engine|serial\s*no|reg(?:istration)?\s*no|fitment\s*date|validity)\b/i;
            var looksReceipt = hasCertKeywords.test(bodyTxt) &&
                bodyTxt.length > 200 &&
                (hasCertDetail.test(bodyTxt) || !looksErrorText.test(bodyTxt));
            var hasPrintDialog = false;
            var dlgs = document.querySelectorAll('.ui-dialog');
            for (var i = 0; i < dlgs.length; i++) {
                var dlg = dlgs[i];
                var st = window.getComputedStyle(dlg);
                if (!st || st.display === 'none' || st.visibility === 'hidden') continue;
                if (dlg.id === 'primefacesmessagedlg' || dlg.id === 'ajaxStatusPanel') continue;
                if (dlg.querySelector('.ui-messages-error, .ui-messages-fatal, .ui-messages-warn, .ui-messages-error-icon, .ui-messages-warn-icon, .ui-icon-alert')) {
                    continue;
                }
                var dt = (dlg.innerText || dlg.textContent || '').replace(/\s+/g, ' ').trim();
                var dLow = dt.toLowerCase();
                if (dt.length < 40) continue;
                if (looksErrorText.test(dt) && !hasCertDetail.test(dt)) continue;
                if ((dLow.indexOf('fitment') !== -1 || dLow.indexOf('certificate') !== -1 || dLow.indexOf('print') !== -1) &&
                    (hasCertDetail.test(dt) || dLow.indexOf('fitment certificate') !== -1 || dLow.indexOf('fitment receipt') !== -1)) {
                    hasPrintDialog = true;
                    break;
                }
            }
            return JSON.stringify({
                isPrintableHtml: (!onSearchForm && looksReceipt) || hasPrintDialog,
                onSearchForm: onSearchForm,
                url: window.location.href || ''
            });
        })();
    """.trimIndent()

    /**
     * Temporarily formats the receipt page at full desktop A4 width (794px), snapshots QR <canvas>
     * elements into crisp <img> tags so Android WebView.draw() never drops canvas layers, and
     * CSS-scales the complete certificate cleanly inside the WebView's actual viewport
     * (window.innerWidth x window.innerHeight) so ZERO edges are ever clipped on mobile!
     * Restores all original styles & canvas elements when hideChrome = false.
     */
    fun toggleReceiptPrintCssJs(hideChrome: Boolean): String = """
        (function() {
            var styleId = 'vltd-receipt-print-clean';
            var backdropId = 'vltd-receipt-print-backdrop';
            var existing = document.getElementById(styleId);
            var backdrop = document.getElementById(backdropId);
            var container = document.querySelector('.container') ||
                document.querySelector('.ui-grid') ||
                document.body;

            if (${if (hideChrome) "true" else "false"}) {
                if (!backdrop && document.body) {
                    backdrop = document.createElement('div');
                    backdrop.id = backdropId;
                    backdrop.setAttribute('style', 'position:fixed;inset:0;background:#ffffff;z-index:2147482998;pointer-events:none;');
                    document.body.appendChild(backdrop);
                }

                // Snapshot QR <canvas> into crisp <img> so PdfDocument/WebView.draw() always renders it
                try {
                    var canvases = (container || document).querySelectorAll('canvas');
                    for (var c = 0; c < canvases.length; c++) {
                        var cv = canvases[c];
                        if (cv.getAttribute('data-vltd-qr-snap') === '1') continue;
                        var dataUrl = cv.toDataURL('image/png');
                        if (dataUrl && dataUrl.indexOf('data:image/png') === 0) {
                            var img = document.createElement('img');
                            img.className = 'vltd-qr-snapshot';
                            img.src = dataUrl;
                            img.width = cv.width || 100;
                            img.height = cv.height || 100;
                            img.setAttribute('style', 'display:inline-block !important;width:' + (cv.width || 100) + 'px !important;height:' + (cv.height || 100) + 'px !important;visibility:visible !important;');
                            cv.setAttribute('data-vltd-qr-snap', '1');
                            cv.setAttribute('data-vltd-prev-display', cv.style.display || '');
                            cv.style.setProperty('display', 'none', 'important');
                            if (cv.parentNode) cv.parentNode.insertBefore(img, cv.nextSibling);
                        }
                    }
                } catch (ignore) {}

                if (!existing) {
                    var st = document.createElement('style');
                    st.id = styleId;
                    st.textContent =
                        'html, body { background: #fff !important; color: #000 !important; margin: 0 !important; padding: 0 !important; overflow: hidden !important; } ' +
                        '.navbar, .ui-menubar, .printbutton-display-none, #j_idt75, #j_idt76, button, input[type="button"], input[type="submit"], .no-print, .ui-blockui, #ajaxStatusPanel { display: none !important; } ' +
                        '.container { width: 794px !important; min-width: 794px !important; max-width: none !important; padding: 14px 20px !important; box-sizing: border-box !important; background: #fff !important; } ' +
                        '.container .ui-grid, .container .ui-grid-responsive, .container .datatable-panel, .container .table-width-four { width: 100% !important; max-width: none !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-row, .container .ui-panelgrid .ui-grid-row { display: flex !important; flex-direction: row !important; flex-wrap: wrap !important; width: 100% !important; } ' +
                        '.container .ui-grid-responsive [class*="ui-grid-col-"] { float: none !important; box-sizing: border-box !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-1 { width: 8.3333% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-2 { width: 16.6667% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-3 { width: 25% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-4 { width: 33.3333% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-5 { width: 41.6667% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-6 { width: 50% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-7 { width: 58.3333% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-8 { width: 66.6667% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-9 { width: 75% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-10 { width: 83.3333% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-11 { width: 91.6667% !important; } ' +
                        '.container .ui-grid-responsive .ui-grid-col-12 { width: 100% !important; } ' +
                        '.container * { color: #000 !important; border-color: #000 !important; box-shadow: none !important; text-shadow: none !important; font-size: 14.5px !important; line-height: 1.42 !important; } ' +
                        '.container .header-main { font-size: 21px !important; line-height: 1.25 !important; border-bottom: 1.5px solid #000 !important; margin: 0 auto 8px !important; padding-bottom: 4px !important; } ' +
                        '.container h3 { font-size: 15.5px !important; margin: 4px 0 10px !important; } ' +
                        '.container .ui-widget-content { border-color: #000 !important; background: #fff !important; } ' +
                        '.container .vltd-qr-snapshot, .container img { display: inline-block !important; visibility: visible !important; }';
                    (document.head || document.documentElement).appendChild(st);
                }

                if (!window.__vltdSavedScroll) {
                    window.__vltdSavedScroll = { x: window.scrollX || 0, y: window.scrollY || 0 };
                }
                try { window.scrollTo(0, 0); } catch (ignore) {}

                // Scale the complete 794px desktop certificate to fit 100% inside the visible WebView viewport
                if (container) {
                    if (!container.hasAttribute('data-vltd-prev-style')) {
                        container.setAttribute('data-vltd-prev-style', container.getAttribute('style') || '');
                    }
                    container.style.setProperty('position', 'fixed', 'important');
                    container.style.setProperty('left', '0px', 'important');
                    container.style.setProperty('top', '0px', 'important');
                    container.style.setProperty('margin', '0', 'important');
                    container.style.setProperty('width', '794px', 'important');
                    container.style.setProperty('max-width', 'none', 'important');
                    container.style.setProperty('transform', 'none', 'important');
                    container.style.setProperty('z-index', '2147482999', 'important');

                    // Force synchronous layout at full 794px desktop width before computing fit scale
                    var rawW = Math.max(container.scrollWidth || 0, container.offsetWidth || 0, 794);
                    var rawH = Math.max(container.scrollHeight || 0, container.offsetHeight || 0, 420);
                    var iw = window.innerWidth || (document.documentElement ? document.documentElement.clientWidth : 0) || 360;
                    var ih = window.innerHeight || (document.documentElement ? document.documentElement.clientHeight : 0) || 500;
                    var vvW = (window.visualViewport && window.visualViewport.width > 50) ? window.visualViewport.width : iw;
                    var vvH = (window.visualViewport && window.visualViewport.height > 50) ? window.visualViewport.height : ih;
                    var vpW = Math.max(Math.min(iw, vvW), 200);
                    var vpH = Math.max(Math.min(ih, vvH), 240);
                    var pad = 4;
                    var fitScale = Math.min((vpW - pad * 2) / rawW, (vpH - pad * 2) / rawH, 1.0);
                    if (!isFinite(fitScale) || fitScale <= 0.05) fitScale = 0.4;

                    container.style.setProperty('left', pad + 'px', 'important');
                    container.style.setProperty('top', pad + 'px', 'important');
                    container.style.setProperty('width', rawW + 'px', 'important');
                    container.style.setProperty('transform-origin', '0 0', 'important');
                    container.style.setProperty('transform', 'scale(' + fitScale + ')', 'important');
                    void container.offsetHeight;
                    window.__vltdPrintFit = { rawW: rawW, rawH: rawH, vpW: vpW, vpH: vpH, fitScale: fitScale };
                }
            } else {
                if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
                if (backdrop && backdrop.parentNode) backdrop.parentNode.removeChild(backdrop);
                if (container && container.hasAttribute('data-vltd-prev-style')) {
                    var prev = container.getAttribute('data-vltd-prev-style') || '';
                    if (prev) container.setAttribute('style', prev);
                    else container.removeAttribute('style');
                    container.removeAttribute('data-vltd-prev-style');
                }
                try {
                    document.querySelectorAll('img.vltd-qr-snapshot').forEach(function(img) {
                        if (img.parentNode) img.parentNode.removeChild(img);
                    });
                    document.querySelectorAll('canvas[data-vltd-qr-snap="1"]').forEach(function(cv) {
                        var pd = cv.getAttribute('data-vltd-prev-display') || '';
                        if (pd) cv.style.display = pd;
                        else cv.style.removeProperty('display');
                        cv.removeAttribute('data-vltd-prev-display');
                        cv.removeAttribute('data-vltd-qr-snap');
                    });
                } catch (ignore) {}
                if (window.__vltdSavedScroll) {
                    try { window.scrollTo(window.__vltdSavedScroll.x || 0, window.__vltdSavedScroll.y || 0); } catch (ignore) {}
                    delete window.__vltdSavedScroll;
                }
                delete window.__vltdPrintFit;
            }
            return 'OK';
        })();
    """.trimIndent()

    /**
     * Measures the scaled receipt container bounding box inside the WebView viewport (in CSS px)
     * plus visible viewport dimensions and any detected chassis/registration ID for filename fallback.
     */
    fun measureDesktopReceiptJs(): String = """
        (function() {
            var target = document.querySelector('.container') ||
                document.querySelector('.ui-grid') ||
                document.body;
            var iw = window.innerWidth || (document.documentElement ? document.documentElement.clientWidth : 0) || 360;
            var ih = window.innerHeight || (document.documentElement ? document.documentElement.clientHeight : 0) || 500;
            var vvW = (window.visualViewport && window.visualViewport.width > 50) ? window.visualViewport.width : iw;
            var vvH = (window.visualViewport && window.visualViewport.height > 50) ? window.visualViewport.height : ih;
            var vpW = Math.max(Math.min(iw, vvW), 200);
            var vpH = Math.max(Math.min(ih, vvH), 240);
            var dpr = window.devicePixelRatio || 1;
            var r = target ? target.getBoundingClientRect() : null;
            var txt = (target ? (target.innerText || target.textContent || '') : '').replace(/\s+/g, ' ');
            var vehHint = '';
            var m = txt.match(/(?:registration\s*no\.?\s*\/\s*chassis\s*no\.?|chassis\s*no\.?|reg(?:istration)?\s*no\.?)\s*[:\-]\s*([A-Z0-9]{6,25})/i) ||
                txt.match(/Endorsement\s+of\s+VLTD\s+Serial\s+no\s*[:\-]?\s*[A-Z0-9]+\s+in\s+the\s+vehicle[^:]*[:\-]\s*([A-Z0-9]{6,25})/i) ||
                txt.match(/(?:chassis\s*no\.?|registration\s*no\.?)\s+([A-Z0-9]{8,25})/i);
            if (m && m[1] && /\d/.test(m[1])) vehHint = m[1].toUpperCase();

            if (!r || r.width < 40 || r.height < 40) {
                return JSON.stringify({ left: 0, top: 0, right: vpW, bottom: vpH, vpW: vpW, vpH: vpH, dpr: dpr, vehicleHint: vehHint });
            }
            var left = Math.max(0, Math.floor(r.left - 2));
            var top = Math.max(0, Math.floor(r.top - 2));
            var right = Math.min(vpW, Math.ceil(r.right + 2));
            var bottom = Math.min(vpH, Math.ceil(r.bottom + 2));
            return JSON.stringify({
                left: left,
                top: top,
                right: right > left + 20 ? right : vpW,
                bottom: bottom > top + 20 ? bottom : vpH,
                vpW: vpW,
                vpH: vpH,
                dpr: dpr,
                vehicleHint: vehHint
            });
        })();
    """.trimIndent()

    fun fillReceiptAndClickPrintJs(vehicleNo: String): String {
        val cleanVeh = vehicleNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        return """
            (function() {
                function isVisEnabled(el) {
                    if (!el || el.disabled) return false;
                    if ((el.className || '').indexOf('ui-state-disabled') !== -1) return false;
                    var st = window.getComputedStyle(el);
                    if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                    if (document.documentElement.clientWidth === 0) return true;
                    var r = el.getBoundingClientRect();
                    return r.width > 0 && r.height > 0;
                }
                var input = document.getElementById('kitserial');
                if (!input) return 'NO_INPUT';
                input.focus();
                input.value = ${q(cleanVeh)};
                input.dispatchEvent(new Event('input', { bubbles: true }));
                input.dispatchEvent(new Event('change', { bubbles: true }));
                var blurFired = false;
                var onBlurOnce = function() { blurFired = true; };
                input.addEventListener('blur', onBlurOnce);
                try { input.blur(); } catch (ignore) {}
                input.removeEventListener('blur', onBlurOnce);
                if (!blurFired) {
                    try {
                        input.dispatchEvent(new FocusEvent('blur', { bubbles: false }));
                        input.dispatchEvent(new FocusEvent('focusout', { bubbles: true }));
                    } catch (e) {
                        input.dispatchEvent(new Event('blur', { bubbles: false }));
                        input.dispatchEvent(new Event('focusout', { bubbles: true }));
                    }
                }

                var btn = document.getElementById('j_idt83');
                var btnLabel = btn ? (btn.innerText || btn.textContent || btn.value || '').trim().toLowerCase() : '';
                if (!isVisEnabled(btn) || btnLabel !== 'print') {
                    btn = null;
                    var buttons = document.querySelectorAll('#mainPanel button, button.ui-button, input[type="submit"], input[type="button"]');
                    for (var i = 0; i < buttons.length; i++) {
                        if (!isVisEnabled(buttons[i])) continue;
                        var txt = (buttons[i].innerText || buttons[i].textContent || buttons[i].value || '').trim().toLowerCase();
                        if (txt === 'print' || txt === 'print receipt' || txt === 'print certificate') {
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
    }

    /**
     * Returns a JSON array of all candidate embedded PDF URLs currently on the page
     * so callers can snapshot pre-existing elements before clicking Print.
     */
    fun listEmbeddedPdfUrlsJs(): String = """
        (function() {
            var selectors = [
                'iframe[src*="Servlet"]',
                'iframe[src*="dynamiccontent" i]',
                'iframe[src*="pdf" i]',
                'iframe[src*="report" i]',
                'iframe[src*="receipt" i]',
                'iframe[src*="fitment" i]',
                'iframe[src*="print" i]',
                'embed[src]',
                'object[data]',
                'a[href*="dynamiccontent" i]',
                'a[download][href]'
            ];
            var curNoHash = (window.location.href || '').split('#')[0];
            var out = [];
            var nodes = document.querySelectorAll(selectors.join(', '));
            for (var i = 0; i < nodes.length; i++) {
                var el = nodes[i];
                var tag = (el.tagName || '').toLowerCase();
                var raw = (el.getAttribute('src') || el.getAttribute('data') || el.getAttribute('href') || '').trim();
                if (!raw || raw.toLowerCase() === 'about:blank' || raw.toLowerCase().indexOf('javascript:') === 0) continue;
                if (raw.indexOf('docUrl=&') !== -1) continue;
                var abs = raw;
                try { abs = new URL(raw, window.location.href).href; } catch (e) {}
                var absNoHash = abs.split('#')[0];
                if (absNoHash === curNoHash) continue;
                if (tag === 'a' && !el.hasAttribute('download')) {
                    var lowAbs = absNoHash.toLowerCase();
                    if (lowAbs.indexOf('dynamiccontent') === -1 && lowAbs.indexOf('pfdrid') === -1) continue;
                }
                if (out.indexOf(abs) === -1) out.push(abs);
            }
            return JSON.stringify(out);
        })();
    """.trimIndent()

    /**
     * Finds embedded PDF URLs across iframes (including PrimeFaces <p:media> dynamiccontent),
     * embed/object tags, and download links, resolving relative URLs cleanly and skipping
     * pre-existing URLs passed in [excludeUrlsJson].
     */
    fun findEmbeddedPdfUrlJs(excludeUrlsJson: String = "[]"): String = """
        (function() {
            var excluded = [];
            try {
                var parsed = JSON.parse(${q(excludeUrlsJson)});
                if (Array.isArray(parsed)) excluded = parsed;
            } catch (ignore) {}
            var selectors = [
                'iframe[src*="Servlet"]',
                'iframe[src*="dynamiccontent" i]',
                'iframe[src*="pdf" i]',
                'iframe[src*="report" i]',
                'iframe[src*="receipt" i]',
                'iframe[src*="fitment" i]',
                'iframe[src*="print" i]',
                'embed[src]',
                'object[data]',
                'a[href*="dynamiccontent" i]',
                'a[download][href]'
            ];
            var curNoHash = (window.location.href || '').split('#')[0];
            var nodes = document.querySelectorAll(selectors.join(', '));
            for (var i = 0; i < nodes.length; i++) {
                var el = nodes[i];
                var tag = (el.tagName || '').toLowerCase();
                var raw = (el.getAttribute('src') || el.getAttribute('data') || el.getAttribute('href') || '').trim();
                if (!raw || raw.toLowerCase() === 'about:blank' || raw.toLowerCase().indexOf('javascript:') === 0) continue;
                if (raw.indexOf('docUrl=&') !== -1) continue;
                var abs = raw;
                try { abs = new URL(raw, window.location.href).href; } catch (e) {}
                var absNoHash = abs.split('#')[0];
                if (absNoHash === curNoHash) continue;
                if (excluded.indexOf(abs) !== -1) continue;
                if (tag === 'a' && !el.hasAttribute('download')) {
                    var lowAbs = absNoHash.toLowerCase();
                    if (lowAbs.indexOf('dynamiccontent') === -1 && lowAbs.indexOf('pfdrid') === -1) continue;
                }
                return abs;
            }
            return '';
        })();
    """.trimIndent()

    /**
     * Captures a receipt PDF via in-page JS fetch for:
     * 1) data:application/pdf;base64,... URLs
     * 2) blob:... URLs
     * 3) PrimeFaces <p:fileDownload> / JSF form POST (when urlOrEmpty is blank or ends in .xhtml)
     * Verifies %PDF magic bytes & 15 MB cap, then streams 24 KB-aligned base64 chunks to AndroidBridge.
     */
    fun fetchReceiptPdfViaInPagePostOrBlobJs(
        urlOrEmpty: String,
        vehicleNo: String,
        transferId: String
    ): String {
        val cleanVeh = vehicleNo.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        return """
            (function() {
                if (!window.AndroidBridge || !window.AndroidBridge.onReceiptChunkStart ||
                    !window.AndroidBridge.onReceiptChunk || !window.AndroidBridge.onReceiptChunkEnd) {
                    return 'NO_BRIDGE';
                }
                var tid = ${q(transferId)};
                var url = ${q(urlOrEmpty.trim())};
                var maxBytes = 15 * 1024 * 1024;
                var maxBase64Chars = Math.ceil((maxBytes * 4) / 3) + 64;
                var expectedOrigin = ${q(VahanConstants.VAHAN_ORIGIN)};

                function fail(msg) {
                    try { window.AndroidBridge.onReceiptChunkEnd(tid, false, String(msg || 'ERROR')); } catch (ignore) {}
                }

                function hasPdfMagicBytes(bytes) {
                    if (!bytes || bytes.length < 5) return false;
                    var offset = 0;
                    if (bytes.length >= 3 && bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF) {
                        offset = 3;
                    }
                    while (offset < bytes.length && offset < 32) {
                        var b = bytes[offset];
                        if (b === 0x20 || b === 0x09 || b === 0x0A || b === 0x0D) {
                            offset++;
                        } else {
                            break;
                        }
                    }
                    if (bytes.length - offset < 5) return false;
                    return bytes[offset] === 0x25 && bytes[offset + 1] === 0x50 &&
                        bytes[offset + 2] === 0x44 && bytes[offset + 3] === 0x46 &&
                        bytes[offset + 4] === 0x2D;
                }

                function fetchWithTimeout(targetUrl, options, timeoutMs) {
                    if (typeof AbortController === 'function') {
                        var ctrl = new AbortController();
                        var opts = {};
                        var keys = Object.keys(options || {});
                        for (var k = 0; k < keys.length; k++) opts[keys[k]] = options[keys[k]];
                        opts.signal = ctrl.signal;
                        var timer = setTimeout(function() {
                            try { ctrl.abort(); } catch (ignore) {}
                        }, timeoutMs);
                        return fetch(targetUrl, opts).then(function(resp) {
                            clearTimeout(timer);
                            return resp;
                        }, function(err) {
                            clearTimeout(timer);
                            throw err;
                        });
                    }
                    return fetch(targetUrl, options);
                }

                function streamBuffer(buf) {
                    try {
                        var bytes = new Uint8Array(buf);
                        if (!hasPdfMagicBytes(bytes)) {
                            fail('NOT_PDF');
                            return;
                        }
                        if (bytes.length > maxBytes) {
                            fail('PDF_TOO_LARGE');
                            return;
                        }
                        window.AndroidBridge.onReceiptChunkStart(tid);
                        // 24576 bytes is divisible by 3 -> 32768-char clean Base64 chunks, stack-safe on API 24+
                        var sliceSize = 24576;
                        for (var off = 0; off < bytes.length; off += sliceSize) {
                            var end = Math.min(off + sliceSize, bytes.length);
                            var bin = '';
                            for (var sub = off; sub < end; sub += 8192) {
                                var subEnd = Math.min(sub + 8192, end);
                                bin += String.fromCharCode.apply(null, bytes.subarray(sub, subEnd));
                            }
                            window.AndroidBridge.onReceiptChunk(tid, btoa(bin));
                        }
                        window.AndroidBridge.onReceiptChunkEnd(tid, true, '');
                    } catch (e) {
                        fail(e);
                    }
                }

                function makeNonRetryableError(msg) {
                    var err = new Error(String(msg || 'ERROR'));
                    err.noRetry = true;
                    return err;
                }

                function assertSameExpectedOrigin(resp) {
                    if (resp && resp.type === 'opaqueredirect') {
                        throw makeNonRetryableError('UNTRUSTED_REDIRECT');
                    }
                    if (resp && resp.url) {
                        try {
                            if (new URL(resp.url).origin.toLowerCase() !== expectedOrigin.toLowerCase()) {
                                throw makeNonRetryableError('UNTRUSTED_REDIRECT');
                            }
                        } catch (e) {
                            if (e && e.noRetry) throw e;
                        }
                    }
                }

                if (url.toLowerCase().indexOf('data:') === 0) {
                    try {
                        if (!/^data:application\/pdf(?:;[^,]*)?;base64,/i.test(url)) {
                            fail('INVALID_DATA_URL');
                            return 'STARTED';
                        }
                        var comma = url.indexOf(',');
                        if (comma === -1) { fail('INVALID_DATA_URL'); return 'STARTED'; }
                        var b64 = url.slice(comma + 1).replace(/\s+/g, '');
                        if (!b64.length) { fail('EMPTY_DATA_URL'); return 'STARTED'; }
                        if (b64.length > maxBase64Chars) { fail('PDF_TOO_LARGE'); return 'STARTED'; }
                        var headLen = Math.min(b64.length, 64);
                        headLen = headLen - (headLen % 4);
                        if (headLen < 8) { fail('NOT_PDF'); return 'STARTED'; }
                        var headBin = atob(b64.slice(0, headLen));
                        var headBytes = new Uint8Array(headBin.length);
                        for (var h = 0; h < headBin.length; h++) headBytes[h] = headBin.charCodeAt(h);
                        if (!hasPdfMagicBytes(headBytes)) { fail('NOT_PDF'); return 'STARTED'; }

                        window.AndroidBridge.onReceiptChunkStart(tid);
                        for (var i = 0; i < b64.length; i += 65536) {
                            window.AndroidBridge.onReceiptChunk(tid, b64.slice(i, i + 65536));
                        }
                        window.AndroidBridge.onReceiptChunkEnd(tid, true, '');
                    } catch (e) { fail(e); }
                    return 'STARTED';
                }

                if (url.toLowerCase().indexOf('blob:') === 0) {
                    if (url.toLowerCase().indexOf('blob:' + expectedOrigin.toLowerCase() + '/') !== 0) {
                        fail('UNTRUSTED_BLOB_URL');
                        return 'STARTED';
                    }
                    fetchWithTimeout(url, {}, 15000).then(function(r) {
                        if (!r.ok) throw makeNonRetryableError('HTTP ' + r.status);
                        return r.arrayBuffer();
                    }).then(streamBuffer).catch(fail);
                    return 'STARTED';
                }

                // JSF / PrimeFaces <p:fileDownload> form POST replay
                try {
                    var input = document.getElementById('kitserial');
                    var form = (input && input.form) || document.forms[0];
                    if (!form) { fail('NO_FORM'); return 'STARTED'; }
                    if (input && ${q(cleanVeh)}) input.value = ${q(cleanVeh)};

                    var params = new URLSearchParams();
                    var fd = new FormData(form);
                    fd.forEach(function(v, k) {
                        if (typeof v === 'string') params.append(k, v);
                    });

                    var btn = document.getElementById('j_idt83');
                    var btnLbl = btn ? (btn.innerText || btn.textContent || btn.value || '').trim().toLowerCase() : '';
                    if (!btn || btnLbl !== 'print') {
                        var candidates = form.querySelectorAll('button, input[type="submit"], input[type="button"]');
                        for (var j = 0; j < candidates.length; j++) {
                            var txt = (candidates[j].innerText || candidates[j].textContent || candidates[j].value || '').trim().toLowerCase();
                            if (txt === 'print' || txt === 'print receipt' || txt === 'print certificate') {
                                btn = candidates[j];
                                break;
                            }
                        }
                    }
                    if (btn && btn.name) {
                        params.set(btn.name, btn.value || btn.name);
                        if (!params.has('action') && btn.id === 'j_idt83') {
                            params.set('action', 'certprnt');
                        }
                    }

                    var resolvedAction = form.getAttribute('action')
                        ? new URL(form.getAttribute('action'), window.location.href)
                        : new URL(window.location.href);
                    if (resolvedAction.origin.toLowerCase() !== expectedOrigin.toLowerCase()) {
                        fail('UNTRUSTED_POST_ORIGIN');
                        return 'STARTED';
                    }
                    var actionUrl = resolvedAction.href;

                    function doPostAttempt(attempt) {
                        fetchWithTimeout(actionUrl, {
                            method: 'POST',
                            credentials: 'include',
                            redirect: 'follow',
                            headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
                            body: params.toString()
                        }, 10000).then(function(r) {
                            assertSameExpectedOrigin(r);
                            var transient = r.status === 408 || r.status === 429 || r.status >= 500;
                            if (transient && attempt < 2) {
                                setTimeout(function() { doPostAttempt(attempt + 1); }, (attempt + 1) * 1200);
                                return null;
                            }
                            if (!r.ok) throw makeNonRetryableError('HTTP ' + r.status);
                            return r.arrayBuffer();
                        }).then(function(buf) {
                            if (buf) streamBuffer(buf);
                        }).catch(function(err) {
                            if (err && err.noRetry) {
                                fail(err);
                                return;
                            }
                            if (attempt < 2) {
                                setTimeout(function() { doPostAttempt(attempt + 1); }, (attempt + 1) * 1200);
                                return;
                            }
                            fail(err);
                        });
                    }
                    doPostAttempt(0);
                } catch (e) {
                    fail(e);
                }
                return 'STARTED';
            })();
        """.trimIndent()
    }

    /**
     * Tier-1 zero-OOM upload: clicks the PrimeFaces <p:fileUpload id="uploddata1"> file input
     * (#uploddata1_input) so MainActivity.onShowFileChooser supplies the FileProvider URI directly.
     */
    fun triggerUploadFileChooserJs(): String = """
        (function() {
            var panel = document.getElementById('uploddata1') || document.getElementById('out_pnl') || document.querySelector('.ui-fileupload');
            if (!panel) return JSON.stringify({ status: 'NO_UPLOAD_PANEL' });
            var fileInput = document.getElementById('uploddata1_input') || panel.querySelector('input[type="file"]:not([disabled])');
            if (!fileInput || fileInput.disabled) return JSON.stringify({ status: 'NO_FILE_INPUT' });
            fileInput.click();
            return JSON.stringify({ status: 'CLICKED_CHOOSER' });
        })();
    """.trimIndent()

    fun uploadChunkInitJs(): String = """
        (function() {
            window.__vltdUploadChunks = [];
            return 'OK';
        })();
    """.trimIndent()

    fun clearUploadChunksJs(): String = """
        (function() {
            window.__vltdUploadChunks = null;
            return 'OK';
        })();
    """.trimIndent()

    fun uploadChunkAppendJs(chunk: String): String = """
        (function() {
            if (!window.__vltdUploadChunks) window.__vltdUploadChunks = [];
            window.__vltdUploadChunks.push(${q(chunk)});
            return 'OK';
        })();
    """.trimIndent()

    /**
     * Reassembles chunked Base64 PDF inside WebView, attaches it to PrimeFaces <p:fileUpload id="uploddata1">
     * with lowercase `.pdf` extension (required by Vahan's case-sensitive `/(\.|\/)(pdf)$/` allowTypes),
     * and dispatches native 'change' ONCE (only invoking jQuery fallback if widget_uploddata1 didn't queue).
     */
    fun uploadChunkAttachJs(fileName: String): String {
        val trimmed = fileName.trim().ifBlank { "VLTD_RECEIPT.pdf" }
        val normalizedPdfName = if (trimmed.endsWith(".pdf", ignoreCase = true)) {
            trimmed.dropLast(4) + ".pdf"
        } else {
            "$trimmed.pdf"
        }
        return """
        (function() {
            var chunks = window.__vltdUploadChunks;
            window.__vltdUploadChunks = null;
            if (!chunks || !chunks.length) {
                return JSON.stringify({ status: 'ERROR', message: 'No PDF chunks buffered' });
            }
            var panel = document.getElementById('uploddata1') || document.getElementById('out_pnl') || document.querySelector('.ui-fileupload');
            if (!panel) return JSON.stringify({ status: 'NO_UPLOAD_PANEL' });
            var fileInput = document.getElementById('uploddata1_input') || panel.querySelector('input[type="file"]:not([disabled])');
            if (!fileInput || fileInput.disabled) return JSON.stringify({ status: 'NO_FILE_INPUT' });

            try {
                var b64 = chunks.join('');
                chunks = null;
                var binStr = atob(b64);
                b64 = null;
                var len = binStr.length;
                var bytes = new Uint8Array(len);
                for (var i = 0; i < len; i++) bytes[i] = binStr.charCodeAt(i);
                binStr = null;

                var file = new File([bytes], ${q(normalizedPdfName)}, { type: 'application/pdf' });
                var dt = new DataTransfer();
                dt.items.add(file);
                fileInput.files = dt.files;

                var beforeRows = panel.querySelectorAll('.ui-fileupload-files tr, .ui-fileupload-row').length;
                fileInput.dispatchEvent(new Event('change', { bubbles: true }));
                var afterRows = panel.querySelectorAll('.ui-fileupload-files tr, .ui-fileupload-row').length;
                var uploadReady = !!panel.querySelector('.ui-fileupload-upload:not(.ui-state-disabled):not([disabled])');
                var pfFiles = 0;
                try {
                    if (window.PF && typeof window.PF === 'function' && PF('widget_uploddata1') && Array.isArray(PF('widget_uploddata1').files)) {
                        pfFiles = PF('widget_uploddata1').files.length;
                    }
                } catch (ignore) {}

                // Only fire jQuery trigger if native change did not queue into PrimeFaces widget_uploddata1
                if (afterRows <= beforeRows && !uploadReady && pfFiles === 0 && window.jQuery) {
                    try { jQuery(fileInput).trigger('change'); } catch (ignore) {}
                    afterRows = panel.querySelectorAll('.ui-fileupload-files tr, .ui-fileupload-row').length;
                }
                return JSON.stringify({
                    status: 'ATTACHED',
                    fileCount: fileInput.files.length,
                    queuedRows: afterRows
                });
            } catch (e) {
                return JSON.stringify({ status: 'ERROR', message: String(e) });
            }
        })();
        """.trimIndent()
    }

    /**
     * Inspects PrimeFaces <p:fileUpload id="uploddata1" widgetVar="widget_uploddata1"> queue & error state.
     */
    fun checkUploadQueuedStateJs(): String = """
        (function() {
            var panel = document.getElementById('uploddata1') || document.getElementById('out_pnl') || document.querySelector('.ui-fileupload');
            if (!panel) return JSON.stringify({ hasPanel: false, queuedRows: 0, pfFiles: 0, inputFiles: 0, hasUploadBtn: false, widgetErrors: [] });
            var rows = panel.querySelectorAll('.ui-fileupload-files tr, .ui-fileupload-row').length;
            var fileInput = document.getElementById('uploddata1_input') || panel.querySelector('input[type="file"]');
            var inputFiles = (fileInput && fileInput.files) ? fileInput.files.length : 0;
            var pfFiles = 0;
            try {
                if (window.PF && typeof window.PF === 'function' && PF('widget_uploddata1') && Array.isArray(PF('widget_uploddata1').files)) {
                    pfFiles = PF('widget_uploddata1').files.length;
                }
            } catch (ignore) {}
            var uploadBtn = panel.querySelector('.ui-fileupload-upload:not(.ui-state-disabled):not([disabled])');
            var widgetErrors = [];
            panel.querySelectorAll('.ui-fileupload-messages li, .ui-fileupload-messages .ui-messages-error-summary, .ui-fileupload-messages .ui-messages-error-detail, .ui-messages-error li, .ui-messages-error-detail, .ui-messages-error-summary').forEach(function(n) {
                var st = window.getComputedStyle(n);
                var hiddenWrap = n.closest ? n.closest('.ui-helper-hidden') : null;
                if (hiddenWrap && window.getComputedStyle(hiddenWrap).display === 'none') return;
                if (st && (st.display === 'none' || st.visibility === 'hidden')) return;
                var t = (n.innerText || n.textContent || '').replace(/\s+/g, ' ').trim();
                if (t && widgetErrors.indexOf(t) === -1) widgetErrors.push(t);
            });
            return JSON.stringify({
                hasPanel: true,
                queuedRows: rows,
                pfFiles: pfFiles,
                inputFiles: inputFiles,
                hasUploadBtn: !!uploadBtn,
                widgetErrors: widgetErrors
            });
        })();
    """.trimIndent()

    /**
     * Strictly scoped to #uploddata1 / #out_pnl / .ui-fileupload; falls back to PF('widget_uploddata1').upload()
     * when files are queued in the PrimeFaces widget.
     */
    fun clickUploadFitmentButtonJs(): String = """
        (function() {
            function isVisEnabled(el) {
                if (!el || el.disabled) return false;
                if ((el.className || '').indexOf('ui-state-disabled') !== -1) return false;
                var st = window.getComputedStyle(el);
                if (!st || st.display === 'none' || st.visibility === 'hidden') return false;
                if (document.documentElement.clientWidth === 0) return true;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
            }
            var panel = document.getElementById('uploddata1') || document.getElementById('out_pnl') || document.querySelector('.ui-fileupload');
            if (!panel) return 'NO_UPLOAD_PANEL';

            var btn = panel.querySelector('.ui-fileupload-upload:not(.ui-state-disabled):not([disabled])');
            if (!isVisEnabled(btn)) {
                btn = null;
                var candidates = panel.querySelectorAll('button, input[type="submit"], input[type="button"]');
                for (var i = 0; i < candidates.length; i++) {
                    if (!isVisEnabled(candidates[i])) continue;
                    var txt = (candidates[i].innerText || candidates[i].textContent || candidates[i].value || '').trim().toLowerCase();
                    if (txt === 'upload') {
                        btn = candidates[i];
                        break;
                    }
                }
            }
            if (btn) {
                try {
                    btn.scrollIntoView({ behavior: 'auto', block: 'center' });
                } catch (e1) {
                    try { btn.scrollIntoView(false); } catch (e2) {}
                }
                btn.click();
                return 'CLICKED_UPLOAD';
            }
            try {
                if (window.PF && typeof window.PF === 'function') {
                    var w = PF('widget_uploddata1');
                    if (w && Array.isArray(w.files) && w.files.length > 0 && typeof w.upload === 'function') {
                        w.upload();
                        return 'CLICKED_UPLOAD';
                    }
                }
            } catch (ignore) {}
            return 'NO_UPLOAD_BTN';
        })();
    """.trimIndent()
}
