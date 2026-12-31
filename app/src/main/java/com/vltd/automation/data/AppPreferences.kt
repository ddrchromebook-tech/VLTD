package com.vltd.automation.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.security.UrlValidator
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Process-safe persistent preferences & encrypted credential vault.
 *
 * Uses direct Android Keystore AES-256-GCM encryption stored in synchronized `.commit()`
 * SharedPreferences (`vltd_vault_prefs`) — matching CGM's proven persistence model so saved
 * Vahan / GPSBull / GitHub credentials survive background services, restarts, and APK updates
 * without Tink keyset races or destructive resets on transient Keystore hiccups.
 */
class AppPreferences(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val vaultPrefs: SharedPreferences =
        appContext.getSharedPreferences(VAULT_PREFS_NAME, Context.MODE_PRIVATE)

    val isSecureStorageAvailable: Boolean

    init {
        synchronized(vaultLock) {
            // Clean up any ancient legacy plaintext fallback file from v1.0
            runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_NAME) }

            isSecureStorageAvailable = verifyKeystoreReady()
            if (!migratedFromLegacyEncryptedPrefs) {
                migrateFromLegacyEncryptedPrefsIfNeeded()
                migrateLegacyPlaintextPiiDrafts()
                migratedFromLegacyEncryptedPrefs = true
            }
        }
    }

    // Encrypted Vahan Portal credentials (persist permanently across restarts & APK updates)
    var vahanUsername: String
        get() = readEncryptedSecret(KEY_VAHAN_USER).trim()
        set(value) = saveEncryptedSecret(KEY_VAHAN_USER, value.trim())

    var vahanPassword: String
        get() = readEncryptedSecret(KEY_VAHAN_PASS)
        set(value) = saveEncryptedSecret(KEY_VAHAN_PASS, value)

    fun hasVahanLogin(): Boolean =
        vahanUsername.isNotBlank() && vahanPassword.isNotBlank()

    fun clearVahanLogin() {
        saveEncryptedSecret(KEY_VAHAN_USER, "")
        saveEncryptedSecret(KEY_VAHAN_PASS, "")
    }

    // Encrypted GPSBull OTA credentials (persist permanently across restarts & APK updates)
    var gpsBullUsername: String
        get() = readEncryptedSecret(KEY_GPSBULL_USER).trim()
        set(value) = saveEncryptedSecret(KEY_GPSBULL_USER, value.trim())

    var gpsBullPassword: String
        get() = readEncryptedSecret(KEY_GPSBULL_PASS)
        set(value) = saveEncryptedSecret(KEY_GPSBULL_PASS, value)

    // Optional read-only GitHub token for private-repo update checks
    var githubUpdateToken: String
        get() = readEncryptedSecret(KEY_GITHUB_TOKEN).trim()
        set(value) = saveEncryptedSecret(KEY_GITHUB_TOKEN, value.trim())

    fun hasGpsBullLogin(): Boolean =
        gpsBullUsername.isNotBlank() && gpsBullPassword.isNotBlank()

    fun hasGithubToken(): Boolean = githubUpdateToken.isNotBlank()

    fun clearGpsBullLogin() {
        saveEncryptedSecret(KEY_GPSBULL_USER, "")
        saveEncryptedSecret(KEY_GPSBULL_PASS, "")
    }

    fun clearGithubToken() {
        saveEncryptedSecret(KEY_GITHUB_TOKEN, "")
    }

    fun clearAllDrafts() {
        saveEncryptedSecret(KEY_DRAFT_RAW_DETAILS, "")
        saveEncryptedSecret(KEY_DRAFT_CUST_NAME, "")
        saveEncryptedSecret(KEY_DRAFT_CUST_MOBILE, "")
        saveEncryptedSecret(KEY_DRAFT_ACTV_CODE, "")
        synchronized(vaultLock) {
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
                .commit()
        }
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

    // Sensitive PII drafts stored encrypted in Android Keystore AES-256-GCM vault
    var lastRawDetails: String
        get() = readEncryptedSecret(KEY_DRAFT_RAW_DETAILS)
        set(value) = saveEncryptedSecret(KEY_DRAFT_RAW_DETAILS, value)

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
        get() = readEncryptedSecret(KEY_DRAFT_ACTV_CODE)
        set(value) = saveEncryptedSecret(KEY_DRAFT_ACTV_CODE, value)

    var lastCustomerName: String
        get() = readEncryptedSecret(KEY_DRAFT_CUST_NAME)
        set(value) = saveEncryptedSecret(KEY_DRAFT_CUST_NAME, value)

    var lastCustomerMobile: String
        get() = readEncryptedSecret(KEY_DRAFT_CUST_MOBILE)
        set(value) = saveEncryptedSecret(KEY_DRAFT_CUST_MOBILE, value)

    var lastPdfPath: String
        get() = prefs.getString(KEY_DRAFT_PDF_PATH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_PDF_PATH, value).apply()

    // Persistent Activity Log (sanitized to avoid storing secrets, query strings, or full IDs)
    fun getAuditLogs(): String = synchronized(vaultLock) {
        prefs.getString(KEY_AUDIT_LOGS, "") ?: ""
    }

    fun appendAuditLog(entry: String) = synchronized(vaultLock) {
        val safeEntry = UrlValidator.sanitizeForLog(entry)
        val current = prefs.getString(KEY_AUDIT_LOGS, "") ?: ""
        val lines = mutableListOf<String>()
        lines.add(safeEntry)
        if (current.isNotBlank()) {
            lines.addAll(current.lines().take(79))
        }
        prefs.edit().putString(KEY_AUDIT_LOGS, lines.joinToString("\n").take(12_000)).apply()
    }

    fun clearAuditLogs() = synchronized(vaultLock) {
        prefs.edit().remove(KEY_AUDIT_LOGS).apply()
    }

    // ==================== DIRECT ANDROID KEYSTORE AES-256-GCM VAULT ====================

    private fun readEncryptedSecret(key: String): String = synchronized(vaultLock) {
        secretMemoryCache[key]?.let { return@synchronized it }
        val blob = vaultPrefs.getString(key, null)
        if (blob.isNullOrBlank()) {
            secretMemoryCache[key] = ""
            return@synchronized ""
        }
        // Retry once on transient Keystore hiccup — NEVER delete stored blob or Keystore key!
        val decrypted = decryptFromStorage(blob) ?: run {
            runCatching { Thread.sleep(40L) }
            decryptFromStorage(blob)
        }
        if (decrypted != null) {
            secretMemoryCache[key] = decrypted
            return@synchronized decrypted
        }
        // Do NOT cache empty string on transient Keystore failure so later reads recover cleanly
        ""
    }

    private fun saveEncryptedSecret(key: String, value: String) = synchronized(vaultLock) {
        if (value.isEmpty()) {
            secretMemoryCache[key] = ""
            vaultPrefs.edit().remove(key).commit()
            return@synchronized
        }
        val encrypted = encryptForStorage(value) ?: run {
            runCatching { Thread.sleep(40L) }
            encryptForStorage(value)
        }
        secretMemoryCache[key] = value
        if (encrypted != null) {
            vaultPrefs.edit().putString(key, encrypted).commit()
        }
        // Never persist plaintext to disk if Keystore is unavailable on a broken device
    }

    private fun verifyKeystoreReady(): Boolean = runCatching {
        getOrCreateVaultKey()
        true
    }.getOrDefault(false)

    private fun getOrCreateVaultKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(VAULT_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            VAULT_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptForStorage(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateVaultKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        "$ivB64:$ctB64"
    }.getOrNull()

    private fun decryptFromStorage(blob: String): String? = runCatching {
        val sep = blob.indexOf(':')
        if (sep <= 0 || sep >= blob.lastIndex) return@runCatching null
        val iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP)
        val ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateVaultKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    /**
     * One-time read-only migration from legacy EncryptedSharedPreferences (`vltd_secure_prefs`)
     * into `vltd_vault_prefs` so existing users keep their saved credentials on upgrade.
     * Never deletes `vltd_secure_prefs` on failure.
     */
    private fun migrateFromLegacyEncryptedPrefsIfNeeded() {
        if (vaultPrefs.getBoolean(KEY_MIGRATED_FROM_TINK, false)) return
        val legacyKeys = listOf(
            KEY_VAHAN_USER,
            KEY_VAHAN_PASS,
            KEY_GPSBULL_USER,
            KEY_GPSBULL_PASS,
            KEY_GITHUB_TOKEN,
            KEY_DRAFT_RAW_DETAILS,
            KEY_DRAFT_CUST_NAME,
            KEY_DRAFT_CUST_MOBILE,
            KEY_DRAFT_ACTV_CODE
        )
        val migratedOk = runCatching {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val legacy = EncryptedSharedPreferences.create(
                appContext,
                LEGACY_SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            for (k in legacyKeys) {
                if (vaultPrefs.getString(k, null).isNullOrBlank()) {
                    val v = legacy.getString(k, "").orEmpty()
                    if (v.isNotEmpty()) {
                        saveEncryptedSecret(k, v)
                    }
                }
            }
            true
        }.getOrDefault(false)

        if (migratedOk) {
            vaultPrefs.edit().putBoolean(KEY_MIGRATED_FROM_TINK, true).commit()
        }
    }

    private fun migrateLegacyPlaintextPiiDrafts() {
        val piiKeys = listOf(
            KEY_DRAFT_RAW_DETAILS,
            KEY_DRAFT_CUST_NAME,
            KEY_DRAFT_CUST_MOBILE,
            KEY_DRAFT_ACTV_CODE
        )
        var anyFound = false
        val plainEditor = prefs.edit()
        for (key in piiKeys) {
            if (prefs.contains(key)) {
                anyFound = true
                val legacyVal = prefs.getString(key, "").orEmpty()
                if (legacyVal.isNotEmpty() && readEncryptedSecret(key).isEmpty()) {
                    saveEncryptedSecret(key, legacyVal)
                }
                plainEditor.remove(key)
            }
        }
        if (anyFound) {
            plainEditor.commit()
        }
    }

    companion object {
        private val vaultLock = Any()
        private val secretMemoryCache = ConcurrentHashMap<String, String>()
        @Volatile
        private var migratedFromLegacyEncryptedPrefs: Boolean = false

        private const val PLAIN_PREFS_NAME = "vltd_app_prefs"
        private const val VAULT_PREFS_NAME = "vltd_vault_prefs"
        private const val LEGACY_SECURE_PREFS_NAME = "vltd_secure_prefs"
        private const val LEGACY_FALLBACK_PREFS_NAME = "vltd_secure_fallback"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val VAULT_KEY_ALIAS = "vltd_aes_gcm_vault_key_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_MIGRATED_FROM_TINK = "_migrated_from_tink_v1"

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
