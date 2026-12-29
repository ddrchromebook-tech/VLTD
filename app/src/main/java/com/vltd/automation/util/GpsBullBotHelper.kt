package com.vltd.automation.util

import java.net.URLEncoder

object GpsBullBotHelper {
    const val GPSBULL_BOT_PHONE = "918796164767"
    const val WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b"
    const val WHATSAPP_STANDARD_PACKAGE = "com.whatsapp"

    fun isValidImei(raw: String): Boolean {
        val digits = raw.trim()
        return digits.matches(Regex("^\\d{7,22}$"))
    }

    fun buildWhatsAppLookupUrl(rawImei: String): String {
        val imei = rawImei.trim()
        require(isValidImei(imei)) { "Enter a valid IMEI (7-22 digits)" }
        val encoded = URLEncoder.encode(imei, "UTF-8")
        return "https://wa.me/$GPSBULL_BOT_PHONE?text=$encoded"
    }
}
