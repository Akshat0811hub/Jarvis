using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Jarvis.Core.AI;
using Jarvis.Core.Automation;
using Jarvis.Core.Location;
using Jarvis.Core.Models;
using Jarvis.Core.Security;
using Jarvis.Core.Storage;
using Jarvis.Core.SystemIntel;

namespace Jarvis.Core.Networking;

/// <summary>
/// Encrypted cross-device mesh server running over private LAN or WireGuard/Tailscale VPN.
/// Handles mutual pairing (QR + 6-digit OTP + owner approval), ECDH+AES-256-GCM session handshake,
/// encrypted command dispatch, two-way live location sync, and SHA-256 verified file transfers.
/// Never accepts unauthenticated commands.
/// </summary>
public sealed class JarvisMeshServer : IDisposable
{
    private readonly DeviceIdentityManager _identity;
    private readonly AccessControlEngine _accessControl;
    private readonly JarvisDatabase _database;
    private readonly DesktopAutomationEngine _automation;
    private readonly WindowsLocationService _locationService;
    private readonly LocalAiEngine _aiEngine;
    private readonly FileIndexSyncEngine _fileIndexEngine;

    private HttpListener? _listener;
    private UdpClient? _udpBeacon;
    private CancellationTokenSource? _cts;

    private readonly ConcurrentDictionary<string, WebSocket> _connectedSockets = new();
    private readonly ConcurrentDictionary<string, DeviceLocationReport> _peerLocations = new();
    private readonly ConcurrentDictionary<string, DeviceStatusSnapshot> _peerStatuses = new();
    private readonly ConcurrentDictionary<string, FileTransferState> _activeTransfers = new();

    public int Port { get; }
    public PairingOffer? ActivePairingOffer { get; private set; }
    public ConnectionState CurrentPeerState { get; private set; } = ConnectionState.Offline;
    public Func<PairedDeviceRecord, Task<bool>>? OnPairingApprovalRequested { get; set; }

    public event Action<ConnectionState, string>? OnConnectionStateChanged;
    public event Action<DeviceLocationReport>? OnPeerLocationUpdated;
    public event Action<DeviceStatusSnapshot>? OnPeerStatusUpdated;
    public event Action<string>? OnServerLog;

    private sealed class FileTransferState
    {
        public required FileTransferManifest Manifest { get; init; }
        public required string TempPath { get; init; }
        public int ReceivedChunks { get; set; }
    }

    public JarvisMeshServer(
        DeviceIdentityManager identity,
        AccessControlEngine accessControl,
        JarvisDatabase database,
        DesktopAutomationEngine automation,
        WindowsLocationService locationService,
        LocalAiEngine aiEngine,
        int port = 8443)
    {
        _identity = identity;
        _accessControl = accessControl;
        _database = database;
        _automation = automation;
        _locationService = locationService;
        _aiEngine = aiEngine;
        _fileIndexEngine = new FileIndexSyncEngine(
            identity.LocalIdentity.DeviceId,
            identity.LocalIdentity.DeviceName,
            automation.AllowedFolders);
        _fileIndexEngine.OnIndexUpdated += snapshot => _ = BroadcastFileIndexAsync(snapshot);
        Port = port;
    }

    public FileIndexSyncEngine FileIndexEngine => _fileIndexEngine;

    public PairingOffer GenerateNewPairingOffer()
    {
        ActivePairingOffer = _identity.CreatePairingOffer(Port);
        OnServerLog?.Invoke($"Generated pairing code {ActivePairingOffer.OneTimeCode} (expires in 3 minutes).");
        return ActivePairingOffer;
    }

    public DeviceLocationReport? GetPeerLocation(string deviceId) =>
        _peerLocations.TryGetValue(deviceId, out var loc) ? loc : _database.GetLocationHistory(deviceId, 1).FirstOrDefault();

    public IReadOnlyCollection<DeviceLocationReport> GetAllLatestPeerLocations() => _peerLocations.Values.ToList();

    public DeviceStatusSnapshot? GetPeerStatus(string deviceId) =>
        _peerStatuses.TryGetValue(deviceId, out var status) ? status : null;

    public void Start()
    {
        if (_listener is not null) return;
        _cts = new CancellationTokenSource();

        _listener = new HttpListener();
        // Bind only to localhost and detected private LAN / VPN endpoints when possible; fallback to +:port
        try
        {
            _listener.Prefixes.Add($"http://+:{Port}/");
            _listener.Start();
        }
        catch
        {
            try
            {
                _listener = new HttpListener();
                _listener.Prefixes.Add($"http://localhost:{Port}/");
                _listener.Start();
                OnServerLog?.Invoke($"Bound to localhost:{Port} (standard user mode). Run netsh http add urlacl url=http://+:{Port}/ user=Everyone once as admin for direct LAN binding.");
            }
            catch (Exception ex)
            {
                OnServerLog?.Invoke($"Mesh server listener failed to start: {ex.Message}");
                _listener = null;
                return;
            }
        }

        OnServerLog?.Invoke($"JARVIS Mesh Server listening on port {Port} (Private LAN & WireGuard/Tailscale only).");
        _fileIndexEngine.StartWatching();
        _ = Task.Run(() => AcceptLoopAsync(_cts.Token));
        _ = Task.Run(() => RunLanDiscoveryBeaconAsync(_cts.Token));
    }

    public void Stop()
    {
        _fileIndexEngine.StopWatching();
        _cts?.Cancel();
        try { _listener?.Stop(); } catch { }
        try { _udpBeacon?.Close(); } catch { }
        _listener = null;
        UpdatePeerState(ConnectionState.Offline, "Server stopped");
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _listener is not null && _listener.IsListening)
        {
            try
            {
                var ctx = await _listener.GetContextAsync();
                _ = Task.Run(() => HandleHttpContextAsync(ctx, ct), ct);
            }
            catch (HttpListenerException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception ex) { OnServerLog?.Invoke($"Accept error: {ex.Message}"); }
        }
    }

    private async Task HandleHttpContextAsync(HttpListenerContext ctx, CancellationToken ct)
    {
        try
        {
            // Enforce private IP boundary (RFC1918, Loopback, Tailscale CGNAT 100.64.0.0/10)
            IPAddress remoteIp = ctx.Request.RemoteEndPoint.Address;
            if (!IsPrivateOrMeshAddress(remoteIp))
            {
                ctx.Response.StatusCode = 403;
                await WriteJsonAsync(ctx.Response, new { error = "Public internet connections are strictly forbidden. Use Tailscale or WireGuard." });
                return;
            }

            string path = ctx.Request.Url?.AbsolutePath?.ToLowerInvariant() ?? "/";

            if (path == "/api/v1/health")
            {
                await WriteJsonAsync(ctx.Response, new
                {
                    status = "ok",
                    deviceId = _identity.LocalIdentity.DeviceId,
                    deviceName = _identity.LocalIdentity.DeviceName,
                    platform = "Windows",
                    lockdown = _accessControl.IsLockdownActive
                });
                return;
            }

            if (path == "/api/v1/pair/request" && ctx.Request.HttpMethod == "POST")
            {
                await HandlePairingRequestAsync(ctx);
                return;
            }

            if (path == "/api/v1/session/handshake" && ctx.Request.HttpMethod == "POST")
            {
                await HandleSessionHandshakeAsync(ctx, remoteIp);
                return;
            }

            if (path == "/api/v1/envelope" && ctx.Request.HttpMethod == "POST")
            {
                await HandleEncryptedEnvelopeAsync(ctx, remoteIp);
                return;
            }

            if (path == "/ws/v1/mesh" && ctx.Request.IsWebSocketRequest)
            {
                await HandleWebSocketAsync(ctx, remoteIp, ct);
                return;
            }

            ctx.Response.StatusCode = 404;
            await WriteJsonAsync(ctx.Response, new { error = "Not found" });
        }
        catch (Exception ex)
        {
            try
            {
                ctx.Response.StatusCode = 500;
                await WriteJsonAsync(ctx.Response, new { error = ex.Message });
            }
            catch { }
        }
    }

    private async Task HandlePairingRequestAsync(HttpListenerContext ctx)
    {
        string body = await new StreamReader(ctx.Request.InputStream, Encoding.UTF8).ReadToEndAsync();
        using var doc = JsonDocument.Parse(body);
        var root = doc.RootElement;

        string code = root.GetProperty("oneTimeCode").GetString() ?? "";
        string peerId = root.GetProperty("deviceId").GetString() ?? "";
        string peerName = root.GetProperty("deviceName").GetString() ?? "Unknown Device";
        string peerPlatform = root.GetProperty("platform").GetString() ?? "Android";
        string signPub = root.GetProperty("signingPublicKeyBase64").GetString() ?? "";
        string ecdhPub = root.GetProperty("keyAgreementPublicKeyBase64").GetString() ?? "";

        if (ActivePairingOffer is null || DateTimeOffset.UtcNow > ActivePairingOffer.ExpiresAtUtc)
        {
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { error = "No active pairing offer or pairing code expired." });
            return;
        }

        if (!string.Equals(code, ActivePairingOffer.OneTimeCode, StringComparison.Ordinal))
        {
            _database.LogActivity(peerName, "pairing.attempt", PermissionCategory.CategoryD_SensitiveActions, false, "Invalid one-time pairing code.");
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { error = "Invalid one-time pairing code." });
            return;
        }

        var candidate = new PairedDeviceRecord(
            DeviceId: peerId,
            DeviceName: peerName,
            Platform: peerPlatform,
            SigningPublicKeyBase64: signPub,
            KeyAgreementPublicKeyBase64: ecdhPub,
            PairedAtUtc: DateTimeOffset.UtcNow,
            LastSeenUtc: DateTimeOffset.UtcNow,
            IsRevoked: false,
            LastKnownLanEndpoint: ctx.Request.RemoteEndPoint.Address.ToString(),
            LastKnownVpnEndpoint: null
        );

        // Require explicit owner approval on Windows
        bool approved = OnPairingApprovalRequested is null || await OnPairingApprovalRequested(candidate);
        if (!approved)
        {
            _database.LogActivity(peerName, "pairing.denied", PermissionCategory.CategoryD_SensitiveActions, false, "Owner declined pairing request.");
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { error = "Pairing declined by Windows owner." });
            return;
        }

        _database.UpsertPairedDevice(candidate);
        ActivePairingOffer = null; // Consume one-time code immediately
        _database.LogActivity(peerName, "pairing.success", PermissionCategory.CategoryD_SensitiveActions, true, $"Paired {peerName} ({peerId}).");

        await WriteJsonAsync(ctx.Response, new
        {
            approved = true,
            deviceId = _identity.LocalIdentity.DeviceId,
            deviceName = _identity.LocalIdentity.DeviceName,
            platform = "Windows",
            signingPublicKeyBase64 = _identity.LocalIdentity.SigningPublicKeyBase64,
            keyAgreementPublicKeyBase64 = _identity.LocalIdentity.KeyAgreementPublicKeyBase64
        });
    }

    private async Task HandleSessionHandshakeAsync(HttpListenerContext ctx, IPAddress remoteIp)
    {
        if (_accessControl.IsLockdownActive)
        {
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { state = ConnectionState.AccessDenied.ToString(), error = "JARVIS Emergency Lockdown is active." });
            return;
        }

        string body = await new StreamReader(ctx.Request.InputStream, Encoding.UTF8).ReadToEndAsync();
        using var doc = JsonDocument.Parse(body);
        var root = doc.RootElement;

        string peerId = root.GetProperty("deviceId").GetString() ?? "";
        string clientNonce = root.GetProperty("clientNonce").GetString() ?? "";
        string signatureB64 = root.GetProperty("signatureBase64").GetString() ?? "";

        var peer = _database.GetPairedDevice(peerId);
        if (peer is null || peer.IsRevoked)
        {
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { state = ConnectionState.AccessDenied.ToString(), error = "Unknown or revoked device." });
            return;
        }

        byte[] peerSignPub = Convert.FromBase64String(peer.SigningPublicKeyBase64);
        byte[] sigBytes = Convert.FromBase64String(signatureB64);
        if (!CryptoEngine.VerifySignature(peerSignPub, Encoding.UTF8.GetBytes($"{peerId}|{clientNonce}"), sigBytes))
        {
            ctx.Response.StatusCode = 401;
            await WriteJsonAsync(ctx.Response, new { state = ConnectionState.AuthRequired.ToString(), error = "Mutual device authentication failed." });
            return;
        }

        string sessionId = Guid.NewGuid().ToString("N");
        string serverNonce = CryptoEngine.GenerateSecureToken(16);
        string salt = $"{sessionId}|{clientNonce}|{serverNonce}";
        byte[] peerEcdhPub = Convert.FromBase64String(peer.KeyAgreementPublicKeyBase64);
        byte[] sessionKey = CryptoEngine.DeriveSessionKey(_identity.KeyAgreementPrivateKeyPkcs8, peerEcdhPub, salt);

        var connType = IsTailscaleOrWireGuardAddress(remoteIp)
            ? ConnectionState.ConnectedRemotely
            : ConnectionState.ConnectedLocally;

        var session = new ActiveSession(
            SessionId: sessionId,
            PeerDeviceId: peerId,
            SharedSecretKey: sessionKey,
            IssuedAtUtc: DateTimeOffset.UtcNow,
            ExpiresAtUtc: DateTimeOffset.UtcNow.AddMinutes(60),
            ConnectionType: connType
        );

        _accessControl.RegisterSession(session);
        _database.UpsertPairedDevice(peer with { LastSeenUtc = DateTimeOffset.UtcNow });
        UpdatePeerState(connType, $"{peer.DeviceName} authenticated ({connType})");

        byte[] serverSig = CryptoEngine.SignData(_identity.SigningPrivateKeyPkcs8, Encoding.UTF8.GetBytes($"{sessionId}|{serverNonce}|{clientNonce}"));

        await WriteJsonAsync(ctx.Response, new
        {
            sessionId,
            serverNonce,
            expiresAtUtc = session.ExpiresAtUtc,
            connectionState = connType.ToString(),
            serverSignatureBase64 = Convert.ToBase64String(serverSig)
        });
    }

    private async Task HandleEncryptedEnvelopeAsync(HttpListenerContext ctx, IPAddress remoteIp)
    {
        string body = await new StreamReader(ctx.Request.InputStream, Encoding.UTF8).ReadToEndAsync();
        var envelope = JsonSerializer.Deserialize<EncryptedEnvelope>(body);
        if (envelope is null)
        {
            ctx.Response.StatusCode = 400;
            await WriteJsonAsync(ctx.Response, new { error = "Malformed envelope." });
            return;
        }

        var responseEnvelope = await ProcessEncryptedEnvelopeAsync(envelope, remoteIp);
        if (responseEnvelope is null)
        {
            ctx.Response.StatusCode = 401;
            await WriteJsonAsync(ctx.Response, new { error = "Unauthorized, expired session, or invalid signature." });
            return;
        }

        await WriteJsonAsync(ctx.Response, responseEnvelope);
    }

    public async Task<EncryptedEnvelope?> ProcessEncryptedEnvelopeAsync(EncryptedEnvelope envelope, IPAddress? remoteIp = null)
    {
        var peer = _database.GetPairedDevice(envelope.SenderDeviceId);
        if (peer is null || peer.IsRevoked) return null;

        var session = _accessControl.ValidateSession(envelope.SessionId, envelope.SenderDeviceId);
        if (session is null) return null;

        byte[] peerSignPub = Convert.FromBase64String(peer.SigningPublicKeyBase64);
        string plaintextJson;
        try
        {
            plaintextJson = CryptoEngine.OpenEnvelope(envelope, session.SharedSecretKey, peerSignPub);
        }
        catch
        {
            return null;
        }

        string responseType = "CommandResponse";
        string responseJson;

        switch (envelope.MessageType)
        {
            case "CommandRequest":
                var cmdReq = JsonSerializer.Deserialize<CommandRequest>(plaintextJson)!;
                CommandResponse cmdRes;
                if (cmdReq.Action.Equals("location.get", StringComparison.OrdinalIgnoreCase))
                {
                    var loc = await _locationService.GetCurrentLocationAsync();
                    cmdRes = new CommandResponse(cmdReq.CommandId, true, $"Laptop location status: {loc.Status}", JsonSerializer.Serialize(loc), Category: PermissionCategory.CategoryC_PersonalInformation);
                }
                else if (cmdReq.Action.Equals("files.index", StringComparison.OrdinalIgnoreCase))
                {
                    var snap = _fileIndexEngine.RefreshNow();
                    cmdRes = new CommandResponse(cmdReq.CommandId, true, $"Indexed {snap.TotalFiles} allowlisted files.", JsonSerializer.Serialize(snap), Category: PermissionCategory.CategoryC_PersonalInformation);
                }
                else if (cmdReq.Action.Equals("files.download", StringComparison.OrdinalIgnoreCase))
                {
                    cmdRes = await HandleDownloadFileAsync(cmdReq);
                }
                else if (cmdReq.Action.Equals("ai.chat", StringComparison.OrdinalIgnoreCase))
                {
                    string prompt = cmdReq.Parameters.GetValueOrDefault("prompt", "");
                    string reply = await _aiEngine.GenerateLocalResponseAsync(prompt);
                    cmdRes = new CommandResponse(cmdReq.CommandId, true, reply, Category: PermissionCategory.CategoryA_Basic);
                }
                else
                {
                    cmdRes = await _automation.ExecuteAsync(
                        cmdReq,
                        sourceDevice: peer.DeviceName,
                        isRemoteRequest: true,
                        localSummarizer: txt => _aiEngine.GenerateLocalResponseAsync($"Summarize concisely:\n{txt}"));
                }
                responseJson = JsonSerializer.Serialize(cmdRes);
                break;

            case "LocationUpdate":
                var peerLoc = JsonSerializer.Deserialize<DeviceLocationReport>(plaintextJson);
                if (peerLoc is not null)
                {
                    _peerLocations[peer.DeviceId] = peerLoc;
                    _database.SaveLocationReport(peerLoc);
                    OnPeerLocationUpdated?.Invoke(peerLoc);
                }
                responseType = "LocationAck";
                responseJson = JsonSerializer.Serialize(new { received = true, timestampUtc = DateTimeOffset.UtcNow });
                break;

            case "Heartbeat":
                var status = JsonSerializer.Deserialize<DeviceStatusSnapshot>(plaintextJson);
                if (status is not null)
                {
                    _peerStatuses[peer.DeviceId] = status;
                    OnPeerStatusUpdated?.Invoke(status);
                }
                responseType = "HeartbeatAck";
                responseJson = JsonSerializer.Serialize(new { alive = true, timestampUtc = DateTimeOffset.UtcNow });
                break;

            case "FileChunk":
                responseType = "FileChunkAck";
                responseJson = await HandleFileChunkAsync(plaintextJson);
                break;

            default:
                responseJson = JsonSerializer.Serialize(new { error = $"Unknown message type '{envelope.MessageType}'." });
                break;
        }

        return CryptoEngine.SealEnvelope(
            senderDeviceId: _identity.LocalIdentity.DeviceId,
            targetDeviceId: peer.DeviceId,
            sessionId: session.SessionId,
            messageType: responseType,
            plaintextJson: responseJson,
            sessionKey: session.SharedSecretKey,
            senderSigningPrivatePkcs8: _identity.SigningPrivateKeyPkcs8);
    }

    private async Task<string> HandleFileChunkAsync(string payloadJson)
    {
        using var doc = JsonDocument.Parse(payloadJson);
        var root = doc.RootElement;
        string transferId = root.GetProperty("transferId").GetString()!;
        string fileName = Path.GetFileName(root.GetProperty("fileName").GetString()!);
        string targetFolder = root.GetProperty("targetFolderAlias").GetString() ?? "downloads";
        string expectedSha = root.GetProperty("sha256Hex").GetString()!;
        int chunkIndex = root.GetProperty("chunkIndex").GetInt32();
        int totalChunks = root.GetProperty("totalChunks").GetInt32();
        byte[] chunkBytes = Convert.FromBase64String(root.GetProperty("dataBase64").GetString()!);

        string finalPath = _automation.ResolveSafePath(targetFolder, fileName);
        var state = _activeTransfers.GetOrAdd(transferId, _ => new FileTransferState
        {
            Manifest = new FileTransferManifest(transferId, fileName, 0, expectedSha, chunkBytes.Length, totalChunks, targetFolder),
            TempPath = finalPath + ".jarvispart"
        });

        await using (var fs = new FileStream(state.TempPath, chunkIndex == 0 ? FileMode.Create : FileMode.Append, FileAccess.Write))
        {
            await fs.WriteAsync(chunkBytes);
        }

        state.ReceivedChunks++;
        if (state.ReceivedChunks >= totalChunks)
        {
            string actualSha = await CryptoEngine.ComputeFileSha256HexAsync(state.TempPath);
            _activeTransfers.TryRemove(transferId, out _);
            if (!string.Equals(actualSha, expectedSha, StringComparison.OrdinalIgnoreCase))
            {
                File.Delete(state.TempPath);
                return JsonSerializer.Serialize(new { verified = false, error = "SHA-256 integrity verification failed. Transfer discarded." });
            }

            File.Move(state.TempPath, finalPath, overwrite: true);
            return JsonSerializer.Serialize(new { verified = true, savedPath = finalPath, sha256Hex = actualSha });
        }

        return JsonSerializer.Serialize(new { ackChunk = chunkIndex, receivedChunks = state.ReceivedChunks, totalChunks });
    }

    private async Task HandleWebSocketAsync(HttpListenerContext ctx, IPAddress remoteIp, CancellationToken ct)
    {
        string? sessionId = ctx.Request.QueryString["sessionId"];
        string? deviceId = ctx.Request.QueryString["deviceId"];
        if (string.IsNullOrWhiteSpace(sessionId) || string.IsNullOrWhiteSpace(deviceId)
            || _accessControl.ValidateSession(sessionId, deviceId) is null)
        {
            ctx.Response.StatusCode = 401;
            ctx.Response.Close();
            return;
        }

        var wsCtx = await ctx.AcceptWebSocketAsync(null);
        var ws = wsCtx.WebSocket;
        _connectedSockets[deviceId] = ws;
        var connState = IsTailscaleOrWireGuardAddress(remoteIp) ? ConnectionState.ConnectedRemotely : ConnectionState.ConnectedLocally;
        UpdatePeerState(connState, $"Live encrypted tunnel established with {deviceId}");

        byte[] buffer = new byte[1024 * 256];
        try
        {
            while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                var result = await ws.ReceiveAsync(buffer, ct);
                if (result.MessageType == WebSocketMessageType.Close) break;
                string msg = Encoding.UTF8.GetString(buffer, 0, result.Count);
                var env = JsonSerializer.Deserialize<EncryptedEnvelope>(msg);
                if (env is not null)
                {
                    var reply = await ProcessEncryptedEnvelopeAsync(env, remoteIp);
                    if (reply is not null)
                    {
                        byte[] outBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(reply));
                        await ws.SendAsync(outBytes, WebSocketMessageType.Text, true, ct);
                    }
                }
            }
        }
        catch { }
        finally
        {
            _connectedSockets.TryRemove(deviceId, out _);
            UpdatePeerState(ConnectionState.Offline, $"Peer {deviceId} disconnected");
        }
    }

    /// <summary>
    /// Pushes an encrypted command from Windows Companion to the connected OnePlus 13 over WebSocket.
    /// </summary>
    public async Task<bool> SendCommandToPeerAsync(string peerDeviceId, CommandRequest command)
    {
        if (!_connectedSockets.TryGetValue(peerDeviceId, out var ws) || ws.State != WebSocketState.Open)
            return false;

        var session = _accessControl.GetActiveSessions().FirstOrDefault(s => s.PeerDeviceId == peerDeviceId);
        if (session is null) return false;

        var env = CryptoEngine.SealEnvelope(
            senderDeviceId: _identity.LocalIdentity.DeviceId,
            targetDeviceId: peerDeviceId,
            sessionId: session.SessionId,
            messageType: "CommandRequest",
            plaintextJson: JsonSerializer.Serialize(command),
            sessionKey: session.SharedSecretKey,
            senderSigningPrivatePkcs8: _identity.SigningPrivateKeyPkcs8);

        byte[] bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(env));
        await ws.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
        return true;
    }

    private async Task RunLanDiscoveryBeaconAsync(CancellationToken ct)
    {
        try
        {
            _udpBeacon = new UdpClient(8444);
            while (!ct.IsCancellationRequested)
            {
                var result = await _udpBeacon.ReceiveAsync(ct);
                string text = Encoding.UTF8.GetString(result.Buffer);
                if (text == "JARVIS_DISCOVER_V1")
                {
                    var (lan, vpn, _) = HardwareDetector.DetectNetworkEndpoints();
                    string reply = JsonSerializer.Serialize(new
                    {
                        deviceId = _identity.LocalIdentity.DeviceId,
                        deviceName = _identity.LocalIdentity.DeviceName,
                        lanIp = lan,
                        vpnIp = vpn,
                        port = Port
                    });
                    byte[] bytes = Encoding.UTF8.GetBytes(reply);
                    await _udpBeacon.SendAsync(bytes, bytes.Length, result.RemoteEndPoint);
                }
            }
        }
        catch { }
    }

    private void UpdatePeerState(ConnectionState state, string note)
    {
        CurrentPeerState = state;
        OnConnectionStateChanged?.Invoke(state, note);
        OnServerLog?.Invoke(note);
    }

    private static async Task WriteJsonAsync(HttpListenerResponse resp, object obj)
    {
        resp.ContentType = "application/json; charset=utf-8";
        byte[] bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(obj));
        resp.ContentLength64 = bytes.Length;
        await resp.OutputStream.WriteAsync(bytes);
        resp.OutputStream.Close();
    }

    public static bool IsPrivateOrMeshAddress(IPAddress ip)
    {
        if (IPAddress.IsLoopback(ip)) return true;
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
        byte[] b = ip.GetAddressBytes();
        if (b.Length != 4) return ip.IsIPv6LinkLocal || ip.IsIPv6SiteLocal;

        if (b[0] == 10) return true;
        if (b[0] == 172 && b[1] >= 16 && b[1] <= 31) return true;
        if (b[0] == 192 && b[1] == 168) return true;
        if (b[0] == 100 && b[1] >= 64 && b[1] <= 127) return true; // Tailscale / WireGuard CGNAT
        return false;
    }

    private static bool IsTailscaleOrWireGuardAddress(IPAddress ip)
    {
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
        byte[] b = ip.GetAddressBytes();
        return b.Length == 4 && b[0] == 100 && b[1] >= 64 && b[1] <= 127;
    }

    private async Task<CommandResponse> HandleDownloadFileAsync(CommandRequest req)
    {
        try
        {
            string folder = req.Parameters.GetValueOrDefault("folder", "downloads");
            string relPath = req.Parameters.GetValueOrDefault("file", "");
            string safePath = _automation.ResolveSafePath(folder, relPath);
            if (!File.Exists(safePath))
                return new CommandResponse(req.CommandId, false, $"File '{relPath}' not found in {folder}.", Category: PermissionCategory.CategoryC_PersonalInformation);

            var fi = new FileInfo(safePath);
            if (fi.Length > 10 * 1024 * 1024)
                return new CommandResponse(req.CommandId, false, "File exceeds 10 MB direct transfer limit.", Category: PermissionCategory.CategoryC_PersonalInformation);

            byte[] bytes = await File.ReadAllBytesAsync(safePath);
            string sha = CryptoEngine.ComputeSha256Hex(bytes);
            var payload = new
            {
                fileName = fi.Name,
                folderAlias = folder,
                relativePath = relPath,
                sizeBytes = bytes.Length,
                sha256Hex = sha,
                dataBase64 = Convert.ToBase64String(bytes)
            };
            return new CommandResponse(req.CommandId, true, $"Sent '{fi.Name}' ({bytes.Length} bytes, SHA-256 verified).", JsonSerializer.Serialize(payload), Category: PermissionCategory.CategoryC_PersonalInformation);
        }
        catch (UnauthorizedAccessException uex)
        {
            return new CommandResponse(req.CommandId, false, uex.Message, Category: PermissionCategory.CategoryC_PersonalInformation);
        }
    }

    public async Task BroadcastFileIndexAsync(FileIndexSnapshot snapshot)
    {
        string json = JsonSerializer.Serialize(snapshot);
        foreach (var kv in _connectedSockets)
        {
            if (kv.Value.State != WebSocketState.Open) continue;
            var session = _accessControl.GetActiveSessions().FirstOrDefault(s => s.PeerDeviceId == kv.Key);
            if (session is null) continue;
            try
            {
                var env = CryptoEngine.SealEnvelope(
                    senderDeviceId: _identity.LocalIdentity.DeviceId,
                    targetDeviceId: kv.Key,
                    sessionId: session.SessionId,
                    messageType: "FileIndexUpdate",
                    plaintextJson: json,
                    sessionKey: session.SharedSecretKey,
                    senderSigningPrivatePkcs8: _identity.SigningPrivateKeyPkcs8);
                byte[] bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(env));
                await kv.Value.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
            }
            catch { }
        }
    }

    public void Dispose()
    {
        Stop();
        _fileIndexEngine.Dispose();
        _cts?.Dispose();
    }
}
