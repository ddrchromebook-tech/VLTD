package com.vltd.automation.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.vltd.automation.model.RegistrationType
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.simulator.VltdPacketBuilder
import com.vltd.automation.simulator.VltdTcpEndpoint
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Process-safe persistent preferences & encrypted credential vault.
 *
 * Uses direct Android Keystore AES-256-GCM encryption (with key-name AAD binding in v2 format
 * and backward-compatible v1 decoding) stored in synchronized `.commit()` SharedPreferences
 * (`vltd_vault_prefs`) — so saved Vahan / GPSBull / GitHub credentials and PII drafts survive
 * background services, restarts, and APK updates without Tink keyset races or destructive resets.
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
            if (!legacyFallbackCleaned) {
                // Clean up any ancient legacy plaintext fallback file from v1.0
                runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_NAME) }
                legacyFallbackCleaned = true
            }

            isSecureStorageAvailable = verifyKeystoreReady()
            if (isSecureStorageAvailable && !migratedFromLegacyEncryptedPrefs) {
                val tinkDone = migrateFromLegacyEncryptedPrefsIfNeeded()
                val plainDone = migrateLegacyPlaintextPiiDrafts()
                val uiDraftDone = migrateLegacyUiDrafts()
                if (tinkDone && plainDone && uiDraftDone) {
                    migratedFromLegacyEncryptedPrefs = true
                }
            }
        }
    }

    // Encrypted Vahan Portal credentials (persist permanently across restarts & APK updates)
    var vahanUsername: String
        get() = readEncryptedSecret(KEY_VAHAN_USER).trim()
        set(value) {
            saveEncryptedSecret(KEY_VAHAN_USER, value.trim())
        }

    var vahanPassword: String
        get() = readEncryptedSecret(KEY_VAHAN_PASS)
        set(value) {
            saveEncryptedSecret(KEY_VAHAN_PASS, value)
        }

    fun saveVahanLogin(username: String, password: String?): Boolean = synchronized(vaultLock) {
        val userOk = saveEncryptedSecret(KEY_VAHAN_USER, username.trim())
        val passOk = if (!password.isNullOrEmpty()) {
            saveEncryptedSecret(KEY_VAHAN_PASS, password)
        } else {
            true
        }
        userOk && passOk
    }

    fun hasVahanLogin(): Boolean =
        vahanUsername.isNotBlank() && vahanPassword.isNotBlank()

    fun clearVahanLogin() {
        saveEncryptedSecret(KEY_VAHAN_USER, "")
        saveEncryptedSecret(KEY_VAHAN_PASS, "")
        clearLegacyEncryptedKeys(listOf(KEY_VAHAN_USER, KEY_VAHAN_PASS))
    }

    // Encrypted GPSBull OTA credentials (persist permanently across restarts & APK updates)
    var gpsBullUsername: String
        get() = readEncryptedSecret(KEY_GPSBULL_USER).trim()
        set(value) {
            saveEncryptedSecret(KEY_GPSBULL_USER, value.trim())
        }

    var gpsBullPassword: String
        get() = readEncryptedSecret(KEY_GPSBULL_PASS)
        set(value) {
            saveEncryptedSecret(KEY_GPSBULL_PASS, value)
        }

    fun saveGpsBullLogin(username: String, password: String?): Boolean = synchronized(vaultLock) {
        val userOk = saveEncryptedSecret(KEY_GPSBULL_USER, username.trim())
        val passOk = if (!password.isNullOrEmpty()) {
            saveEncryptedSecret(KEY_GPSBULL_PASS, password)
        } else {
            true
        }
        userOk && passOk
    }

    // Optional read-only GitHub token for private-repo update checks
    var githubUpdateToken: String
        get() = readEncryptedSecret(KEY_GITHUB_TOKEN).trim()
        set(value) {
            saveEncryptedSecret(KEY_GITHUB_TOKEN, value.trim())
        }

    fun saveGithubToken(token: String): Boolean =
        saveEncryptedSecret(KEY_GITHUB_TOKEN, token.trim())

    fun hasGpsBullLogin(): Boolean =
        gpsBullUsername.isNotBlank() && gpsBullPassword.isNotBlank()

    fun hasGithubToken(): Boolean = githubUpdateToken.isNotBlank()

    fun clearGpsBullLogin() {
        saveEncryptedSecret(KEY_GPSBULL_USER, "")
        saveEncryptedSecret(KEY_GPSBULL_PASS, "")
        clearLegacyEncryptedKeys(listOf(KEY_GPSBULL_USER, KEY_GPSBULL_PASS))
    }

    fun clearGithubToken() {
        saveEncryptedSecret(KEY_GITHUB_TOKEN, "")
        clearLegacyEncryptedKeys(listOf(KEY_GITHUB_TOKEN))
    }

    @SuppressLint("ApplySharedPref")
    fun clearAllDrafts() {
        synchronized(vaultLock) {
            ENCRYPTED_DRAFT_KEYS.forEach { key ->
                saveEncryptedSecret(key, "")
            }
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
                .remove(KEY_DRAFT_RECEIPT_VEH)
                .remove(KEY_DRAFT_IMEI)
                .remove(KEY_DRAFT_PDF_PATH)
                .commit()
            clearLegacyEncryptedKeys(ENCRYPTED_DRAFT_KEYS)
            runCatching { appContext.deleteSharedPreferences(LEGACY_UI_DRAFT_PREFS_NAME) }
        }
    }

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean("auto_check_updates", true)
        set(value) = prefs.edit().putBoolean("auto_check_updates", value).apply()

    // App Behavior Settings (keep_alive_enabled stays in plain vltd_app_prefs for FGS startup safety)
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

    // AIS-140 VLTD Packet Simulator Settings (editable host/ports, defaults to localhost:9031 / :9032)
    var simHost: String
        get() = VltdTcpEndpoint.sanitizeHost(
            prefs.getString(KEY_SIM_HOST, VahanConstants.DEFAULT_SIM_HOST)
        )
        set(value) = prefs.edit().putString(KEY_SIM_HOST, VltdTcpEndpoint.sanitizeHost(value)).apply()

    var simPrimaryPort: Int
        get() = prefs.getInt(KEY_SIM_PRIMARY_PORT, VahanConstants.DEFAULT_SIM_PRIMARY_PORT)
            .coerceIn(1, 65535)
        set(value) = prefs.edit().putInt(KEY_SIM_PRIMARY_PORT, value.coerceIn(1, 65535)).apply()

    var simEmergencyPort: Int
        get() = prefs.getInt(KEY_SIM_EMERGENCY_PORT, VahanConstants.DEFAULT_SIM_EMERGENCY_PORT)
            .coerceIn(1, 65535)
        set(value) = prefs.edit().putInt(KEY_SIM_EMERGENCY_PORT, value.coerceIn(1, 65535)).apply()

    var simIntervalSeconds: Int
        get() = prefs.getInt(KEY_SIM_INTERVAL_SEC, VahanConstants.DEFAULT_SIM_INTERVAL_SEC)
            .coerceIn(2, 300)
        set(value) = prefs.edit().putInt(KEY_SIM_INTERVAL_SEC, value.coerceIn(2, 300)).apply()

    var simRtoCode: String
        get() = prefs.getString(KEY_SIM_RTO_CODE, VahanConstants.DEFAULT_SIM_RTO_CODE)
            ?.ifBlank { VahanConstants.DEFAULT_SIM_RTO_CODE }
            ?: VahanConstants.DEFAULT_SIM_RTO_CODE
        set(value) = prefs.edit().putString(
            KEY_SIM_RTO_CODE,
            value.trim().ifBlank { VahanConstants.DEFAULT_SIM_RTO_CODE }
        ).apply()

    var simLatitude: Double
        get() = prefs.getString(KEY_SIM_LAT, null)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in -90.0..90.0 }
            ?: VahanConstants.DEFAULT_SIM_LATITUDE
        set(value) {
            if (value.isFinite() && value in -90.0..90.0) {
                prefs.edit().putString(KEY_SIM_LAT, value.toString()).apply()
            }
        }

    var simLongitude: Double
        get() = prefs.getString(KEY_SIM_LON, null)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in -180.0..180.0 }
            ?: VahanConstants.DEFAULT_SIM_LONGITUDE
        set(value) {
            if (value.isFinite() && value in -180.0..180.0) {
                prefs.edit().putString(KEY_SIM_LON, value.toString()).apply()
            }
        }

    var simVendor: String
        get() = VltdPacketBuilder.sanitizeProtocolToken(
            prefs.getString(KEY_SIM_VENDOR, VahanConstants.DEFAULT_SIM_VENDOR).orEmpty(),
            VahanConstants.DEFAULT_SIM_VENDOR
        )
        set(value) = prefs.edit().putString(
            KEY_SIM_VENDOR,
            VltdPacketBuilder.sanitizeProtocolToken(value, VahanConstants.DEFAULT_SIM_VENDOR)
        ).apply()

    var simFirmware: String
        get() = VltdPacketBuilder.sanitizeProtocolToken(
            prefs.getString(KEY_SIM_FIRMWARE, VahanConstants.DEFAULT_SIM_FIRMWARE).orEmpty(),
            VahanConstants.DEFAULT_SIM_FIRMWARE,
            maxLen = 20
        )
        set(value) = prefs.edit().putString(
            KEY_SIM_FIRMWARE,
            VltdPacketBuilder.sanitizeProtocolToken(value, VahanConstants.DEFAULT_SIM_FIRMWARE, maxLen = 20)
        ).apply()

    var autoSimulatePackets: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SIMULATE_PACKETS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SIMULATE_PACKETS, value).apply()

    var gpsBullOtaEnabled: Boolean
        get() = prefs.getBoolean(KEY_GPSBULL_OTA_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_GPSBULL_OTA_ENABLED, value).apply()

    fun currentSimulatorEndpoint(): VltdTcpEndpoint = VltdTcpEndpoint(
        host = simHost,
        primaryPort = simPrimaryPort,
        emergencyPort = simEmergencyPort
    ).normalized()

    // Sensitive PII & vehicle/device drafts stored encrypted in Android Keystore AES-256-GCM vault
    var lastRawDetails: String
        get() = readEncryptedSecret(KEY_DRAFT_RAW_DETAILS)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_RAW_DETAILS, value)
        }

    var lastVahanSerial: String
        get() = readEncryptedSecret(KEY_DRAFT_VAHAN_SERIAL)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_VAHAN_SERIAL, value)
        }

    var lastRegType: RegistrationType
        get() = if (prefs.getString(KEY_DRAFT_REG_TYPE, "R") == "C") {
            RegistrationType.NEW_VEHICLE
        } else {
            RegistrationType.OLD_VEHICLE
        }
        set(value) = prefs.edit().putString(KEY_DRAFT_REG_TYPE, value.vahanCode).apply()

    var lastOldRegNo: String
        get() = readEncryptedSecret(KEY_DRAFT_OLD_REG)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_OLD_REG, value)
        }

    var lastChassisNo: String
        get() = readEncryptedSecret(KEY_DRAFT_CHASSIS)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_CHASSIS, value)
        }

    var lastEngineLast5: String
        get() = readEncryptedSecret(KEY_DRAFT_ENGINE5)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_ENGINE5, value)
        }

    var lastStateCode: String
        get() = prefs.getString(KEY_DRAFT_STATE, VahanConstants.DEFAULT_VAHAN_STATE_CODE)
            ?: VahanConstants.DEFAULT_VAHAN_STATE_CODE
        set(value) = prefs.edit().putString(KEY_DRAFT_STATE, value).apply()

    var lastRtoCode: String
        get() = prefs.getString(KEY_DRAFT_RTO, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DRAFT_RTO, value).apply()

    var lastActVehicleNo: String
        get() = readEncryptedSecret(KEY_DRAFT_ACT_VEH)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_ACT_VEH, value)
        }

    var lastReceiptVehicleNo: String
        get() = readEncryptedSecret(KEY_DRAFT_RECEIPT_VEH)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_RECEIPT_VEH, value)
        }

    var lastImei: String
        get() = readEncryptedSecret(KEY_DRAFT_IMEI)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_IMEI, value)
        }

    var lastActvCode: String
        get() = readEncryptedSecret(KEY_DRAFT_ACTV_CODE)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_ACTV_CODE, value)
        }

    var lastCustomerName: String
        get() = readEncryptedSecret(KEY_DRAFT_CUST_NAME)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_CUST_NAME, value)
        }

    var lastCustomerMobile: String
        get() = readEncryptedSecret(KEY_DRAFT_CUST_MOBILE)
        set(value) {
            saveEncryptedSecret(KEY_DRAFT_CUST_MOBILE, value)
        }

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

    private sealed class DecryptResult {
        data class Success(val plaintext: String) : DecryptResult()
        data object PermanentFailure : DecryptResult()
        data object TransientFailure : DecryptResult()
    }

    private fun isMainThread(): Boolean = runCatching {
        Looper.myLooper() == Looper.getMainLooper()
    }.getOrDefault(false)

    private fun readEncryptedSecret(key: String): String = synchronized(vaultLock) {
        secretMemoryCache[key]?.let { return@synchronized it }
        if (permanentlyUnreadableKeys.contains(key)) {
            return@synchronized ""
        }
        val blob = vaultPrefs.getString(key, null)
        if (blob.isNullOrBlank()) {
            secretMemoryCache[key] = ""
            return@synchronized ""
        }

        // Retry once ONLY on transient Keystore IPC hiccups off the Main thread;
        // NEVER sleep on the Main looper and NEVER retry permanent AEADBadTagException failures.
        var result = decryptFromStorage(key, blob)
        if (result is DecryptResult.TransientFailure && !isMainThread()) {
            runCatching { Thread.sleep(25L) }
            result = decryptFromStorage(key, blob)
        }
        when (result) {
            is DecryptResult.Success -> {
                secretMemoryCache[key] = result.plaintext
                result.plaintext
            }
            DecryptResult.PermanentFailure -> {
                // Cache unreadable sentinel until next write — never delete stored blob or Keystore key
                permanentlyUnreadableKeys.add(key)
                ""
            }
            DecryptResult.TransientFailure -> {
                // Do NOT cache empty string on transient Keystore failure so later reads recover cleanly
                ""
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    private fun saveEncryptedSecret(key: String, value: String): Boolean = synchronized(vaultLock) {
        if (value.isEmpty()) {
            if (secretMemoryCache[key] == "" && !dirtyInMemoryKeys.contains(key) && !vaultPrefs.contains(key)) {
                permanentlyUnreadableKeys.remove(key)
                return@synchronized true
            }
            val committed = vaultPrefs.edit().remove(key).commit()
            if (committed) {
                secretMemoryCache[key] = ""
                dirtyInMemoryKeys.remove(key)
                permanentlyUnreadableKeys.remove(key)
            }
            return@synchronized committed
        }

        if (secretMemoryCache[key] == value &&
            !dirtyInMemoryKeys.contains(key) &&
            !vaultPrefs.getString(key, null).isNullOrBlank() &&
            !permanentlyUnreadableKeys.contains(key)
        ) {
            return@synchronized true
        }

        val encrypted = encryptForStorage(key, value) ?: if (!isMainThread()) {
            runCatching { Thread.sleep(25L) }
            encryptForStorage(key, value)
        } else {
            null
        }

        if (encrypted == null) {
            // Keep value in session memory when Keystore is unavailable (never write plaintext to disk),
            // mark dirty so a later retry will persist once Keystore recovers, and return false.
            secretMemoryCache[key] = value
            dirtyInMemoryKeys.add(key)
            return@synchronized false
        }

        val committed = vaultPrefs.edit().putString(key, encrypted).commit()
        if (committed) {
            secretMemoryCache[key] = value
            dirtyInMemoryKeys.remove(key)
            permanentlyUnreadableKeys.remove(key)
        } else {
            secretMemoryCache[key] = value
            dirtyInMemoryKeys.add(key)
        }
        committed
    }

    private fun verifyKeystoreReady(): Boolean = runCatching {
        val key = getOrCreateVaultKey()
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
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

    private fun encryptForStorage(key: String, plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateVaultKey())
        cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        "$BLOB_V2_PREFIX$ivB64:$ctB64"
    }.getOrNull()

    private fun decryptFromStorage(key: String, blob: String): DecryptResult {
        val isV2 = blob.startsWith(BLOB_V2_PREFIX)
        val payload = if (isV2) blob.substring(BLOB_V2_PREFIX.length) else blob
        val sep = payload.indexOf(':')
        if (sep <= 0 || sep >= payload.lastIndex) return DecryptResult.PermanentFailure

        val iv: ByteArray
        val ct: ByteArray
        try {
            iv = Base64.decode(payload.substring(0, sep), Base64.NO_WRAP)
            ct = Base64.decode(payload.substring(sep + 1), Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return DecryptResult.PermanentFailure
        }
        if (iv.isEmpty() || ct.size < 16) return DecryptResult.PermanentFailure

        return try {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateVaultKey(), GCMParameterSpec(128, iv))
            if (isV2) {
                cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
            }
            DecryptResult.Success(String(cipher.doFinal(ct), Charsets.UTF_8))
        } catch (_: AEADBadTagException) {
            DecryptResult.PermanentFailure
        } catch (_: BadPaddingException) {
            DecryptResult.PermanentFailure
        } catch (_: IllegalArgumentException) {
            DecryptResult.PermanentFailure
        } catch (_: Exception) {
            DecryptResult.TransientFailure
        }
    }

    /**
     * One-time migration from legacy EncryptedSharedPreferences (`vltd_secure_prefs`)
     * into `vltd_vault_prefs` so existing users keep their saved credentials on upgrade.
     * Commits migration marker & deletes `vltd_secure_prefs` ONLY after ALL non-empty legacy
     * entries have been encrypted and committed to `vltd_vault_prefs`.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("ApplySharedPref")
    private fun migrateFromLegacyEncryptedPrefsIfNeeded(): Boolean {
        if (vaultPrefs.getBoolean(KEY_MIGRATED_FROM_TINK, false)) return true

        val rawLegacyEmpty = runCatching {
            appContext.getSharedPreferences(LEGACY_SECURE_PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty()
        }.getOrDefault(false)
        if (rawLegacyEmpty) {
            val marked = vaultPrefs.edit().putBoolean(KEY_MIGRATED_FROM_TINK, true).commit()
            if (marked) {
                runCatching { appContext.deleteSharedPreferences(LEGACY_SECURE_PREFS_NAME) }
            }
            return marked
        }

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
        val allPersisted = runCatching {
            val masterKey = androidx.security.crypto.MasterKey.Builder(appContext)
                .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
                .build()
            val legacy = androidx.security.crypto.EncryptedSharedPreferences.create(
                appContext,
                LEGACY_SECURE_PREFS_NAME,
                masterKey,
                androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            var ok = true
            for (k in legacyKeys) {
                if (vaultPrefs.getString(k, null).isNullOrBlank()) {
                    val v = legacy.getString(k, "").orEmpty()
                    if (v.isNotEmpty() && !saveEncryptedSecret(k, v)) {
                        ok = false
                    }
                }
            }
            ok
        }.getOrDefault(false)

        if (allPersisted) {
            val marked = vaultPrefs.edit().putBoolean(KEY_MIGRATED_FROM_TINK, true).commit()
            if (marked) {
                runCatching { appContext.deleteSharedPreferences(LEGACY_SECURE_PREFS_NAME) }
            }
            return marked
        }
        return false
    }

    @Suppress("DEPRECATION")
    @SuppressLint("ApplySharedPref")
    private fun clearLegacyEncryptedKeys(keys: List<String>) = synchronized(vaultLock) {
        val rawEmpty = runCatching {
            appContext.getSharedPreferences(LEGACY_SECURE_PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty()
        }.getOrDefault(true)
        if (rawEmpty) return@synchronized

        runCatching {
            val masterKey = androidx.security.crypto.MasterKey.Builder(appContext)
                .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
                .build()
            val legacy = androidx.security.crypto.EncryptedSharedPreferences.create(
                appContext,
                LEGACY_SECURE_PREFS_NAME,
                masterKey,
                androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            val editor = legacy.edit()
            var removedAny = false
            for (k in keys) {
                if (legacy.contains(k)) {
                    editor.remove(k)
                    removedAny = true
                }
            }
            if (removedAny) {
                editor.commit()
            }
            if (legacy.all.isEmpty()) {
                appContext.deleteSharedPreferences(LEGACY_SECURE_PREFS_NAME)
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    private fun migrateLegacyPlaintextPiiDrafts(): Boolean {
        var allMigrated = true
        var anyRemoved = false
        val plainEditor = prefs.edit()
        for (key in ENCRYPTED_DRAFT_KEYS) {
            if (prefs.contains(key)) {
                val legacyVal = prefs.getString(key, "").orEmpty()
                when {
                    legacyVal.isEmpty() -> {
                        plainEditor.remove(key)
                        anyRemoved = true
                    }
                    !vaultPrefs.getString(key, null).isNullOrBlank() -> {
                        plainEditor.remove(key)
                        anyRemoved = true
                    }
                    saveEncryptedSecret(key, legacyVal) -> {
                        plainEditor.remove(key)
                        anyRemoved = true
                    }
                    else -> {
                        // Preserve plaintext draft until Keystore encryption succeeds
                        allMigrated = false
                    }
                }
            }
        }
        if (anyRemoved) {
            plainEditor.commit()
        }
        return allMigrated
    }

    @SuppressLint("ApplySharedPref")
    private fun migrateLegacyUiDrafts(): Boolean {
        val uiPrefs = runCatching {
            appContext.getSharedPreferences(LEGACY_UI_DRAFT_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return true

        if (uiPrefs.all.isEmpty()) {
            runCatching { appContext.deleteSharedPreferences(LEGACY_UI_DRAFT_PREFS_NAME) }
            return true
        }

        if (!uiPrefs.contains(KEY_DRAFT_RECEIPT_VEH)) {
            return true
        }

        val legacyVal = uiPrefs.getString(KEY_DRAFT_RECEIPT_VEH, "").orEmpty()
        val migrated = when {
            legacyVal.isEmpty() -> true
            !vaultPrefs.getString(KEY_DRAFT_RECEIPT_VEH, null).isNullOrBlank() -> true
            else -> saveEncryptedSecret(KEY_DRAFT_RECEIPT_VEH, legacyVal)
        }
        if (!migrated) {
            // Preserve legacy draft until Keystore encryption succeeds
            return false
        }
        val removed = uiPrefs.edit().remove(KEY_DRAFT_RECEIPT_VEH).commit()
        if (removed && uiPrefs.all.isEmpty()) {
            runCatching { appContext.deleteSharedPreferences(LEGACY_UI_DRAFT_PREFS_NAME) }
        }
        return removed
    }

    companion object {
        private val vaultLock = Any()
        private val secretMemoryCache = ConcurrentHashMap<String, String>()
        private val dirtyInMemoryKeys = ConcurrentHashMap.newKeySet<String>()
        private val permanentlyUnreadableKeys = ConcurrentHashMap.newKeySet<String>()
        @Volatile
        private var migratedFromLegacyEncryptedPrefs: Boolean = false
        @Volatile
        private var legacyFallbackCleaned: Boolean = false

        private const val PLAIN_PREFS_NAME = "vltd_app_prefs"
        private const val VAULT_PREFS_NAME = "vltd_vault_prefs"
        private const val LEGACY_SECURE_PREFS_NAME = "vltd_secure_prefs"
        private const val LEGACY_FALLBACK_PREFS_NAME = "vltd_secure_fallback"
        private const val LEGACY_UI_DRAFT_PREFS_NAME = "vltd_ui_drafts"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val VAULT_KEY_ALIAS = "vltd_aes_gcm_vault_key_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val BLOB_V2_PREFIX = "v2:"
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
        private const val KEY_DRAFT_RECEIPT_VEH = "draft_receipt_veh"
        private const val KEY_DRAFT_IMEI = "draft_imei"
        private const val KEY_DRAFT_ACTV_CODE = "draft_actv_code"
        private const val KEY_DRAFT_CUST_NAME = "draft_cust_name"
        private const val KEY_DRAFT_CUST_MOBILE = "draft_cust_mobile"
        private const val KEY_DRAFT_PDF_PATH = "draft_pdf_path"
        private const val KEY_AUDIT_LOGS = "audit_logs"

        private const val KEY_SIM_HOST = "sim_host"
        private const val KEY_SIM_PRIMARY_PORT = "sim_primary_port"
        private const val KEY_SIM_EMERGENCY_PORT = "sim_emergency_port"
        private const val KEY_SIM_INTERVAL_SEC = "sim_interval_sec"
        private const val KEY_SIM_RTO_CODE = "sim_rto_code"
        private const val KEY_SIM_LAT = "sim_lat"
        private const val KEY_SIM_LON = "sim_lon"
        private const val KEY_SIM_VENDOR = "sim_vendor"
        private const val KEY_SIM_FIRMWARE = "sim_firmware"
        private const val KEY_AUTO_SIMULATE_PACKETS = "auto_simulate_packets"
        private const val KEY_GPSBULL_OTA_ENABLED = "gpsbull_ota_enabled"

        private val ENCRYPTED_DRAFT_KEYS = listOf(
            KEY_DRAFT_RAW_DETAILS,
            KEY_DRAFT_CUST_NAME,
            KEY_DRAFT_CUST_MOBILE,
            KEY_DRAFT_ACTV_CODE,
            KEY_DRAFT_IMEI,
            KEY_DRAFT_VAHAN_SERIAL,
            KEY_DRAFT_OLD_REG,
            KEY_DRAFT_CHASSIS,
            KEY_DRAFT_ENGINE5,
            KEY_DRAFT_ACT_VEH,
            KEY_DRAFT_RECEIPT_VEH
        )
    }
}
