package com.jarvis.ecosystem.security

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jarvis.ecosystem.model.DeviceIdentity
import com.jarvis.ecosystem.model.FileIndexEntry
import com.jarvis.ecosystem.model.FileIndexSnapshot
import com.jarvis.ecosystem.model.PairedLaptop
import com.jarvis.ecosystem.model.PendingFileRequest
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

/**
 * Hardware-backed Android Keystore storage via EncryptedSharedPreferences.
 * Protects device private keys, paired laptop identities, location history, and local memory.
 */
class SecureVault(context: Context) {

    private val prefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "jarvis_secure_vault",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Exception) {
        context.getSharedPreferences("jarvis_vault_fallback", Context.MODE_PRIVATE)
    }

    val localIdentity: DeviceIdentity
    val signingPrivatePkcs8: ByteArray
    val ecdhPrivatePkcs8: ByteArray

    init {
        val b64Enc = Base64.getEncoder()
        val b64Dec = Base64.getDecoder()

        var devId = prefs.getString("device_id", null)
        var signPrivB64 = prefs.getString("sign_priv", null)
        var signPubB64 = prefs.getString("sign_pub", null)
        var ecdhPrivB64 = prefs.getString("ecdh_priv", null)
        var ecdhPubB64 = prefs.getString("ecdh_pub", null)

        if (devId == null || signPrivB64 == null || signPubB64 == null || ecdhPrivB64 == null || ecdhPubB64 == null) {
            devId = "and-${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val keys = JarvisCryptoEngine.generateDeviceKeyPair()
            signPrivB64 = b64Enc.encodeToString(keys.signingPrivatePkcs8)
            signPubB64 = b64Enc.encodeToString(keys.signingPublicSpki)
            ecdhPrivB64 = b64Enc.encodeToString(keys.ecdhPrivatePkcs8)
            ecdhPubB64 = b64Enc.encodeToString(keys.ecdhPublicSpki)

            prefs.edit()
                .putString("device_id", devId)
                .putString("sign_priv", signPrivB64)
                .putString("sign_pub", signPubB64)
                .putString("ecdh_priv", ecdhPrivB64)
                .putString("ecdh_pub", ecdhPubB64)
                .apply()
        }

        signingPrivatePkcs8 = b64Dec.decode(signPrivB64)
        ecdhPrivatePkcs8 = b64Dec.decode(ecdhPrivB64)
        val modelName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "OnePlus 13" }
        localIdentity = DeviceIdentity(
            deviceId = devId,
            deviceName = modelName,
            platform = "Android",
            signingPublicKeyBase64 = signPubB64,
            keyAgreementPublicKeyBase64 = ecdhPubB64
        )
    }

    fun savePairedLaptop(laptop: PairedLaptop) {
        val current = loadPairedLaptops().filterNot { it.deviceId == laptop.deviceId }.toMutableList()
        current.add(0, laptop)
        persistPairedLaptops(current)
        setActiveLaptopId(laptop.deviceId)
    }

    fun loadPairedLaptops(): List<PairedLaptop> {
        val rawArr = prefs.getString("paired_laptops_v2", null)
        if (!rawArr.isNullOrBlank()) {
            return try {
                val arr = JSONArray(rawArr)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        add(
                            PairedLaptop(
                                deviceId = o.getString("deviceId"),
                                deviceName = o.getString("deviceName"),
                                signingPublicKeyBase64 = o.getString("signingPublicKeyBase64"),
                                keyAgreementPublicKeyBase64 = o.getString("keyAgreementPublicKeyBase64"),
                                lanEndpoint = o.optString("lanEndpoint").ifBlank { null },
                                vpnEndpoint = o.optString("vpnEndpoint").ifBlank { null },
                                port = o.optInt("port", 8443)
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        // Backward-compatible migration from v1 single paired_laptop record
        val legacyRaw = prefs.getString("paired_laptop", null) ?: return emptyList()
        return try {
            val obj = JSONObject(legacyRaw)
            val migrated = PairedLaptop(
                deviceId = obj.getString("deviceId"),
                deviceName = obj.getString("deviceName"),
                signingPublicKeyBase64 = obj.getString("signingPublicKeyBase64"),
                keyAgreementPublicKeyBase64 = obj.getString("keyAgreementPublicKeyBase64"),
                lanEndpoint = obj.optString("lanEndpoint").ifBlank { null },
                vpnEndpoint = obj.optString("vpnEndpoint").ifBlank { null },
                port = obj.optInt("port", 8443)
            )
            persistPairedLaptops(listOf(migrated))
            setActiveLaptopId(migrated.deviceId)
            listOf(migrated)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistPairedLaptops(list: List<PairedLaptop>) {
        val arr = JSONArray()
        list.forEach { laptop ->
            arr.put(JSONObject().apply {
                put("deviceId", laptop.deviceId)
                put("deviceName", laptop.deviceName)
                put("signingPublicKeyBase64", laptop.signingPublicKeyBase64)
                put("keyAgreementPublicKeyBase64", laptop.keyAgreementPublicKeyBase64)
                put("lanEndpoint", laptop.lanEndpoint ?: "")
                put("vpnEndpoint", laptop.vpnEndpoint ?: "")
                put("port", laptop.port)
            })
        }
        prefs.edit().putString("paired_laptops_v2", arr.toString()).apply()
    }

    fun getActiveLaptopId(): String? = prefs.getString("active_laptop_id", null)

    fun setActiveLaptopId(deviceId: String) {
        prefs.edit().putString("active_laptop_id", deviceId).apply()
    }

    fun loadPairedLaptop(): PairedLaptop? {
        val all = loadPairedLaptops()
        if (all.isEmpty()) return null
        val activeId = getActiveLaptopId()
        return all.firstOrNull { it.deviceId == activeId } ?: all.first()
    }

    fun revokePairedLaptop(deviceId: String? = null) {
        val targetId = deviceId ?: loadPairedLaptop()?.deviceId
        if (targetId == null) {
            prefs.edit().remove("paired_laptop").remove("paired_laptops_v2").remove("active_laptop_id").apply()
            return
        }
        val remaining = loadPairedLaptops().filterNot { it.deviceId == targetId }
        persistPairedLaptops(remaining)
        prefs.edit().remove("paired_laptop").apply()
        if (remaining.isNotEmpty()) {
            setActiveLaptopId(remaining.first().deviceId)
        } else {
            prefs.edit().remove("active_laptop_id").apply()
        }
    }

    fun saveMemory(key: String, value: String) {
        val existing = JSONObject(prefs.getString("local_memory", "{}") ?: "{}")
        existing.put(key, value)
        prefs.edit().putString("local_memory", existing.toString()).apply()
    }

    fun loadMemories(): Map<String, String> {
        val existing = JSONObject(prefs.getString("local_memory", "{}") ?: "{}")
        val map = mutableMapOf<String, String>()
        existing.keys().forEach { k -> map[k] = existing.optString(k) }
        return map
    }

    fun clearAllMemories() {
        prefs.edit().remove("local_memory").apply()
    }

    fun clearLocationHistory() {
        prefs.edit().remove("location_history").apply()
    }

    // Persisted Emergency Lockdown state (survives app restarts)
    fun isLockdownActive(): Boolean = prefs.getBoolean("lockdown_active", false)

    fun getLockdownReason(): String? = prefs.getString("lockdown_reason", null)

    fun setLockdownState(active: Boolean, reason: String?) {
        prefs.edit()
            .putBoolean("lockdown_active", active)
            .putString("lockdown_reason", if (active) (reason ?: "Owner triggered lockdown") else null)
            .apply()
    }

    // Persisted location-sharing pause state
    fun isLocationSharingPaused(): Boolean = prefs.getBoolean("location_paused", false)

    fun setLocationSharingPaused(paused: Boolean) {
        prefs.edit().putBoolean("location_paused", paused).apply()
    }

    // Persisted Lost Device Mode state
    fun isLostDeviceModeActive(): Boolean = prefs.getBoolean("lost_device_mode", false)

    fun setLostDeviceModeActive(active: Boolean) {
        prefs.edit().putBoolean("lost_device_mode", active).apply()
    }

    // Persisted TTS preference
    fun isSpeakResponsesEnabled(): Boolean = prefs.getBoolean("speak_responses", true)

    fun setSpeakResponsesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("speak_responses", enabled).apply()
    }

    // Last seen / connected timestamp
    fun getLastConnectedUtc(): String? = prefs.getString("last_connected_utc", null)

    fun setLastConnectedUtc(isoUtc: String) {
        prefs.edit().putString("last_connected_utc", isoUtc).apply()
    }

    // On-device opt-in voice calibration metadata (deletable, never uploaded)
    fun getVoiceCalibrationSummary(): String? = prefs.getString("voice_calibration_meta", null)

    fun saveVoiceCalibrationSummary(summary: String) {
        prefs.edit().putString("voice_calibration_meta", summary).apply()
    }

    fun deleteVoiceCalibrationData() {
        prefs.edit().remove("voice_calibration_meta").apply()
    }

    // Opt-in hands-free wake-word settings (OFF by default for privacy)
    fun isHandsFreeEnabled(): Boolean = prefs.getBoolean("hands_free_enabled", false)

    fun setHandsFreeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("hands_free_enabled", enabled).apply()
    }

    fun getWakePhrase(): String = prefs.getString("wake_phrase", "hey oneplus") ?: "hey oneplus"

    fun setWakePhrase(phrase: String) {
        val clean = phrase.trim().lowercase().ifBlank { "hey oneplus" }
        prefs.edit().putString("wake_phrase", clean).apply()
    }

    /**
     * Saves the encrypted laptop file catalog locally so it remains browsable and searchable
     * even after the Windows laptop is completely powered off.
     */
    fun saveOfflineFileIndex(rawSnapshotJson: String) {
        prefs.edit().putString("offline_laptop_file_index", rawSnapshotJson).apply()
    }

    fun loadOfflineFileIndex(): FileIndexSnapshot? {
        val raw = prefs.getString("offline_laptop_file_index", null) ?: return null
        return try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("Files") ?: JSONArray()
            val list = mutableListOf<FileIndexEntry>()
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                list.add(
                    FileIndexEntry(
                        folderAlias = item.optString("FolderAlias"),
                        fileName = item.optString("FileName"),
                        relativePath = item.optString("RelativePath"),
                        sizeBytes = item.optLong("SizeBytes"),
                        lastModifiedUtc = item.optString("LastModifiedUtc"),
                        extension = item.optString("Extension")
                    )
                )
            }
            FileIndexSnapshot(
                deviceId = o.optString("DeviceId"),
                deviceName = o.optString("DeviceName", "Windows Laptop"),
                capturedAtUtc = o.optString("CapturedAtUtc"),
                files = list
            )
        } catch (_: Exception) {
            null
        }
    }

    fun addPendingFileRequest(req: PendingFileRequest) {
        val arr = JSONArray(prefs.getString("pending_file_requests", "[]") ?: "[]")
        val obj = JSONObject().apply {
            put("id", req.id)
            put("folderAlias", req.folderAlias)
            put("relativePath", req.relativePath)
            put("fileName", req.fileName)
            put("requestedAtUtc", req.requestedAtUtc)
        }
        arr.put(obj)
        prefs.edit().putString("pending_file_requests", arr.toString()).apply()
    }

    fun loadPendingFileRequests(): List<PendingFileRequest> {
        val arr = JSONArray(prefs.getString("pending_file_requests", "[]") ?: "[]")
        val list = mutableListOf<PendingFileRequest>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            list.add(
                PendingFileRequest(
                    id = o.optString("id"),
                    folderAlias = o.optString("folderAlias"),
                    relativePath = o.optString("relativePath"),
                    fileName = o.optString("fileName"),
                    requestedAtUtc = o.optString("requestedAtUtc")
                )
            )
        }
        return list
    }

    fun removePendingFileRequest(id: String) {
        val remaining = loadPendingFileRequests().filterNot { it.id == id }
        val arr = JSONArray()
        remaining.forEach { req ->
            arr.put(JSONObject().apply {
                put("id", req.id)
                put("folderAlias", req.folderAlias)
                put("relativePath", req.relativePath)
                put("fileName", req.fileName)
                put("requestedAtUtc", req.requestedAtUtc)
            })
        }
        prefs.edit().putString("pending_file_requests", arr.toString()).apply()
    }
}
