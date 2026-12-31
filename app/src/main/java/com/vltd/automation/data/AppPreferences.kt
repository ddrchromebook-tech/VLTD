package com.vltd.automation.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.security.UrlValidator
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

class AppPreferences(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences
    val isSecureStorageAvailable: Boolean

    init {
        // Always clean up any legacy plaintext fallback file from older versions
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_NAME) }

        val (resolvedSecure, available) = initSecurePrefs(appContext)
        securePrefs = resolvedSecure
        isSecureStorageAvailable = available

        migrateLegacyPlaintextPiiDrafts()
    }

    // Encrypted Vahan Portal credentials (empty by default; user sets once in Settings / Login dialog)
    var vahanUsername: String
        get() = securePrefs.getString(KEY_VAHAN_USER, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_VAHAN_USER, value.trim()).apply()

    var vahanPassword: String
        get() = securePrefs.getString(KEY_VAHAN_PASS, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_VAHAN_PASS, value).apply()

    fun hasVahanLogin(): Boolean =
        vahanUsername.isNotBlank() && vahanPassword.isNotBlank()

    fun clearVahanLogin() {
        securePrefs.edit()
            .remove(KEY_VAHAN_USER)
            .remove(KEY_VAHAN_PASS)
            .apply()
    }

    // Encrypted GPSBull OTA credentials (empty by default; user sets once in Settings)
    var gpsBullUsername: String
        get() = securePrefs.getString(KEY_GPSBULL_USER, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_GPSBULL_USER, value.trim()).apply()

    var gpsBullPassword: String
        get() = securePrefs.getString(KEY_GPSBULL_PASS, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_GPSBULL_PASS, value).apply()

    // Optional read-only GitHub token for private-repo update checks (blank by default)
    var githubUpdateToken: String
        get() = securePrefs.getString(KEY_GITHUB_TOKEN, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_GITHUB_TOKEN, value.trim()).apply()

    fun hasGpsBullLogin(): Boolean =
        gpsBullUsername.isNotBlank() && gpsBullPassword.isNotBlank()

    fun hasGithubToken(): Boolean = githubUpdateToken.isNotBlank()

    fun clearGpsBullLogin() {
        securePrefs.edit()
            .remove(KEY_GPSBULL_USER)
            .remove(KEY_GPSBULL_PASS)
            .apply()
    }

    fun clearGithubToken() {
        securePrefs.edit()
            .remove(KEY_GITHUB_TOKEN)
            .apply()
    }

    fun clearAllDrafts() {
        securePrefs.edit()
            .remove(KEY_DRAFT_RAW_DETAILS)
            .remove(KEY_DRAFT_CUST_NAME)
            .remove(KEY_DRAFT_CUST_MOBILE)
            .remove(KEY_DRAFT_ACTV_CODE)
            .apply()
        prefs.edit()
            .remove(KEY_DRAFT_RAW_DETAILS)
            .remove(KEY_DRAFT_CUST_NAME)
            .remove(KEY_DRAFT_CUST_MOBILE)
            .remove(KEY_DRAFT_ACTV_CODE)
            .remove(KEY_DRAFT_VAHAN_SERIAL)
            .remove(KEY_DRAFT_REG_TYPE)
            .remove(KEY_DRAFT_OLD_REG)
            .remove(KEY_DRAFT_CHASSIS)
            .remove(KEY_DRAFT_ENGINE5)
            .remove(KEY_DRAFT_STATE)
            .remove(KEY_DRAFT_RTO)
            .remove(KEY_DRAFT_ACT_VEH)
            .remove(KEY_DRAFT_IMEI)
            .remove(KEY_DRAFT_PDF_PATH)
            .apply()
    }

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

    // Sensitive PII drafts stored in EncryptedSharedPreferences (never plaintext XML)
    var lastRawDetails: String
        get() = securePrefs.getString(KEY_DRAFT_RAW_DETAILS, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_DRAFT_RAW_DETAILS, value).apply()

    var lastVahanSerial: String
        get() = prefs.getString(KEY_DRAFT_VAHAN_SERIAL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_VAHAN_SERIAL, value).apply()

    var lastRegType: RegistrationType
        get() = if (prefs.getString(KEY_DRAFT_REG_TYPE, "R") == "C") {
            RegistrationType.NEW_VEHICLE
        } else {
            RegistrationType.OLD_VEHICLE
        }
        set(value) = prefs.edit().putString(KEY_DRAFT_REG_TYPE, value.vahanCode).apply()

    var lastOldRegNo: String
        get() = prefs.getString(KEY_DRAFT_OLD_REG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_OLD_REG, value).apply()

    var lastChassisNo: String
        get() = prefs.getString(KEY_DRAFT_CHASSIS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_CHASSIS, value).apply()

    var lastEngineLast5: String
        get() = prefs.getString(KEY_DRAFT_ENGINE5, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_ENGINE5, value).apply()

    var lastStateCode: String
        get() = prefs.getString(KEY_DRAFT_STATE, VahanConstants.DEFAULT_VAHAN_STATE_CODE)
            ?: VahanConstants.DEFAULT_VAHAN_STATE_CODE
        set(value) = prefs.edit().putString(KEY_DRAFT_STATE, value).apply()

    var lastRtoCode: String
        get() = prefs.getString(KEY_DRAFT_RTO, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_RTO, value).apply()

    var lastActVehicleNo: String
        get() = prefs.getString(KEY_DRAFT_ACT_VEH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_ACT_VEH, value).apply()

    var lastImei: String
        get() = prefs.getString(KEY_DRAFT_IMEI, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_IMEI, value).apply()

    var lastActvCode: String
        get() = securePrefs.getString(KEY_DRAFT_ACTV_CODE, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_DRAFT_ACTV_CODE, value).apply()

    var lastCustomerName: String
        get() = securePrefs.getString(KEY_DRAFT_CUST_NAME, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_DRAFT_CUST_NAME, value).apply()

    var lastCustomerMobile: String
        get() = securePrefs.getString(KEY_DRAFT_CUST_MOBILE, "") ?: ""
        set(value) = securePrefs.edit().putString(KEY_DRAFT_CUST_MOBILE, value).apply()

    var lastPdfPath: String
        get() = prefs.getString(KEY_DRAFT_PDF_PATH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_PDF_PATH, value).apply()

    // Persistent Activity Log (sanitized to avoid storing secrets, query strings, or full IDs)
    fun getAuditLogs(): String = prefs.getString(KEY_AUDIT_LOGS, "") ?: ""

    fun appendAuditLog(entry: String) {
        val safeEntry = UrlValidator.sanitizeForLog(entry)
        val current = getAuditLogs()
        val lines = mutableListOf<String>()
        lines.add(safeEntry)
        if (current.isNotBlank()) {
            lines.addAll(current.lines().take(79))
        }
        prefs.edit().putString(KEY_AUDIT_LOGS, lines.joinToString("\n").take(12_000)).apply()
    }

    fun clearAuditLogs() {
        prefs.edit().remove(KEY_AUDIT_LOGS).apply()
    }

    private fun migrateLegacyPlaintextPiiDrafts() {
        val piiKeys = listOf(
            KEY_DRAFT_RAW_DETAILS,
            KEY_DRAFT_CUST_NAME,
            KEY_DRAFT_CUST_MOBILE,
            KEY_DRAFT_ACTV_CODE
        )
        var anyFound = false
        val secureEditor = securePrefs.edit()
        val plainEditor = prefs.edit()
        for (key in piiKeys) {
            if (prefs.contains(key)) {
                anyFound = true
                val legacyVal = prefs.getString(key, "").orEmpty()
                if (legacyVal.isNotEmpty() && securePrefs.getString(key, "").isNullOrEmpty()) {
                    secureEditor.putString(key, legacyVal)
                }
                plainEditor.remove(key)
            }
        }
        if (anyFound) {
            secureEditor.apply()
            plainEditor.apply()
        }
    }

    private fun createEncryptedPrefs(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun initSecurePrefs(ctx: Context): Pair<SharedPreferences, Boolean> {
        runCatching { createEncryptedPrefs(ctx) }
            .onSuccess { return it to true }

        // Recovery path for corrupted Tink keyset or mismatched Android Keystore master key
        runCatching { ctx.deleteSharedPreferences(SECURE_PREFS_NAME) }
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }

        runCatching { createEncryptedPrefs(ctx) }
            .onSuccess { return it to true }

        // Never fall back to plaintext disk SharedPreferences; stay volatile in memory
        return InMemorySharedPreferences() to false
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val store = ConcurrentHashMap<String, Any>()
        private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(store)

        override fun getString(key: String?, defValue: String?): String? =
            if (key == null) defValue else (store[key] as? String ?: defValue)

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key == null) defValues else ((store[key] as? Set<String>)?.toMutableSet() ?: defValues)

        override fun getInt(key: String?, defValue: Int): Int =
            if (key == null) defValue else (store[key] as? Int ?: defValue)

        override fun getLong(key: String?, defValue: Long): Long =
            if (key == null) defValue else (store[key] as? Long ?: defValue)

        override fun getFloat(key: String?, defValue: Float): Float =
            if (key == null) defValue else (store[key] as? Float ?: defValue)

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key == null) defValue else (store[key] as? Boolean ?: defValue)

        override fun contains(key: String?): Boolean = key != null && store.containsKey(key)

        override fun edit(): SharedPreferences.Editor = InMemoryEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners.remove(listener)
        }

        private inner class InMemoryEditor : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.let { HashSet(it) }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
                pending.clear()
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                val changedKeys = mutableListOf<String>()
                if (clearAll) {
                    changedKeys.addAll(store.keys)
                    store.clear()
                }
                for ((k, v) in pending) {
                    if (v == null) {
                        store.remove(k)
                    } else {
                        store[k] = v
                    }
                    changedKeys.add(k)
                }
                for (k in changedKeys) {
                    for (listener in listeners) {
                        listener.onSharedPreferenceChanged(this@InMemorySharedPreferences, k)
                    }
                }
            }
        }
    }

    companion object {
        private const val PLAIN_PREFS_NAME = "vltd_app_prefs"
        private const val SECURE_PREFS_NAME = "vltd_secure_prefs"
        private const val LEGACY_FALLBACK_PREFS_NAME = "vltd_secure_fallback"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        private const val KEY_VAHAN_USER = "vahan_user"
        private const val KEY_VAHAN_PASS = "vahan_pass"
        private const val KEY_GPSBULL_USER = "gpsbull_user"
        private const val KEY_GPSBULL_PASS = "gpsbull_pass"
        private const val KEY_GITHUB_TOKEN = "github_update_token"

        private const val KEY_DRAFT_RAW_DETAILS = "draft_raw_details"
        private const val KEY_DRAFT_VAHAN_SERIAL = "draft_vahan_serial"
        private const val KEY_DRAFT_REG_TYPE = "draft_reg_type"
        private const val KEY_DRAFT_OLD_REG = "draft_old_reg"
        private const val KEY_DRAFT_CHASSIS = "draft_chassis"
        private const val KEY_DRAFT_ENGINE5 = "draft_engine5"
        private const val KEY_DRAFT_STATE = "draft_state"
        private const val KEY_DRAFT_RTO = "draft_rto"
        private const val KEY_DRAFT_ACT_VEH = "draft_act_veh"
        private const val KEY_DRAFT_IMEI = "draft_imei"
        private const val KEY_DRAFT_ACTV_CODE = "draft_actv_code"
        private const val KEY_DRAFT_CUST_NAME = "draft_cust_name"
        private const val KEY_DRAFT_CUST_MOBILE = "draft_cust_mobile"
        private const val KEY_DRAFT_PDF_PATH = "draft_pdf_path"
        private const val KEY_AUDIT_LOGS = "audit_logs"
    }
}
