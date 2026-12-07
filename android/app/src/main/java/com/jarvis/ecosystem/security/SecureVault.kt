package com.jarvis.ecosystem.security

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jarvis.ecosystem.model.DeviceIdentity
import com.jarvis.ecosystem.model.PairedLaptop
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
        val obj = JSONObject().apply {
            put("deviceId", laptop.deviceId)
            put("deviceName", laptop.deviceName)
            put("signingPublicKeyBase64", laptop.signingPublicKeyBase64)
            put("keyAgreementPublicKeyBase64", laptop.keyAgreementPublicKeyBase64)
            put("lanEndpoint", laptop.lanEndpoint ?: "")
            put("vpnEndpoint", laptop.vpnEndpoint ?: "")
            put("port", laptop.port)
        }
        prefs.edit().putString("paired_laptop", obj.toString()).apply()
    }

    fun loadPairedLaptop(): PairedLaptop? {
        val raw = prefs.getString("paired_laptop", null) ?: return null
        return try {
            val obj = JSONObject(raw)
            PairedLaptop(
                deviceId = obj.getString("deviceId"),
                deviceName = obj.getString("deviceName"),
                signingPublicKeyBase64 = obj.getString("signingPublicKeyBase64"),
                keyAgreementPublicKeyBase64 = obj.getString("keyAgreementPublicKeyBase64"),
                lanEndpoint = obj.optString("lanEndpoint").ifBlank { null },
                vpnEndpoint = obj.optString("vpnEndpoint").ifBlank { null },
                port = obj.optInt("port", 8443)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun revokePairedLaptop() {
        prefs.edit().remove("paired_laptop").apply()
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
}
