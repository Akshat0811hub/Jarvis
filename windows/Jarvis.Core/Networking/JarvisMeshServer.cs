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
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.Logging;

namespace Jarvis.Core.Networking;

public sealed record NotificationDeliveryItem(
    string AlertId,
    string PeerDeviceId,
    string Title,
    string Message,
    string Category,
    DateTimeOffset CreatedUtc,
    DateTimeOffset ExpiresUtc,
    string Status, // Queued, Sent, Posted on phone, Permission blocked, Expired, Failed, Cancelled
    string StatusDetail);

/// <summary>
/// Encrypted cross-device mesh server powered by Kestrel (works on LAN + Tailscale/WireGuard
/// as a standard Windows user with ZERO admin/URLACL requirements).
/// Enforces private IP boundary (RFC1918 + Tailscale CGNAT 100.64.0.0/10) — never allows public internet.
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
    private readonly OtaReleaseManager _otaReleaseManager;

    private WebApplication? _webApp;
    private UdpClient? _udpBeacon;
    private CancellationTokenSource? _cts;

    private sealed class ConnectedPeerSocket
    {
        public required WebSocket Socket { get; init; }
        public required string SessionId { get; init; }
        public SemaphoreSlim SendLock { get; } = new(1, 1);
    }

    private readonly ConcurrentDictionary<string, ConnectedPeerSocket> _connectedSockets = new();
    private readonly ConcurrentDictionary<string, DeviceLocationReport> _peerLocations = new();
    private readonly ConcurrentDictionary<string, DeviceStatusSnapshot> _peerStatuses = new();
    private readonly ConcurrentDictionary<string, FileTransferState> _activeTransfers = new();
    private readonly ConcurrentDictionary<string, NotificationDeliveryItem> _alertTimeline = new();

    public int Port { get; }
    public PairingOffer? ActivePairingOffer { get; private set; }
    public ConnectionState CurrentPeerState { get; private set; } = ConnectionState.Offline;
    public Func<PairedDeviceRecord, Task<bool>>? OnPairingApprovalRequested { get; set; }

    public event Action<ConnectionState, string>? OnConnectionStateChanged;
    public event Action<DeviceLocationReport>? OnPeerLocationUpdated;
    public event Action<DeviceStatusSnapshot>? OnPeerStatusUpdated;
    public event Action<string, CommandResponse>? OnPeerCommandResponse;
    public event Action<string, string, int>? OnPeerConnectBriefReceived;
    public event Action<NotificationDeliveryItem>? OnNotificationTimelineUpdated;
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
        _otaReleaseManager = new OtaReleaseManager();
        _accessControl.OnAllSessionsRevoked += () => _ = CloseAllLiveWebSocketsAsync("Sessions revoked");
        Port = port;
    }

    public bool IsPeerConnected(string peerDeviceId) =>
        _connectedSockets.TryGetValue(peerDeviceId, out var entry) && entry.Socket.State == WebSocketState.Open;

    public async Task HandleWindowsPowerResumeAsync()
    {
        int pruned = 0;
        foreach (var kv in _connectedSockets.ToArray())
        {
            if (kv.Value.Socket.State != WebSocketState.Open)
            {
                if (_connectedSockets.TryRemove(kv.Key, out var removed))
                {
                    pruned++;
                    try { removed.Socket.Dispose(); } catch { }
                }
            }
        }
        OnServerLog?.Invoke($"Windows woke from sleep (pruned {pruned} stale socket(s); ready for instant phone reconnect).");
        if (_connectedSockets.IsEmpty && !_accessControl.IsLockdownActive)
        {
            UpdatePeerState(ConnectionState.Offline, "Windows resumed from sleep — awaiting phone reconnect");
        }
        await Task.CompletedTask;
    }

    public async Task CloseAllLiveWebSocketsAsync(string reason)
    {
        foreach (var kv in _connectedSockets.ToArray())
        {
            if (_connectedSockets.TryRemove(kv.Key, out var entry))
            {
                try
                {
                    if (entry.Socket.State == WebSocketState.Open)
                        await entry.Socket.CloseAsync(WebSocketCloseStatus.PolicyViolation, reason, CancellationToken.None);
                }
                catch { }
            }
        }
        UpdatePeerState(_accessControl.IsLockdownActive ? ConnectionState.AccessDenied : ConnectionState.Offline, reason);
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
        if (_webApp is not null) return;
        _cts = new CancellationTokenSource();

        var builder = WebApplication.CreateBuilder(new WebApplicationOptions
        {
            ContentRootPath = AppContext.BaseDirectory
        });
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(options =>
        {
            options.ListenAnyIP(Port);
            options.Limits.MaxRequestBodySize = 15 * 1024 * 1024; // 15 MB for encrypted file/photo payloads
        });

        var app = builder.Build();
        app.UseWebSockets();

        // Enforce private LAN / Tailscale / WireGuard IP boundary on every request
        app.Use(async (ctx, next) =>
        {
            var remoteIp = ctx.Connection.RemoteIpAddress ?? IPAddress.Loopback;
            if (!IsPrivateOrMeshAddress(remoteIp))
            {
                ctx.Response.StatusCode = 403;
                await WriteJsonAsync(ctx.Response, new { error = "Public internet connections are strictly forbidden. Use Tailscale or WireGuard." });
                return;
            }
            await next();
        });

        app.MapGet("/api/v1/health", async ctx =>
        {
            await WriteJsonAsync(ctx.Response, new
            {
                status = "ok",
                deviceId = _identity.LocalIdentity.DeviceId,
                deviceName = _identity.LocalIdentity.DeviceName,
                platform = "Windows",
                lockdown = _accessControl.IsLockdownActive
            });
        });

        app.MapPost("/api/v1/pair/request", HandlePairingRequestAsync);
        app.MapPost("/api/v1/session/handshake", HandleSessionHandshakeAsync);
        app.MapPost("/api/v1/envelope", HandleEncryptedEnvelopeAsync);
        app.MapGet("/api/v1/ota/latest", HandleOtaLatestAsync);
        app.MapGet("/api/v1/ota/download/{artifactId}", HandleOtaDownloadByIdAsync);
        app.Map("/ws/v1/mesh", async ctx => await HandleWebSocketAsync(ctx, _cts.Token));

        _webApp = app;
        _fileIndexEngine.StartWatching();
        OnServerLog?.Invoke($"JARVIS Mesh Server (Kestrel) listening on 0.0.0.0:{Port} (Private LAN & WireGuard/Tailscale only).");

        _ = Task.Run(async () =>
        {
            try
            {
                await app.RunAsync();
            }
            catch (Exception ex)
            {
                OnServerLog?.Invoke($"Mesh server error: {ex.Message}");
                try
                {
                    string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ProjectJARVIS");
                    Directory.CreateDirectory(dir);
                    File.AppendAllText(Path.Combine(dir, "mesh.log"), $"[{DateTimeOffset.Now:O}] {ex}\n");
                }
                catch { }
            }
        });
        _ = Task.Run(() => RunLanDiscoveryBeaconAsync(_cts.Token));
    }

    public void Stop()
    {
        _fileIndexEngine.StopWatching();
        _cts?.Cancel();
        try { _webApp?.StopAsync().GetAwaiter().GetResult(); } catch { }
        try { _udpBeacon?.Close(); } catch { }
        _webApp = null;
        UpdatePeerState(ConnectionState.Offline, "Server stopped");
    }

    private async Task HandlePairingRequestAsync(HttpContext ctx)
    {
        if (_accessControl.IsLockdownActive)
        {
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { error = "Pairing is blocked while JARVIS Emergency Lockdown is active." });
            return;
        }

        string body = await new StreamReader(ctx.Request.Body, Encoding.UTF8).ReadToEndAsync();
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
            await WriteJsonAsync(ctx.Response, new { error = "No active pairing offer or pairing code expired. Click 'Generate Fresh Pairing QR & Code' on Windows." });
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
            LastKnownLanEndpoint: ctx.Connection.RemoteIpAddress?.ToString(),
            LastKnownVpnEndpoint: null
        );

        bool approved = OnPairingApprovalRequested is null || await OnPairingApprovalRequested(candidate);
        if (!approved)
        {
            _database.LogActivity(peerName, "pairing.denied", PermissionCategory.CategoryD_SensitiveActions, false, "Owner declined pairing request.");
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { error = "Pairing declined by Windows owner." });
            return;
        }

        _database.UpsertPairedDevice(candidate);
        ActivePairingOffer = null;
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

    private async Task HandleSessionHandshakeAsync(HttpContext ctx)
    {
        if (_accessControl.IsLockdownActive)
        {
            ctx.Response.StatusCode = 403;
            await WriteJsonAsync(ctx.Response, new { state = ConnectionState.AccessDenied.ToString(), error = "JARVIS Emergency Lockdown is active." });
            return;
        }

        string body = await new StreamReader(ctx.Request.Body, Encoding.UTF8).ReadToEndAsync();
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

        var remoteIp = ctx.Connection.RemoteIpAddress ?? IPAddress.Loopback;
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
        var (currentLanIp, currentVpnIp, _) = HardwareDetector.DetectNetworkEndpoints();

        await WriteJsonAsync(ctx.Response, new
        {
            sessionId,
            serverNonce,
            expiresAtUtc = session.ExpiresAtUtc,
            connectionState = connType.ToString(),
            lanEndpoint = currentLanIp,
            vpnEndpoint = currentVpnIp,
            serverSignatureBase64 = Convert.ToBase64String(serverSig)
        });
    }

    private async Task HandleEncryptedEnvelopeAsync(HttpContext ctx)
    {
        string body = await new StreamReader(ctx.Request.Body, Encoding.UTF8).ReadToEndAsync();
        var envelope = JsonSerializer.Deserialize<EncryptedEnvelope>(body);
        if (envelope is null)
        {
            ctx.Response.StatusCode = 400;
            await WriteJsonAsync(ctx.Response, new { error = "Malformed envelope." });
            return;
        }

        var responseEnvelope = await ProcessEncryptedEnvelopeAsync(envelope, ctx.Connection.RemoteIpAddress);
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
                else if (cmdReq.Action.Equals("ai.vision", StringComparison.OrdinalIgnoreCase))
                {
                    var acl = _accessControl.AuthorizeCommand(cmdReq, isRemoteRequest: true);
                    if (!acl.Allowed)
                    {
                        _database.LogActivity(peer.DeviceName, cmdReq.Action, PermissionCategory.CategoryA_Basic, false, acl.Reason);
                        cmdRes = new CommandResponse(cmdReq.CommandId, false, acl.Reason, Category: PermissionCategory.CategoryA_Basic);
                    }
                    else
                    {
                        string prompt = cmdReq.Parameters.GetValueOrDefault("prompt", "Describe what is in this image.");
                        string imageBase64 = cmdReq.Parameters.GetValueOrDefault("imageBase64", "");
                        string reply = await _aiEngine.AnalyzeImageAsync(prompt, imageBase64);
                        _database.LogActivity(peer.DeviceName, cmdReq.Action, PermissionCategory.CategoryA_Basic, true, $"Vision Q&A: {prompt}");
                        cmdRes = new CommandResponse(cmdReq.CommandId, true, reply, Category: PermissionCategory.CategoryA_Basic);
                    }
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

            case "CommandResponse":
                var peerResp = JsonSerializer.Deserialize<CommandResponse>(plaintextJson);
                if (peerResp is not null)
                {
                    UpdateAlertStatusFromPeerResponse(peerResp);
                    _database.LogActivity(peer.DeviceName, "phone.response", PermissionCategory.CategoryB_DeviceOperations, peerResp.Success, peerResp.Message);
                    OnPeerCommandResponse?.Invoke(peer.DeviceName, peerResp);
                }
                return null; // No echo reply needed for a CommandResponse

            case "ConnectBrief":
                try
                {
                    using var briefDoc = JsonDocument.Parse(plaintextJson);
                    string summary = briefDoc.RootElement.TryGetProperty("summary", out var sp) ? (sp.GetString() ?? "") : "";
                    int itemCount = briefDoc.RootElement.TryGetProperty("itemCount", out var cp) ? cp.GetInt32() : 0;
                    if (!string.IsNullOrWhiteSpace(summary))
                    {
                        _database.LogActivity(peer.DeviceName, "inbox.connect_brief", PermissionCategory.CategoryC_PersonalInformation, true, $"Auto-connect brief ({itemCount} update(s))");
                        OnPeerConnectBriefReceived?.Invoke(peer.DeviceName, summary, itemCount);
                    }
                }
                catch { }
                return null;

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

    private async Task HandleWebSocketAsync(HttpContext ctx, CancellationToken ct)
    {
        if (!ctx.WebSockets.IsWebSocketRequest)
        {
            ctx.Response.StatusCode = 400;
            return;
        }

        string? sessionId = ctx.Request.Query["sessionId"];
        string? deviceId = ctx.Request.Query["deviceId"];
        if (string.IsNullOrWhiteSpace(sessionId) || string.IsNullOrWhiteSpace(deviceId)
            || _accessControl.ValidateSession(sessionId, deviceId) is null)
        {
            ctx.Response.StatusCode = 401;
            return;
        }

        var ws = await ctx.WebSockets.AcceptWebSocketAsync();
        var peerSocket = new ConnectedPeerSocket { Socket = ws, SessionId = sessionId };
        if (_connectedSockets.TryGetValue(deviceId, out var previous) && !ReferenceEquals(previous.Socket, ws))
        {
            try { previous.Socket.Abort(); } catch { }
        }
        _connectedSockets[deviceId] = peerSocket;
        var remoteIp = ctx.Connection.RemoteIpAddress ?? IPAddress.Loopback;
        var connState = IsTailscaleOrWireGuardAddress(remoteIp) ? ConnectionState.ConnectedRemotely : ConnectionState.ConnectedLocally;
        UpdatePeerState(connState, $"Live encrypted tunnel established with {deviceId}");

        // Flush any non-expired queued notifications as soon as the phone tunnel comes online
        _ = Task.Run(() => FlushQueuedNotificationsAsync(deviceId));

        byte[] buffer = new byte[64 * 1024];
        try
        {
            while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                using var ms = new MemoryStream();
                WebSocketReceiveResult result;
                do
                {
                    result = await ws.ReceiveAsync(buffer, ct);
                    if (result.MessageType == WebSocketMessageType.Close) break;
                    ms.Write(buffer, 0, result.Count);
                } while (!result.EndOfMessage && ms.Length < 4 * 1024 * 1024);

                if (result.MessageType == WebSocketMessageType.Close) break;
                string msg = Encoding.UTF8.GetString(ms.ToArray());
                var env = JsonSerializer.Deserialize<EncryptedEnvelope>(msg);
                if (env is not null)
                {
                    var reply = await ProcessEncryptedEnvelopeAsync(env, remoteIp);
                    if (reply is not null)
                    {
                        byte[] outBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(reply));
                        await peerSocket.SendLock.WaitAsync(ct);
                        try
                        {
                            if (ws.State == WebSocketState.Open)
                                await ws.SendAsync(outBytes, WebSocketMessageType.Text, true, ct);
                        }
                        finally { peerSocket.SendLock.Release(); }
                    }
                }
            }
        }
        catch { }
        finally
        {
            // Only remove if this socket is still the active socket for deviceId (prevents stale-socket race)
            if (_connectedSockets.TryGetValue(deviceId, out var current) && ReferenceEquals(current, peerSocket))
            {
                _connectedSockets.TryRemove(deviceId, out _);
                UpdatePeerState(ConnectionState.Offline, $"Peer {deviceId} disconnected");
            }
        }
    }

    public IReadOnlyList<NotificationDeliveryItem> GetNotificationTimeline()
    {
        var now = DateTimeOffset.UtcNow;
        foreach (var kv in _alertTimeline)
        {
            if (kv.Value.Status == "Queued" && now > kv.Value.ExpiresUtc)
            {
                var expired = kv.Value with { Status = "Expired", StatusDetail = $"Expired at {kv.Value.ExpiresUtc.ToLocalTime():HH:mm:ss} before phone reconnected." };
                _alertTimeline[kv.Key] = expired;
            }
        }
        return _alertTimeline.Values.OrderByDescending(x => x.CreatedUtc).Take(40).ToList();
    }

    public async Task<NotificationDeliveryItem> QueueOrSendNotificationAsync(
        string peerDeviceId,
        string title,
        string message,
        string category = "Alert",
        int expiryMinutes = 15,
        string? explicitAlertId = null)
    {
        string alertId = string.IsNullOrWhiteSpace(explicitAlertId) ? $"alert-{Guid.NewGuid():N}" : explicitAlertId.Trim();
        if (_alertTimeline.TryGetValue(alertId, out var existing) && existing.Status is "Queued" or "Sent" or "Posted on phone")
        {
            return existing; // Stable-ID duplicate prevention
        }

        var now = DateTimeOffset.UtcNow;
        var expires = now.AddMinutes(Math.Clamp(expiryMinutes, 1, 120));
        var item = new NotificationDeliveryItem(
            AlertId: alertId,
            PeerDeviceId: peerDeviceId,
            Title: title,
            Message: message,
            Category: category,
            CreatedUtc: now,
            ExpiresUtc: expires,
            Status: "Queued",
            StatusDetail: $"Queued until {expires.ToLocalTime():HH:mm:ss} (waiting for live phone tunnel).");

        _alertTimeline[alertId] = item;

        if (_connectedSockets.TryGetValue(peerDeviceId, out var peerEntry) && peerEntry.Socket.State == WebSocketState.Open)
        {
            var sent = await DispatchAlertNowAsync(item);
            return sent;
        }

        OnNotificationTimelineUpdated?.Invoke(item);
        return item;
    }

    public bool CancelQueuedNotification(string alertId)
    {
        if (_alertTimeline.TryGetValue(alertId, out var item) && item.Status == "Queued")
        {
            var cancelled = item with { Status = "Cancelled", StatusDetail = "Cancelled by owner before delivery." };
            _alertTimeline[alertId] = cancelled;
            OnNotificationTimelineUpdated?.Invoke(cancelled);
            return true;
        }
        return false;
    }

    public async Task FlushQueuedNotificationsAsync(string peerDeviceId)
    {
        var now = DateTimeOffset.UtcNow;
        var pending = _alertTimeline.Values
            .Where(a => a.PeerDeviceId == peerDeviceId && a.Status == "Queued")
            .OrderBy(a => a.CreatedUtc)
            .ToList();

        foreach (var item in pending)
        {
            if (now > item.ExpiresUtc)
            {
                var expired = item with { Status = "Expired", StatusDetail = $"Expired at {item.ExpiresUtc.ToLocalTime():HH:mm:ss}." };
                _alertTimeline[item.AlertId] = expired;
                OnNotificationTimelineUpdated?.Invoke(expired);
                continue;
            }
            await DispatchAlertNowAsync(item);
        }
    }

    public async Task<NotificationDeliveryItem> QueueOrSendDraftToPhoneAsync(
        string peerDeviceId,
        string recipient,
        string phone,
        string app,
        string tone,
        string message,
        int expiryMinutes = 30,
        string? explicitDraftId = null)
    {
        string draftId = string.IsNullOrWhiteSpace(explicitDraftId) ? $"draft-{Guid.NewGuid():N}"[..16] : explicitDraftId.Trim();
        if (_alertTimeline.TryGetValue(draftId, out var existing) && existing.Status is "Queued" or "Sent" or "Draft ready" or "Opened on phone")
        {
            return existing;
        }

        var now = DateTimeOffset.UtcNow;
        var expires = now.AddMinutes(Math.Clamp(expiryMinutes, 5, 180));
        string title = $"Draft ({app}) → {recipient}";
        var item = new NotificationDeliveryItem(
            AlertId: draftId,
            PeerDeviceId: peerDeviceId,
            Title: title,
            Message: message,
            Category: $"comm.draft|{recipient}|{phone}|{app}|{tone}",
            CreatedUtc: now,
            ExpiresUtc: expires,
            Status: "Queued",
            StatusDetail: $"Draft queued until {expires.ToLocalTime():HH:mm:ss} (preserved across reconnect).");

        _alertTimeline[draftId] = item;

        if (_connectedSockets.TryGetValue(peerDeviceId, out var peerEntry) && peerEntry.Socket.State == WebSocketState.Open)
        {
            return await DispatchAlertNowAsync(item);
        }

        OnNotificationTimelineUpdated?.Invoke(item);
        return item;
    }

    private async Task<NotificationDeliveryItem> DispatchAlertNowAsync(NotificationDeliveryItem item)
    {
        CommandRequest cmd;
        if (item.Category.StartsWith("comm.draft|", StringComparison.Ordinal))
        {
            var parts = item.Category.Split('|');
            cmd = new CommandRequest(
                CommandId: item.AlertId,
                Action: "comm.draft",
                Parameters: new Dictionary<string, string>
                {
                    ["draftId"] = item.AlertId,
                    ["recipient"] = parts.Length > 1 ? parts[1] : "",
                    ["phone"] = parts.Length > 2 ? parts[2] : "",
                    ["app"] = parts.Length > 3 ? parts[3] : "WhatsApp",
                    ["tone"] = parts.Length > 4 ? parts[4] : "Personal",
                    ["message"] = item.Message,
                    ["expiresAtUtc"] = item.ExpiresUtc.ToString("O")
                });
        }
        else
        {
            cmd = new CommandRequest(
                CommandId: item.AlertId,
                Action: "notify.send",
                Parameters: new Dictionary<string, string>
                {
                    ["alertId"] = item.AlertId,
                    ["title"] = item.Title,
                    ["message"] = item.Message,
                    ["category"] = item.Category,
                    ["expiresAtUtc"] = item.ExpiresUtc.ToString("O")
                });
        }

        bool sent = await SendCommandToPeerAsync(item.PeerDeviceId, cmd);
        var updated = sent
            ? item with { Status = "Sent", StatusDetail = "Sent over encrypted WebSocket — awaiting Android confirmation." }
            : item with { Status = "Queued", StatusDetail = $"Phone offline — queued until {item.ExpiresUtc.ToLocalTime():HH:mm:ss}." };

        _alertTimeline[item.AlertId] = updated;
        OnNotificationTimelineUpdated?.Invoke(updated);
        return updated;
    }

    private void UpdateAlertStatusFromPeerResponse(CommandResponse resp)
    {
        string alertId = resp.CommandId;
        string? deliveryStatus = null;
        string? detail = resp.Message;

        if (!string.IsNullOrWhiteSpace(resp.DataJson))
        {
            try
            {
                using var doc = JsonDocument.Parse(resp.DataJson);
                if (doc.RootElement.TryGetProperty("alertId", out var idProp) && !string.IsNullOrWhiteSpace(idProp.GetString()))
                    alertId = idProp.GetString()!;
                if (doc.RootElement.TryGetProperty("deliveryStatus", out var stProp))
                    deliveryStatus = stProp.GetString();
                if (doc.RootElement.TryGetProperty("reason", out var rProp) && !string.IsNullOrWhiteSpace(rProp.GetString()))
                    detail = rProp.GetString();
            }
            catch { }
        }

        if (_alertTimeline.TryGetValue(alertId, out var existing))
        {
            string finalStatus = deliveryStatus ?? (resp.Success ? "Posted on phone" : "Failed");
            var updated = existing with { Status = finalStatus, StatusDetail = detail ?? resp.Message };
            _alertTimeline[alertId] = updated;
            OnNotificationTimelineUpdated?.Invoke(updated);
        }
    }

    public async Task<bool> SendCommandToPeerAsync(string peerDeviceId, CommandRequest command)
    {
        if (!_connectedSockets.TryGetValue(peerDeviceId, out var peerEntry) || peerEntry.Socket.State != WebSocketState.Open)
            return false;

        // Always use the exact session bound to this live WebSocket (prevents stale-session encryption mismatch)
        var session = _accessControl.ValidateSession(peerEntry.SessionId, peerDeviceId)
            ?? _accessControl.GetActiveSessions()
                .Where(s => s.PeerDeviceId == peerDeviceId)
                .OrderByDescending(s => s.IssuedAtUtc)
                .FirstOrDefault();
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
        await peerEntry.SendLock.WaitAsync();
        try
        {
            if (peerEntry.Socket.State != WebSocketState.Open) return false;
            await peerEntry.Socket.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            peerEntry.SendLock.Release();
        }
    }

    private async Task<CommandResponse> HandleDownloadFileAsync(CommandRequest req)
    {
        try
        {
            string folder = req.Parameters.GetValueOrDefault("folder", "all");
            string relPath = req.Parameters.GetValueOrDefault("file", "").Trim();
            string? safePath = null;

            if (!folder.Equals("all", StringComparison.OrdinalIgnoreCase))
            {
                string candidate = _automation.ResolveSafePath(folder, relPath);
                if (File.Exists(candidate)) safePath = candidate;
            }

            if (safePath is null && !string.IsNullOrWhiteSpace(relPath))
            {
                var snap = _fileIndexEngine.RefreshNow();
                var match = snap.Files.FirstOrDefault(f =>
                    f.FileName.Contains(relPath, StringComparison.OrdinalIgnoreCase) ||
                    f.RelativePath.Contains(relPath, StringComparison.OrdinalIgnoreCase));
                if (match is not null)
                {
                    folder = match.FolderAlias;
                    relPath = match.RelativePath;
                    safePath = _automation.ResolveSafePath(folder, relPath);
                }
            }

            if (safePath is null || !File.Exists(safePath))
                return new CommandResponse(req.CommandId, false, $"File '{relPath}' not found in allowlisted folders.", Category: PermissionCategory.CategoryC_PersonalInformation);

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
            var peerEntry = kv.Value;
            if (peerEntry.Socket.State != WebSocketState.Open) continue;
            var session = _accessControl.ValidateSession(peerEntry.SessionId, kv.Key)
                ?? _accessControl.GetActiveSessions()
                    .Where(s => s.PeerDeviceId == kv.Key)
                    .OrderByDescending(s => s.IssuedAtUtc)
                    .FirstOrDefault();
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
                await peerEntry.SendLock.WaitAsync();
                try
                {
                    if (peerEntry.Socket.State == WebSocketState.Open)
                        await peerEntry.Socket.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
                }
                finally { peerEntry.SendLock.Release(); }
            }
            catch { }
        }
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

    private static async Task WriteJsonAsync(HttpResponse resp, object obj)
    {
        resp.ContentType = "application/json; charset=utf-8";
        await resp.WriteAsync(JsonSerializer.Serialize(obj));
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
        if (b[0] == 100 && b[1] >= 64 && b[1] <= 127) return true;
        return false;
    }

    private static bool IsTailscaleOrWireGuardAddress(IPAddress ip)
    {
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
        byte[] b = ip.GetAddressBytes();
        return b.Length == 4 && b[0] == 100 && b[1] >= 64 && b[1] <= 127;
    }

    private bool ValidateAuthenticatedOtaRequest(HttpContext ctx)
    {
        if (_accessControl.IsLockdownActive || _accessControl.IsRemoteAccessPaused)
            return false;
        string? deviceId = ctx.Request.Headers["X-Jarvis-Device-Id"].FirstOrDefault();
        string? sessionId = ctx.Request.Headers["X-Jarvis-Session-Id"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(deviceId) || string.IsNullOrWhiteSpace(sessionId))
            return false;
        var peer = _database.GetPairedDevice(deviceId);
        if (peer is null || peer.IsRevoked) return false;
        return _accessControl.ValidateSession(sessionId, deviceId) is not null;
    }

    private async Task HandleOtaLatestAsync(HttpContext ctx)
    {
        if (!ValidateAuthenticatedOtaRequest(ctx))
        {
            ctx.Response.StatusCode = 401;
            await WriteJsonAsync(ctx.Response, new { error = "Authenticated paired session required for OTA metadata." });
            return;
        }

        var manifest = await _otaReleaseManager.GetSignedLatestManifestAsync(_identity.SigningPrivateKeyPkcs8);
        if (manifest is null)
        {
            ctx.Response.StatusCode = 404;
            await WriteJsonAsync(ctx.Response, new { error = "No signed Android APK found on laptop." });
            return;
        }
        await WriteJsonAsync(ctx.Response, manifest);
    }

    private async Task HandleOtaDownloadByIdAsync(HttpContext ctx, string artifactId)
    {
        if (!ValidateAuthenticatedOtaRequest(ctx))
        {
            ctx.Response.StatusCode = 401;
            await WriteJsonAsync(ctx.Response, new { error = "Authenticated paired session required for OTA download." });
            return;
        }

        var apk = await _otaReleaseManager.FindArtifactByIdAsync(artifactId);
        if (apk is null)
        {
            ctx.Response.StatusCode = 404;
            await WriteJsonAsync(ctx.Response, new { error = $"OTA artifact '{artifactId}' not found." });
            return;
        }
        ctx.Response.ContentType = "application/vnd.android.package-archive";
        ctx.Response.Headers["Accept-Ranges"] = "bytes";
        ctx.Response.Headers["Content-Disposition"] = $"attachment; filename=\"{apk.Name}\"";

        // Support HTTP Range resumption for interrupted OTA downloads
        string? rangeHeader = ctx.Request.Headers["Range"].FirstOrDefault();
        if (!string.IsNullOrWhiteSpace(rangeHeader) && rangeHeader.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase))
        {
            string rangeVal = rangeHeader["bytes=".Length..].Trim();
            string[] parts = rangeVal.Split('-');
            if (long.TryParse(parts[0], out long start) && start >= 0 && start < apk.Length)
            {
                long end = (parts.Length > 1 && long.TryParse(parts[1], out long parsedEnd) && parsedEnd < apk.Length)
                    ? parsedEnd
                    : apk.Length - 1;
                long length = end - start + 1;
                ctx.Response.StatusCode = 206;
                ctx.Response.ContentLength = length;
                ctx.Response.Headers["Content-Range"] = $"bytes {start}-{end}/{apk.Length}";
                await ctx.Response.SendFileAsync(apk.FullName, start, length);
                return;
            }
        }

        ctx.Response.ContentLength = apk.Length;
        await ctx.Response.SendFileAsync(apk.FullName);
    }

    public void Dispose()
    {
        Stop();
        _fileIndexEngine.Dispose();
        _cts?.Dispose();
    }
}
