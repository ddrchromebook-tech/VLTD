package com.vltd.automation.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.vltd.automation.model.RegistrationType

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("vltd_app_prefs", Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "vltd_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse {
        context.getSharedPreferences("vltd_secure_fallback", Context.MODE_PRIVATE)
    }

    // Encrypted GPSBull OTA credentials (empty by default; user sets once in Settings)
    var gpsBullUsername: String
        get() = securePrefs.getString("gpsbull_user", "") ?: ""
        set(value) = securePrefs.edit().putString("gpsbull_user", value.trim()).apply()

    var gpsBullPassword: String
        get() = securePrefs.getString("gpsbull_pass", "") ?: ""
        set(value) = securePrefs.edit().putString("gpsbull_pass", value).apply()

    // Optional read-only GitHub token for private-repo update checks (blank by default)
    var githubUpdateToken: String
        get() = securePrefs.getString("github_update_token", "") ?: ""
        set(value) = securePrefs.edit().putString("github_update_token", value.trim()).apply()

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean("auto_check_updates", true)
        set(value) = prefs.edit().putBoolean("auto_check_updates", value).apply()

    // App Behavior Settings
    var otaState: String
        get() = prefs.getString("ota_state", VahanConstants.DEFAULT_GPSBULL_OTA_STATE)
            ?.ifBlank { VahanConstants.DEFAULT_GPSBULL_OTA_STATE }
            ?: VahanConstants.DEFAULT_GPSBULL_OTA_STATE
        set(value) = prefs.edit().putString("ota_state", value.trim().ifBlank {
            VahanConstants.DEFAULT_GPSBULL_OTA_STATE
        }).apply()

    var pollIntervalSeconds: Int
        get() = prefs.getInt("poll_interval_sec", 5).coerceIn(3, 60)
        set(value) = prefs.edit().putInt("poll_interval_sec", value.coerceIn(3, 60)).apply()

    var keepAliveEnabled: Boolean
        get() = prefs.getBoolean("keep_alive_enabled", true)
        set(value) = prefs.edit().putBoolean("keep_alive_enabled", value).apply()

    var autoCollapsePanel: Boolean
        get() = prefs.getBoolean("auto_collapse_panel", true)
        set(value) = prefs.edit().putBoolean("auto_collapse_panel", value).apply()

    // Draft form state (never lost on Vahan session timeout!)
    var lastRawDetails: String
        get() = prefs.getString("draft_raw_details", "") ?: ""
        set(value) = prefs.edit().putString("draft_raw_details", value).apply()

    var lastVahanSerial: String
        get() = prefs.getString("draft_vahan_serial", "") ?: ""
        set(value) = prefs.edit().putString("draft_vahan_serial", value).apply()

    var lastRegType: RegistrationType
        get() = if (prefs.getString("draft_reg_type", "R") == "C") {
            RegistrationType.NEW_VEHICLE
        } else {
            RegistrationType.OLD_VEHICLE
        }
        set(value) = prefs.edit().putString("draft_reg_type", value.vahanCode).apply()

    var lastOldRegNo: String
        get() = prefs.getString("draft_old_reg", "") ?: ""
        set(value) = prefs.edit().putString("draft_old_reg", value).apply()

    var lastChassisNo: String
        get() = prefs.getString("draft_chassis", "") ?: ""
        set(value) = prefs.edit().putString("draft_chassis", value).apply()

    var lastEngineLast5: String
        get() = prefs.getString("draft_engine5", "") ?: ""
        set(value) = prefs.edit().putString("draft_engine5", value).apply()

    var lastStateCode: String
        get() = prefs.getString("draft_state", VahanConstants.DEFAULT_VAHAN_STATE_CODE)
            ?: VahanConstants.DEFAULT_VAHAN_STATE_CODE
        set(value) = prefs.edit().putString("draft_state", value).apply()

    var lastRtoCode: String
        get() = prefs.getString("draft_rto", "") ?: ""
        set(value) = prefs.edit().putString("draft_rto", value).apply()

    var lastActVehicleNo: String
        get() = prefs.getString("draft_act_veh", "") ?: ""
        set(value) = prefs.edit().putString("draft_act_veh", value).apply()

    var lastImei: String
        get() = prefs.getString("draft_imei", "") ?: ""
        set(value) = prefs.edit().putString("draft_imei", value).apply()

    var lastActvCode: String
        get() = prefs.getString("draft_actv_code", "") ?: ""
        set(value) = prefs.edit().putString("draft_actv_code", value).apply()

    var lastCustomerName: String
        get() = prefs.getString("draft_cust_name", "") ?: ""
        set(value) = prefs.edit().putString("draft_cust_name", value).apply()

    var lastCustomerMobile: String
        get() = prefs.getString("draft_cust_mobile", "") ?: ""
        set(value) = prefs.edit().putString("draft_cust_mobile", value).apply()

    var lastPdfPath: String
        get() = prefs.getString("draft_pdf_path", "") ?: ""
        set(value) = prefs.edit().putString("draft_pdf_path", value).apply()

    // Persistent Activity Log (matching CGM Automation's Settings Activity Log)
    fun getAuditLogs(): String = prefs.getString("audit_logs", "") ?: ""

    fun appendAuditLog(entry: String) {
        val current = getAuditLogs()
        val lines = mutableListOf<String>()
        lines.add(entry)
        if (current.isNotBlank()) {
            lines.addAll(current.lines().take(79))
        }
        prefs.edit().putString("audit_logs", lines.joinToString("\n").take(12_000)).apply()
    }

    fun clearAuditLogs() {
        prefs.edit().remove("audit_logs").apply()
    }
}
