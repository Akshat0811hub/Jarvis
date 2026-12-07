package com.jarvis.ecosystem.pairing

import com.jarvis.ecosystem.model.PairedLaptop
import org.json.JSONObject
import java.time.Instant

data class ParsedPairingOffer(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val signingPublicKeyBase64: String,
    val keyAgreementPublicKeyBase64: String,
    val oneTimeCode: String,
    val lanEndpoint: String?,
    val vpnEndpoint: String?,
    val port: Int,
    val expiresAtUtc: Instant
)

sealed class QrParseResult {
    data class Valid(val offer: ParsedPairingOffer) : QrParseResult()
    data class Expired(val offer: ParsedPairingOffer) : QrParseResult()
    data class Invalid(val reason: String) : QrParseResult()
}

/**
 * Parses and validates the exact Windows JARVIS Companion QR PairingOffer JSON payload
 * and verifies that the paired laptop's returned cryptographic identity matches the scanned QR.
 */
object PairingQrParser {

    fun parse(rawQrText: String, nowUtc: Instant = Instant.now()): QrParseResult {
        return try {
            val o = JSONObject(rawQrText.trim())
            val deviceId = o.optString("DeviceId").ifBlank { o.optString("deviceId") }
            val deviceName = o.optString("DeviceName").ifBlank { o.optString("deviceName", "Windows Laptop") }
            val platform = o.optString("Platform").ifBlank { o.optString("platform", "Windows") }
            val signPub = o.optString("SigningPublicKeyBase64").ifBlank { o.optString("signingPublicKeyBase64") }
            val ecdhPub = o.optString("KeyAgreementPublicKeyBase64").ifBlank { o.optString("keyAgreementPublicKeyBase64") }
            val code = o.optString("OneTimeCode").ifBlank { o.optString("oneTimeCode") }
            val lan = o.optString("LanEndpoint").ifBlank { o.optString("lanEndpoint") }.ifBlank { null }
            val vpn = o.optString("VpnEndpoint").ifBlank { o.optString("vpnEndpoint") }.ifBlank { null }
            val port = if (o.has("Port")) o.optInt("Port", 8443) else o.optInt("port", 8443)
            val expRaw = o.optString("ExpiresAtUtc").ifBlank { o.optString("expiresAtUtc") }

            if (deviceId.isBlank() || signPub.isBlank() || ecdhPub.isBlank()) {
                return QrParseResult.Invalid("QR code is missing device cryptographic identity fields.")
            }
            if (!code.matches(Regex("^\\d{6}$"))) {
                return QrParseResult.Invalid("QR code has an invalid 6-digit pairing code.")
            }
            if (lan == null && vpn == null) {
                return QrParseResult.Invalid("QR code contains no reachable LAN or Tailscale endpoint.")
            }
            if (port !in 1..65535) {
                return QrParseResult.Invalid("QR code has an invalid port ($port).")
            }
            val expiresAt = runCatching { Instant.parse(expRaw) }.getOrNull()
                ?: return QrParseResult.Invalid("QR code has an invalid expiration timestamp.")

            val offer = ParsedPairingOffer(
                deviceId = deviceId,
                deviceName = deviceName,
                platform = platform,
                signingPublicKeyBase64 = signPub,
                keyAgreementPublicKeyBase64 = ecdhPub,
                oneTimeCode = code,
                lanEndpoint = lan,
                vpnEndpoint = vpn,
                port = port,
                expiresAtUtc = expiresAt
            )

            if (nowUtc.isAfter(expiresAt)) {
                QrParseResult.Expired(offer)
            } else {
                QrParseResult.Valid(offer)
            }
        } catch (e: Exception) {
            QrParseResult.Invalid("Not a valid J.A.R.V.I.S. pairing QR code (${e.message}).")
        }
    }

    /**
     * Ensures the device that responded to pairing has the exact identity and public keys
     * shown in the scanned Windows QR code (prevents MITM / wrong-host pairing).
     */
    fun verifyPairedIdentityMatchesOffer(offer: ParsedPairingOffer, paired: PairedLaptop): Boolean {
        return offer.deviceId == paired.deviceId &&
            offer.signingPublicKeyBase64 == paired.signingPublicKeyBase64 &&
            offer.keyAgreementPublicKeyBase64 == paired.keyAgreementPublicKeyBase64
    }
}
