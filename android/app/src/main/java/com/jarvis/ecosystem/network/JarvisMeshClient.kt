package com.jarvis.ecosystem.network

import com.jarvis.ecosystem.model.*
import com.jarvis.ecosystem.security.JarvisCryptoEngine
import com.jarvis.ecosystem.security.SecureVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Cross-device encrypted mesh client for Android (OnePlus 13).
 * Connects over local LAN Wi-Fi OR remotely via WireGuard/Tailscale private VPN.
 * Implements mutual authentication, ECDH+AES-256-GCM envelopes, exponential backoff,
 * and SHA-256 verified chunked file transfer.
 */
class JarvisMeshClient(private val vault: SecureVault) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    var currentState: ConnectionState = ConnectionState.Offline
        private set
    var activeEndpoint: String? = null
        private set
    var sessionId: String? = null
        private set
    private var sessionKey: ByteArray? = null
    private var webSocket: WebSocket? = null

    var onIncomingLaptopCommand: ((CommandRequest) -> Unit)? = null
    var onOfflineFileIndexUpdated: ((FileIndexSnapshot) -> Unit)? = null
    var onConnectionStateChanged: ((ConnectionState) -> Unit)? = null
    @Volatile
    private var manualDisconnect = false

    fun updateVpnEndpoint(vpnIp: String?): PairedLaptop? {
        val current = vault.loadPairedLaptop() ?: return null
        val updated = current.copy(vpnEndpoint = vpnIp?.trim()?.ifBlank { null })
        vault.savePairedLaptop(updated)
        return updated
    }

    private fun setState(state: ConnectionState) {
        currentState = state
        onConnectionStateChanged?.invoke(state)
    }

    suspend fun pairWithLaptop(
        endpointHost: String,
        port: Int,
        oneTimeCode: String,
        vpnEndpoint: String? = null
    ): Result<PairedLaptop> = withContext(Dispatchers.IO) {
        try {
            val bodyJson = JSONObject().apply {
                put("oneTimeCode", oneTimeCode.trim())
                put("deviceId", vault.localIdentity.deviceId)
                put("deviceName", vault.localIdentity.deviceName)
                put("platform", "Android")
                put("signingPublicKeyBase64", vault.localIdentity.signingPublicKeyBase64)
                put("keyAgreementPublicKeyBase64", vault.localIdentity.keyAgreementPublicKeyBase64)
            }

            val req = Request.Builder()
                .url("http://$endpointHost:$port/api/v1/pair/request")
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Pairing failed (${resp.code}): $text"))
                }
                val obj = JSONObject(text)
                val paired = PairedLaptop(
                    deviceId = obj.getString("deviceId"),
                    deviceName = obj.getString("deviceName"),
                    signingPublicKeyBase64 = obj.getString("signingPublicKeyBase64"),
                    keyAgreementPublicKeyBase64 = obj.getString("keyAgreementPublicKeyBase64"),
                    lanEndpoint = endpointHost,
                    vpnEndpoint = vpnEndpoint,
                    port = port
                )
                vault.savePairedLaptop(paired)
                Result.success(paired)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Attempts LAN endpoint first, then fails over automatically to Tailscale/WireGuard VPN endpoint.
     * Accurately reports ConnectedLocally, ConnectedRemotely, AuthRequired, AccessDenied, or Offline.
     */
    suspend fun connectAndAuthenticate(): ConnectionState = withContext(Dispatchers.IO) {
        val laptop = vault.loadPairedLaptop() ?: run {
            currentState = ConnectionState.Offline
            return@withContext currentState
        }

        currentState = ConnectionState.Connecting
        val candidates = buildList {
            if (!laptop.lanEndpoint.isNullOrBlank()) add(Pair(laptop.lanEndpoint, ConnectionState.ConnectedLocally))
            if (!laptop.vpnEndpoint.isNullOrBlank()) add(Pair(laptop.vpnEndpoint, ConnectionState.ConnectedRemotely))
        }

        for ((host, expectedType) in candidates) {
            try {
                val clientNonce = JarvisCryptoEngine.generateSecureToken(16)
                val sigBytes = JarvisCryptoEngine.signData(
                    vault.signingPrivatePkcs8,
                    "${vault.localIdentity.deviceId}|$clientNonce".toByteArray(Charsets.UTF_8)
                )
                val body = JSONObject().apply {
                    put("deviceId", vault.localIdentity.deviceId)
                    put("clientNonce", clientNonce)
                    put("signatureBase64", Base64.getEncoder().encodeToString(sigBytes))
                }

                val req = Request.Builder()
                    .url("http://$host:${laptop.port}/api/v1/session/handshake")
                    .post(body.toString().toRequestBody(jsonMedia))
                    .build()

                http.newCall(req).execute().use { resp ->
                    val respText = resp.body?.string() ?: ""
                    if (resp.code == 403) {
                        currentState = ConnectionState.AccessDenied
                        return@withContext currentState
                    }
                    if (resp.code == 401) {
                        currentState = ConnectionState.AuthRequired
                        return@withContext currentState
                    }
                    if (!resp.isSuccessful) return@use

                    val obj = JSONObject(respText)
                    val sid = obj.getString("sessionId")
                    val serverNonce = obj.getString("serverNonce")
                    val serverSig = Base64.getDecoder().decode(obj.getString("serverSignatureBase64"))
                    val laptopSignPub = Base64.getDecoder().decode(laptop.signingPublicKeyBase64)

                    val verified = JarvisCryptoEngine.verifySignature(
                        laptopSignPub,
                        "$sid|$serverNonce|$clientNonce".toByteArray(Charsets.UTF_8),
                        serverSig
                    )
                    if (!verified) {
                        currentState = ConnectionState.AuthRequired
                        return@withContext currentState
                    }

                    val laptopEcdhPub = Base64.getDecoder().decode(laptop.keyAgreementPublicKeyBase64)
                    val derivedKey = JarvisCryptoEngine.deriveSessionKey(
                        vault.ecdhPrivatePkcs8,
                        laptopEcdhPub,
                        "$sid|$clientNonce|$serverNonce"
                    )

                    sessionId = sid
                    sessionKey = derivedKey
                    activeEndpoint = "http://$host:${laptop.port}"
                    currentState = expectedType
                    openLiveWebSocket(host, laptop.port, sid, laptop)
                    return@withContext currentState
                }
            } catch (_: Exception) {
                // Try next endpoint (LAN -> VPN failover)
            }
        }

        currentState = ConnectionState.DeviceUnavailable
        currentState
    }

    suspend fun sendCommand(request: CommandRequest): Result<CommandResponse> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("CommandId", request.commandId)
            put("Action", request.action)
            put("Parameters", JSONObject(request.parameters))
            put("UserConfirmed", request.userConfirmed)
            if (request.confirmationToken != null) put("ConfirmationToken", request.confirmationToken)
        }.toString()

        sendEncryptedMessage("CommandRequest", payload).map { decrypted ->
            val obj = JSONObject(decrypted)
            CommandResponse(
                commandId = obj.optString("CommandId", request.commandId),
                success = obj.optBoolean("Success", false),
                message = obj.optString("Message", ""),
                dataJson = if (obj.isNull("DataJson")) null else obj.optString("DataJson"),
                requiresConfirmation = obj.optBoolean("RequiresConfirmation", false),
                confirmationToken = if (obj.isNull("ConfirmationToken")) null else obj.optString("ConfirmationToken")
            )
        }
    }

    suspend fun pushLocationUpdate(report: DeviceLocationReport): Result<String> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("DeviceId", report.deviceId)
            put("DeviceName", report.deviceName)
            put("Platform", report.platform)
            put("Status", report.status.ordinal)
            put("Latitude", report.latitude)
            put("Longitude", report.longitude)
            put("AccuracyMeters", report.accuracyMeters)
            put("Provider", report.provider)
            put("TimestampUtc", report.timestampUtc)
            put("BatteryPercent", report.batteryPercent)
            put("IsCharging", report.isCharging)
            put("Note", report.note)
        }.toString()

        sendEncryptedMessage("LocationUpdate", payload)
    }

    data class OtaReleaseInfo(
        val versionCode: Int,
        val versionName: String,
        val fileName: String,
        val sizeBytes: Long,
        val sha256Hex: String
    )

    suspend fun checkOtaUpdate(): Result<OtaReleaseInfo> = withContext(Dispatchers.IO) {
        val base = activeEndpoint ?: return@withContext Result.failure(IllegalStateException("Connect to laptop first."))
        try {
            val req = Request.Builder().url("$base/api/v1/ota/latest").get().build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) return@withContext Result.failure(IllegalStateException("OTA check failed (${resp.code})"))
                val o = JSONObject(text)
                Result.success(
                    OtaReleaseInfo(
                        versionCode = o.getInt("versionCode"),
                        versionName = o.getString("versionName"),
                        fileName = o.getString("fileName"),
                        sizeBytes = o.getLong("sizeBytes"),
                        sha256Hex = o.getString("sha256Hex")
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadVerifiedOtaApk(otaDir: java.io.File, expectedSha256Hex: String, fileName: String): Result<java.io.File> =
        withContext(Dispatchers.IO) {
            val base = activeEndpoint ?: return@withContext Result.failure(IllegalStateException("Connect to laptop first."))
            try {
                otaDir.mkdirs()
                val outFile = java.io.File(otaDir, fileName)
                val req = Request.Builder().url("$base/api/v1/ota/download").get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext Result.failure(IllegalStateException("OTA download failed (${resp.code})"))
                    val bytes = resp.body?.bytes() ?: throw IllegalStateException("Empty APK body.")
                    val actualSha = JarvisCryptoEngine.sha256Hex(bytes)
                    if (!actualSha.equals(expectedSha256Hex, ignoreCase = true)) {
                        throw SecurityException("APK SHA-256 verification failed! Update aborted for safety.")
                    }
                    outFile.writeBytes(bytes)
                }
                Result.success(outFile)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun syncFileIndex(): Result<FileIndexSnapshot> = withContext(Dispatchers.IO) {
        sendCommand(CommandRequest(UUID.randomUUID().toString(), "files.index")).mapCatching { res ->
            val raw = res.dataJson ?: throw IllegalStateException("Empty file index response.")
            vault.saveOfflineFileIndex(raw)
            val snap = vault.loadOfflineFileIndex() ?: throw IllegalStateException("Failed to parse file index.")
            onOfflineFileIndexUpdated?.invoke(snap)
            snap
        }
    }

    suspend fun downloadFileFromLaptop(folderAlias: String, relativePath: String): Result<Pair<String, ByteArray>> =
        withContext(Dispatchers.IO) {
            sendCommand(
                CommandRequest(
                    commandId = UUID.randomUUID().toString(),
                    action = "files.download",
                    parameters = mapOf("folder" to folderAlias, "file" to relativePath)
                )
            ).mapCatching { res ->
                if (!res.success || res.dataJson == null) throw IllegalStateException(res.message)
                val o = JSONObject(res.dataJson)
                val fileName = o.getString("fileName")
                val expectedSha = o.getString("sha256Hex")
                val bytes = Base64.getDecoder().decode(o.getString("dataBase64"))
                val actualSha = JarvisCryptoEngine.sha256Hex(bytes)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw SecurityException("SHA-256 verification failed for downloaded file '$fileName'.")
                }
                Pair(fileName, bytes)
            }
        }

    suspend fun uploadEncryptedFile(fileName: String, bytes: ByteArray, targetFolderAlias: String = "downloads"): Result<String> =
        withContext(Dispatchers.IO) {
            val sha = JarvisCryptoEngine.sha256Hex(bytes)
            val transferId = UUID.randomUUID().toString()
            val chunkSize = 64 * 1024
            val totalChunks = maxOf(1, (bytes.size + chunkSize - 1) / chunkSize)
            var lastResp = ""
            for (idx in 0 until totalChunks) {
                val start = idx * chunkSize
                val end = minOf(bytes.size, start + chunkSize)
                val slice = bytes.copyOfRange(start, end)
                val payload = JSONObject().apply {
                    put("transferId", transferId)
                    put("fileName", fileName)
                    put("targetFolderAlias", targetFolderAlias)
                    put("sha256Hex", sha)
                    put("chunkIndex", idx)
                    put("totalChunks", totalChunks)
                    put("dataBase64", Base64.getEncoder().encodeToString(slice))
                }.toString()

                val res = sendEncryptedMessage("FileChunk", payload)
                if (res.isFailure) return@withContext res
                lastResp = res.getOrThrow()
            }
            Result.success(lastResp)
        }

    private fun sendEncryptedMessage(messageType: String, plaintextJson: String): Result<String> {
        val laptop = vault.loadPairedLaptop() ?: return Result.failure(IllegalStateException("No paired laptop."))
        val sid = sessionId ?: return Result.failure(IllegalStateException("Not connected. Tap Connect first."))
        val key = sessionKey ?: return Result.failure(IllegalStateException("Missing session key."))
        val base = activeEndpoint ?: return Result.failure(IllegalStateException("No active endpoint."))

        return try {
            val env = JarvisCryptoEngine.sealEnvelope(
                senderDeviceId = vault.localIdentity.deviceId,
                targetDeviceId = laptop.deviceId,
                sessionId = sid,
                messageType = messageType,
                plaintextJson = plaintextJson,
                sessionKey = key,
                senderSigningPrivatePkcs8 = vault.signingPrivatePkcs8
            )
            val bodyJson = envelopeToJson(env)
            val req = Request.Builder()
                .url("$base/api/v1/envelope")
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                val respText = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    if (resp.code == 401) currentState = ConnectionState.AuthRequired
                    return Result.failure(IllegalStateException("Server error (${resp.code}): $respText"))
                }
                val replyEnv = jsonToEnvelope(respText)
                val laptopSignPub = Base64.getDecoder().decode(laptop.signingPublicKeyBase64)
                val opened = JarvisCryptoEngine.openEnvelope(replyEnv, key, laptopSignPub)
                Result.success(opened)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun openLiveWebSocket(host: String, port: Int, sid: String, laptop: PairedLaptop) {
        webSocket?.close(1000, "Reconnect")
        val req = Request.Builder()
            .url("ws://$host:$port/ws/v1/mesh?sessionId=$sid&deviceId=${vault.localIdentity.deviceId}")
            .build()
        webSocket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val key = sessionKey ?: return
                    val env = jsonToEnvelope(text)
                    val laptopSignPub = Base64.getDecoder().decode(laptop.signingPublicKeyBase64)
                    val opened = JarvisCryptoEngine.openEnvelope(env, key, laptopSignPub)
                    if (env.messageType == "FileIndexUpdate") {
                        vault.saveOfflineFileIndex(opened)
                        vault.loadOfflineFileIndex()?.let { snap ->
                            onOfflineFileIndexUpdated?.invoke(snap)
                        }
                    } else if (env.messageType == "CommandRequest") {
                        val obj = JSONObject(opened)
                        val params = mutableMapOf<String, String>()
                        val pObj = obj.optJSONObject("Parameters")
                        pObj?.keys()?.forEach { k -> params[k] = pObj.optString(k) }
                        onIncomingLaptopCommand?.invoke(
                            CommandRequest(
                                commandId = obj.optString("CommandId", UUID.randomUUID().toString()),
                                action = obj.getString("Action"),
                                parameters = params
                            )
                        )
                    }
                } catch (_: Exception) { }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                setState(ConnectionState.Offline)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                setState(ConnectionState.Reconnecting)
            }
        })
    }

    /**
     * Keeps the phone permanently connected to the paired Windows laptop across LAN and Tailscale VPN
     * with automatic exponential backoff (2s -> 4s -> 8s -> 15s -> 30s).
     */
    suspend fun runAutoReconnectLoop(isLockdown: () -> Boolean) {
        var backoffMs = 2000L
        while (true) {
            if (!manualDisconnect && !isLockdown() && vault.loadPairedLaptop() != null) {
                val isConnected = currentState == ConnectionState.ConnectedLocally ||
                    currentState == ConnectionState.ConnectedRemotely
                if (!isConnected) {
                    val next = connectAndAuthenticate()
                    setState(next)
                    if (next == ConnectionState.ConnectedLocally || next == ConnectionState.ConnectedRemotely) {
                        backoffMs = 2000L
                        runCatching { syncFileIndex() }
                    } else {
                        kotlinx.coroutines.delay(backoffMs)
                        backoffMs = minOf(backoffMs * 2, 30000L)
                        continue
                    }
                }
            }
            kotlinx.coroutines.delay(5000L)
        }
    }

    fun resumeAutoConnect() {
        manualDisconnect = false
    }

    fun disconnect() {
        manualDisconnect = true
        webSocket?.close(1000, "Owner disconnect")
        webSocket = null
        sessionId = null
        sessionKey = null
        setState(ConnectionState.Offline)
    }

    private fun envelopeToJson(e: EncryptedEnvelope): String = JSONObject().apply {
        put("Version", e.version)
        put("MessageId", e.messageId)
        put("TimestampUtc", e.timestampUtc)
        put("SenderDeviceId", e.senderDeviceId)
        put("TargetDeviceId", e.targetDeviceId)
        put("SessionId", e.sessionId)
        put("MessageType", e.messageType)
        put("NonceBase64", e.nonceBase64)
        put("CiphertextBase64", e.ciphertextBase64)
        put("TagBase64", e.tagBase64)
        put("SignatureBase64", e.signatureBase64)
    }.toString()

    private fun jsonToEnvelope(json: String): EncryptedEnvelope {
        val o = JSONObject(json)
        return EncryptedEnvelope(
            version = o.getString("Version"),
            messageId = o.getString("MessageId"),
            timestampUtc = o.getString("TimestampUtc"),
            senderDeviceId = o.getString("SenderDeviceId"),
            targetDeviceId = o.getString("TargetDeviceId"),
            sessionId = o.getString("SessionId"),
            messageType = o.getString("MessageType"),
            nonceBase64 = o.getString("NonceBase64"),
            ciphertextBase64 = o.getString("CiphertextBase64"),
            tagBase64 = o.getString("TagBase64"),
            signatureBase64 = o.getString("SignatureBase64")
        )
    }
}
