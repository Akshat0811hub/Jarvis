package com.jarvis.ecosystem.network

import com.jarvis.ecosystem.model.*
import com.jarvis.ecosystem.pairing.PairingQrParser
import com.jarvis.ecosystem.pairing.ParsedPairingOffer
import com.jarvis.ecosystem.security.JarvisCryptoEngine
import com.jarvis.ecosystem.security.OtaReleaseManifest
import com.jarvis.ecosystem.security.OtaVerifier
import com.jarvis.ecosystem.security.SecureVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cross-device encrypted mesh client for Android.
 * Centrally enforces persisted Emergency Lockdown across pairing, reconnect, commands, and OTA.
 * Supports LAN <-> Tailscale/WireGuard failover, QR identity pinning, and streaming verified OTA.
 */
class JarvisMeshClient(private val vault: SecureVault) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    var currentState: ConnectionState = if (vault.isLockdownActive()) ConnectionState.AccessDenied else ConnectionState.Offline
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

    @Volatile
    var preferVpnRoute: Boolean = false

    @Volatile
    var lastFailureReason: String? = null
        private set

    @Volatile
    var sessionExpiresAtEpochMs: Long = 0L
        private set

    private val reconnectLoopRunning = AtomicBoolean(false)
    private val reconnectTrigger = Channel<Unit>(Channel.CONFLATED)

    val isPaused: Boolean
        get() = manualDisconnect

    fun isReconnectLoopActive(): Boolean = reconnectLoopRunning.get()

    fun displayStatusLabel(): String = when {
        vault.isLockdownActive() -> "Lockdown"
        manualDisconnect -> "Paused"
        currentState == ConnectionState.ConnectedLocally -> "Connected via LAN"
        currentState == ConnectionState.ConnectedRemotely -> "Connected via Tailscale"
        currentState == ConnectionState.Connecting || currentState == ConnectionState.Reconnecting -> "Reconnecting"
        else -> "Offline"
    }

    fun triggerImmediateReconnect(reason: String? = null) {
        if (manualDisconnect || vault.isLockdownActive() || vault.isLostDeviceModeActive()) return
        if (!reason.isNullOrBlank()) lastFailureReason = reason
        reconnectTrigger.trySend(Unit)
    }

    fun updateVpnEndpoint(vpnIp: String?): PairedLaptop? {
        val current = vault.loadPairedLaptop() ?: return null
        val updated = current.copy(vpnEndpoint = vpnIp?.trim()?.ifBlank { null })
        vault.savePairedLaptop(updated)
        return updated
    }

    suspend fun switchActiveLaptop(deviceId: String): ConnectionState {
        vault.setActiveLaptopId(deviceId)
        clearActiveTunnel(ConnectionState.Connecting, "Switching active laptop")
        manualDisconnect = false
        return connectAndAuthenticate()
    }

    private fun setState(state: ConnectionState) {
        currentState = state
        onConnectionStateChanged?.invoke(state)
    }

    /**
     * Triggers persisted Emergency Lockdown: closes live sockets, revokes session keys,
     * and blocks all remote pairing/reconnect/commands/OTA until OS owner verification.
     */
    fun triggerLockdown(reason: String) {
        vault.setLockdownState(true, reason)
        clearActiveTunnel(ConnectionState.AccessDenied, "Emergency Lockdown")
    }

    /**
     * Clears persisted lockdown ONLY after MainActivity completes OS-backed owner credential check.
     * Does not reuse any old session — forces a fresh handshake.
     */
    fun restoreAfterOwnerVerification() {
        vault.setLockdownState(false, null)
        manualDisconnect = false
        clearActiveTunnel(ConnectionState.Offline, "Restored after owner verification")
    }

    /**
     * Revokes active remote sessions when Lost Device Mode is activated.
     */
    fun revokeRemoteSessionsForLostMode() {
        clearActiveTunnel(ConnectionState.Offline, "Lost Device Mode activated")
    }

    private fun clearActiveTunnel(targetState: ConnectionState, closeReason: String) {
        webSocket?.close(1000, closeReason)
        webSocket = null
        sessionId = null
        sessionKey = null
        activeEndpoint = null
        setState(targetState)
    }

    suspend fun pairWithLaptop(
        endpointHost: String,
        port: Int,
        oneTimeCode: String,
        vpnEndpoint: String? = null,
        expectedQrOffer: ParsedPairingOffer? = null
    ): Result<PairedLaptop> = withContext(Dispatchers.IO) {
        if (vault.isLockdownActive()) {
            return@withContext Result.failure(SecurityException("Emergency Lockdown is active. Verify owner identity to restore access before pairing."))
        }

        val host = endpointHost.trim()
        if (host.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter your laptop's LAN or Tailscale IP address."))
        }
        val code = oneTimeCode.trim()
        if (!code.matches(Regex("^\\d{6}$"))) {
            return@withContext Result.failure(IllegalArgumentException("Enter the 6-digit one-time pairing code shown on Windows."))
        }

        try {
            val bodyJson = JSONObject().apply {
                put("oneTimeCode", code)
                put("deviceId", vault.localIdentity.deviceId)
                put("deviceName", vault.localIdentity.deviceName)
                put("platform", "Android")
                put("signingPublicKeyBase64", vault.localIdentity.signingPublicKeyBase64)
                put("keyAgreementPublicKeyBase64", vault.localIdentity.keyAgreementPublicKeyBase64)
            }

            val req = Request.Builder()
                .url("http://$host:$port/api/v1/pair/request")
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    val serverErr = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                    val friendly = when {
                        serverErr.contains("expired", true) -> "Pairing code expired. Generate a fresh QR/code on Windows."
                        serverErr.contains("invalid", true) -> "Wrong 6-digit pairing code. Check the code on Windows."
                        serverErr.contains("declined", true) -> "Pairing was declined on your Windows laptop."
                        serverErr.contains("lockdown", true) -> "Windows laptop is in Emergency Lockdown."
                        else -> serverErr.ifBlank { "Pairing failed (HTTP ${resp.code})." }
                    }
                    return@withContext Result.failure(IllegalStateException(friendly))
                }
                val obj = JSONObject(text)
                val paired = PairedLaptop(
                    deviceId = obj.getString("deviceId"),
                    deviceName = obj.getString("deviceName"),
                    signingPublicKeyBase64 = obj.getString("signingPublicKeyBase64"),
                    keyAgreementPublicKeyBase64 = obj.getString("keyAgreementPublicKeyBase64"),
                    lanEndpoint = host,
                    vpnEndpoint = vpnEndpoint?.trim()?.ifBlank { null },
                    port = port
                )

                // Verify returned laptop cryptographic identity matches scanned QR offer
                if (expectedQrOffer != null && !PairingQrParser.verifyPairedIdentityMatchesOffer(expectedQrOffer, paired)) {
                    return@withContext Result.failure(SecurityException("Laptop identity mismatch! The responding host does not match the scanned QR code."))
                }

                vault.savePairedLaptop(paired)
                manualDisconnect = false
                Result.success(paired)
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Could not reach $host:$port (${e.message}). Ensure both devices share Wi-Fi or Tailscale."))
        }
    }

    suspend fun connectAndAuthenticate(): ConnectionState = withContext(Dispatchers.IO) {
        if (vault.isLockdownActive()) {
            setState(ConnectionState.AccessDenied)
            return@withContext ConnectionState.AccessDenied
        }
        val laptop = vault.loadPairedLaptop() ?: run {
            setState(ConnectionState.Offline)
            return@withContext ConnectionState.Offline
        }

        setState(ConnectionState.Connecting)
        val candidates = buildList {
            if (preferVpnRoute) {
                if (!laptop.vpnEndpoint.isNullOrBlank()) add(Pair(laptop.vpnEndpoint, ConnectionState.ConnectedRemotely))
                if (!laptop.lanEndpoint.isNullOrBlank()) add(Pair(laptop.lanEndpoint, ConnectionState.ConnectedLocally))
            } else {
                if (!laptop.lanEndpoint.isNullOrBlank()) add(Pair(laptop.lanEndpoint, ConnectionState.ConnectedLocally))
                if (!laptop.vpnEndpoint.isNullOrBlank()) add(Pair(laptop.vpnEndpoint, ConnectionState.ConnectedRemotely))
            }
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
                        setState(ConnectionState.AccessDenied)
                        return@withContext ConnectionState.AccessDenied
                    }
                    if (resp.code == 401) {
                        setState(ConnectionState.AuthRequired)
                        return@withContext ConnectionState.AuthRequired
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
                        setState(ConnectionState.AuthRequired)
                        return@withContext ConnectionState.AuthRequired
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
                    val expiresStr = obj.optString("expiresAtUtc", "")
                    sessionExpiresAtEpochMs = runCatching { Instant.parse(expiresStr).toEpochMilli() }
                        .getOrElse { System.currentTimeMillis() + 55L * 60L * 1000L }
                    // Auto-learn updated Tailscale VPN & LAN endpoints from laptop so different-Wi-Fi failover works automatically
                    val serverVpn = obj.optString("vpnEndpoint", "").trim().ifBlank { null }
                    val serverLan = obj.optString("lanEndpoint", "").trim().ifBlank { null }
                    if ((serverVpn != null && serverVpn != laptop.vpnEndpoint) ||
                        (serverLan != null && serverLan != laptop.lanEndpoint)
                    ) {
                        vault.savePairedLaptop(
                            laptop.copy(
                                lanEndpoint = serverLan ?: laptop.lanEndpoint,
                                vpnEndpoint = serverVpn ?: laptop.vpnEndpoint
                            )
                        )
                    }
                    lastFailureReason = null
                    vault.setLastConnectedUtc(Instant.now().toString())
                    setState(expectedType)
                    openLiveWebSocket(host, laptop.port, sid, laptop)
                    return@withContext expectedType
                }
            } catch (e: Exception) {
                lastFailureReason = "Could not reach $host:${laptop.port} (${e.javaClass.simpleName}: ${e.message?.take(60) ?: "unreachable"})"
                // Failover to next endpoint (LAN -> Tailscale VPN)
            }
        }

        if (candidates.isEmpty()) {
            lastFailureReason = "No LAN or Tailscale IP configured for ${laptop.deviceName}."
        }
        setState(ConnectionState.DeviceUnavailable)
        ConnectionState.DeviceUnavailable
    }

    suspend fun sendCommand(request: CommandRequest): Result<CommandResponse> = withContext(Dispatchers.IO) {
        if (vault.isLockdownActive()) {
            return@withContext Result.failure(SecurityException("Blocked: Emergency Lockdown is active."))
        }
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
        if (vault.isLockdownActive()) {
            return@withContext Result.failure(SecurityException("Location sync blocked during Emergency Lockdown."))
        }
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

    /**
     * Fetches the laptop-signed OTA release manifest using the authenticated paired session
     * and verifies its ECDSA signature against the pinned laptop signing key.
     */
    suspend fun checkOtaUpdate(): Result<OtaReleaseManifest> = withContext(Dispatchers.IO) {
        if (vault.isLockdownActive()) {
            return@withContext Result.failure(SecurityException("Updates are disabled during Emergency Lockdown."))
        }
        val laptop = vault.loadPairedLaptop() ?: return@withContext Result.failure(IllegalStateException("Pair a laptop before checking for updates."))
        val base = activeEndpoint ?: return@withContext Result.failure(IllegalStateException("Laptop is offline. Connect over Wi-Fi or Tailscale first."))
        val sid = sessionId ?: return@withContext Result.failure(IllegalStateException("Authenticated session required."))

        try {
            val req = Request.Builder()
                .url("$base/api/v1/ota/latest")
                .header("X-Jarvis-Device-Id", vault.localIdentity.deviceId)
                .header("X-Jarvis-Session-Id", sid)
                .get()
                .build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (resp.code == 401) {
                    setState(ConnectionState.AuthRequired)
                    return@withContext Result.failure(SecurityException("Session expired. Reconnect to check updates."))
                }
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("OTA check failed (HTTP ${resp.code}). Update Windows Companion first if running an older version."))
                }

                val o = JSONObject(text)
                val manifest = OtaReleaseManifest(
                    artifactId = o.getString("ArtifactId"),
                    packageName = o.getString("PackageName"),
                    versionCode = o.getInt("VersionCode"),
                    versionName = o.getString("VersionName"),
                    fileName = o.getString("FileName"),
                    sizeBytes = o.getLong("SizeBytes"),
                    sha256Hex = o.getString("Sha256Hex"),
                    signatureBase64 = o.getString("SignatureBase64")
                )

                if (!OtaVerifier.verifyManifestSignature(manifest, laptop.signingPublicKeyBase64)) {
                    return@withContext Result.failure(SecurityException("OTA manifest signature verification failed! Update rejected."))
                }

                Result.success(manifest)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Streams the exact artifact identified by the signed manifest to disk, computing SHA-256 on the fly
     * and cleaning up partial/failed files automatically.
     */
    suspend fun downloadVerifiedOtaApk(
        otaDir: File,
        manifest: OtaReleaseManifest,
        onProgress: ((Int) -> Unit)? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        if (vault.isLockdownActive()) {
            return@withContext Result.failure(SecurityException("Updates are blocked during Emergency Lockdown."))
        }
        val base = activeEndpoint ?: return@withContext Result.failure(IllegalStateException("Laptop is offline."))
        val sid = sessionId ?: return@withContext Result.failure(IllegalStateException("Authenticated session required."))

        otaDir.mkdirs()
        val tempFile = File(otaDir, "${manifest.artifactId}.download.tmp")
        val finalFile = File(otaDir, manifest.fileName)
        var existingBytes = if (tempFile.exists()) tempFile.length() else 0L
        if (manifest.sizeBytes > 0 && existingBytes > manifest.sizeBytes) {
            tempFile.delete()
            existingBytes = 0L
        }

        try {
            val reqBuilder = Request.Builder()
                .url("$base/api/v1/ota/download/${manifest.artifactId}")
                .header("X-Jarvis-Device-Id", vault.localIdentity.deviceId)
                .header("X-Jarvis-Session-Id", sid)
                .get()
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
            }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    return@withContext Result.failure(IllegalStateException("APK download failed (HTTP ${resp.code})."))
                }
                val isResuming = resp.code == 206 && existingBytes > 0L
                val body = resp.body ?: throw IllegalStateException("Empty APK stream.")
                val total = if (manifest.sizeBytes > 0) manifest.sizeBytes else (existingBytes + body.contentLength())
                var downloaded = if (isResuming) existingBytes else 0L
                val buf = ByteArray(32 * 1024)

                body.byteStream().use { input ->
                    FileOutputStream(tempFile, isResuming).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (total > 0) {
                                onProgress?.invoke(((downloaded * 100) / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }

                // Compute full-file SHA-256 over the completed temp file (covers resumed + fresh downloads)
                val digest = MessageDigest.getInstance("SHA-256")
                tempFile.inputStream().use { fis ->
                    while (true) {
                        val r = fis.read(buf)
                        if (r <= 0) break
                        digest.update(buf, 0, r)
                    }
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(manifest.sha256Hex, ignoreCase = true)) {
                    tempFile.delete()
                    return@withContext Result.failure(SecurityException("SHA-256 integrity mismatch! Corrupted file removed."))
                }
                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
            }
            Result.success(finalFile)
        } catch (e: Exception) {
            // Keep partial tempFile intact so the next attempt can resume from existingBytes!
            Result.failure(IllegalStateException("Update interrupted (partial download saved for resume): ${e.message}"))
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
            if (vault.isLockdownActive()) {
                return@withContext Result.failure(SecurityException("File transfer blocked during Emergency Lockdown."))
            }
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
        if (vault.isLockdownActive()) return Result.failure(SecurityException("Emergency Lockdown is active."))
        val laptop = vault.loadPairedLaptop() ?: return Result.failure(IllegalStateException("No paired laptop."))
        val sid = sessionId ?: return Result.failure(IllegalStateException("Laptop is offline."))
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
                    if (resp.code == 401) {
                        lastFailureReason = "Session expired on laptop — re-authenticating."
                        clearActiveTunnel(ConnectionState.AuthRequired, "Session expired (401)")
                        triggerImmediateReconnect("Session expired (401)")
                    }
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
        val previous = webSocket
        webSocket = null
        previous?.close(1000, "Reconnect")

        val req = Request.Builder()
            .url("ws://$host:$port/ws/v1/mesh?sessionId=$sid&deviceId=${vault.localIdentity.deviceId}")
            .build()
        val created = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) return
                lastFailureReason = null
                vault.setLastConnectedUtc(Instant.now().toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                if (vault.isLockdownActive()) return
                try {
                    val key = sessionKey ?: return
                    val env = jsonToEnvelope(text)
                    val laptopSignPub = Base64.getDecoder().decode(laptop.signingPublicKeyBase64)
                    val opened = JarvisCryptoEngine.openEnvelope(env, key, laptopSignPub)
                    vault.setLastConnectedUtc(Instant.now().toString())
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
                // Ignore callbacks from stale replaced sockets
                if (ws !== webSocket) return
                webSocket = null
                if (vault.isLockdownActive()) {
                    lastFailureReason = "Blocked by Emergency Lockdown"
                    setState(ConnectionState.AccessDenied)
                } else if (manualDisconnect) {
                    lastFailureReason = "Paused by owner"
                    setState(ConnectionState.Offline)
                } else {
                    lastFailureReason = "Tunnel closed ($code: ${reason.ifBlank { "disconnected" }})"
                    setState(ConnectionState.Reconnecting)
                    triggerImmediateReconnect()
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                // Ignore callbacks from stale replaced sockets
                if (ws !== webSocket) return
                webSocket = null
                if (vault.isLockdownActive()) {
                    lastFailureReason = "Blocked by Emergency Lockdown"
                    setState(ConnectionState.AccessDenied)
                } else if (manualDisconnect) {
                    lastFailureReason = "Paused by owner"
                    setState(ConnectionState.Offline)
                } else {
                    lastFailureReason = "Socket dropped (${t.javaClass.simpleName}: ${t.message?.take(60) ?: "network lost"})"
                    setState(ConnectionState.Reconnecting)
                    triggerImmediateReconnect()
                }
            }
        })
        webSocket = created
    }

    /**
     * Single-owner bounded-backoff reconnect loop with proactive session expiry refresh.
     * Multiple concurrent callers are safely ignored via AtomicBoolean guard.
     */
    suspend fun runAutoReconnectLoop() {
        if (!reconnectLoopRunning.compareAndSet(false, true)) return
        var backoffMs = 2000L
        try {
            while (true) {
                val canConnect = !manualDisconnect &&
                    !vault.isLockdownActive() &&
                    !vault.isLostDeviceModeActive() &&
                    vault.loadPairedLaptop() != null

                if (canConnect) {
                    val isConnected = (currentState == ConnectionState.ConnectedLocally ||
                        currentState == ConnectionState.ConnectedRemotely) && webSocket != null
                    val nearExpiry = sessionExpiresAtEpochMs > 0L &&
                        System.currentTimeMillis() >= (sessionExpiresAtEpochMs - 5L * 60L * 1000L)

                    if (!isConnected || nearExpiry) {
                        if (nearExpiry) lastFailureReason = "Refreshing expiring session..."
                        val next = connectAndAuthenticate()
                        if (next == ConnectionState.ConnectedLocally || next == ConnectionState.ConnectedRemotely) {
                            backoffMs = 2000L
                            runCatching { syncFileIndex() }
                        } else {
                            // Wait bounded backoff, OR wake immediately if network changes / user taps Reconnect
                            val woken = withTimeoutOrNull(backoffMs) { reconnectTrigger.receive() }
                            backoffMs = if (woken != null) 2000L else minOf(backoffMs * 2, 30000L)
                            continue
                        }
                    }
                }
                withTimeoutOrNull(5000L) { reconnectTrigger.receive() }
            }
        } finally {
            reconnectLoopRunning.set(false)
        }
    }

    fun resumeAutoConnect() {
        if (vault.isLockdownActive()) return
        manualDisconnect = false
        lastFailureReason = null
        triggerImmediateReconnect()
    }

    fun sendCommandResponseOverWebSocket(
        commandId: String,
        success: Boolean,
        message: String,
        dataJson: String? = null
    ) {
        val ws = webSocket ?: return
        val laptop = vault.loadPairedLaptop() ?: return
        val sid = sessionId ?: return
        val key = sessionKey ?: return
        runCatching {
            val payload = JSONObject().apply {
                put("CommandId", commandId)
                put("Success", success)
                put("Message", message)
                if (dataJson != null) put("DataJson", dataJson)
            }.toString()
            val env = JarvisCryptoEngine.sealEnvelope(
                senderDeviceId = vault.localIdentity.deviceId,
                targetDeviceId = laptop.deviceId,
                sessionId = sid,
                messageType = "CommandResponse",
                plaintextJson = payload,
                sessionKey = key,
                senderSigningPrivatePkcs8 = vault.signingPrivatePkcs8
            )
            ws.send(envelopeToJson(env))
        }
    }

    fun sendConnectBriefOverWebSocket(briefText: String, itemCount: Int) {
        val ws = webSocket ?: return
        val laptop = vault.loadPairedLaptop() ?: return
        val sid = sessionId ?: return
        val key = sessionKey ?: return
        if (vault.isLockdownActive() || briefText.isBlank()) return
        runCatching {
            val payload = JSONObject().apply {
                put("summary", briefText)
                put("itemCount", itemCount)
                put("timestampUtc", Instant.now().toString())
            }.toString()
            val env = JarvisCryptoEngine.sealEnvelope(
                senderDeviceId = vault.localIdentity.deviceId,
                targetDeviceId = laptop.deviceId,
                sessionId = sid,
                messageType = "ConnectBrief",
                plaintextJson = payload,
                sessionKey = key,
                senderSigningPrivatePkcs8 = vault.signingPrivatePkcs8
            )
            ws.send(envelopeToJson(env))
        }
    }

    fun disconnect() {
        manualDisconnect = true
        lastFailureReason = "Paused by owner"
        clearActiveTunnel(if (vault.isLockdownActive()) ConnectionState.AccessDenied else ConnectionState.Offline, "Owner disconnect")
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
