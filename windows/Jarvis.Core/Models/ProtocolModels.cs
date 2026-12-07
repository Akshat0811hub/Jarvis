using System.Text.Json.Serialization;

namespace Jarvis.Core.Models;

public enum ConnectionState
{
    ConnectedLocally,
    ConnectedRemotely,
    Connecting,
    Reconnecting,
    Offline,
    DeviceUnavailable,
    AuthRequired,
    AccessDenied
}

public enum PermissionCategory
{
    CategoryA_Basic = 0,
    CategoryB_DeviceOperations = 1,
    CategoryC_PersonalInformation = 2,
    CategoryD_SensitiveActions = 3
}

public enum LocationStatus
{
    Available,
    Approximate,
    PermissionDenied,
    Unavailable,
    Paused,
    OfflineCached
}

public enum TargetDevice
{
    Windows,
    Android,
    Both
}

public sealed record DeviceIdentity(
    string DeviceId,
    string DeviceName,
    string Platform, // "Windows" or "Android"
    string SigningPublicKeyBase64,
    string KeyAgreementPublicKeyBase64,
    DateTimeOffset CreatedAtUtc
);

public sealed record PairedDeviceRecord(
    string DeviceId,
    string DeviceName,
    string Platform,
    string SigningPublicKeyBase64,
    string KeyAgreementPublicKeyBase64,
    DateTimeOffset PairedAtUtc,
    DateTimeOffset? LastSeenUtc,
    bool IsRevoked,
    string? LastKnownLanEndpoint,
    string? LastKnownVpnEndpoint
);

public sealed record ActiveSession(
    string SessionId,
    string PeerDeviceId,
    byte[] SharedSecretKey,
    DateTimeOffset IssuedAtUtc,
    DateTimeOffset ExpiresAtUtc,
    ConnectionState ConnectionType
)
{
    public bool IsExpired => DateTimeOffset.UtcNow >= ExpiresAtUtc;
}

public sealed record PairingOffer(
    string DeviceId,
    string DeviceName,
    string Platform,
    string SigningPublicKeyBase64,
    string KeyAgreementPublicKeyBase64,
    string OneTimeCode,
    string? LanEndpoint,
    string? VpnEndpoint,
    int Port,
    DateTimeOffset ExpiresAtUtc
);

public sealed record EncryptedEnvelope(
    string Version,
    string MessageId,
    DateTimeOffset TimestampUtc,
    string SenderDeviceId,
    string TargetDeviceId,
    string SessionId,
    string MessageType,
    string NonceBase64,
    string CiphertextBase64,
    string TagBase64,
    string SignatureBase64
);

public sealed record CommandRequest(
    string CommandId,
    string Action,
    Dictionary<string, string> Parameters,
    bool UserConfirmed = false,
    string? ConfirmationToken = null
);

public sealed record CommandResponse(
    string CommandId,
    bool Success,
    string Message,
    string? DataJson = null,
    bool RequiresConfirmation = false,
    string? ConfirmationToken = null,
    PermissionCategory Category = PermissionCategory.CategoryA_Basic
);

public sealed record DeviceLocationReport(
    string DeviceId,
    string DeviceName,
    string Platform,
    LocationStatus Status,
    double? Latitude,
    double? Longitude,
    double? AccuracyMeters,
    string Provider,
    DateTimeOffset TimestampUtc,
    int? BatteryPercent,
    bool? IsCharging,
    string? Note = null
);

public sealed record DeviceStatusSnapshot(
    string DeviceId,
    string DeviceName,
    string Platform,
    ConnectionState ConnectionState,
    int? BatteryPercent,
    bool? IsCharging,
    double? CpuUsagePercent,
    double? MemoryUsedGb,
    double? MemoryTotalGb,
    double? DiskFreeGb,
    double? DiskTotalGb,
    string NetworkSummary,
    DateTimeOffset CapturedAtUtc
);

public sealed record HardwareProfile(
    string OsCaption,
    string OsVersion,
    string Architecture,
    string ProcessorName,
    int PhysicalCores,
    int LogicalProcessors,
    double TotalRamGb,
    string GpuName,
    double GpuVramGb,
    double SystemDriveFreeGb,
    double SystemDriveTotalGb,
    bool HasBattery,
    int? BatteryPercent,
    string? LanIpAddress,
    string? VpnIpAddress,
    string? VpnProvider,
    string RecommendedAiTier,
    string RecommendedOllamaModel,
    string RecommendedSttEngine
);

public sealed record FileTransferManifest(
    string TransferId,
    string FileName,
    long TotalBytes,
    string Sha256Hex,
    int ChunkSizeBytes,
    int TotalChunks,
    string TargetFolderAlias
);

public sealed record FileIndexEntry(
    string FolderAlias,
    string FileName,
    string RelativePath,
    long SizeBytes,
    DateTimeOffset LastModifiedUtc,
    string Extension
);

public sealed record FileIndexSnapshot(
    string DeviceId,
    string DeviceName,
    DateTimeOffset CapturedAtUtc,
    int TotalFiles,
    List<FileIndexEntry> Files
);

public sealed record ActivityLogEntry(
    long Id,
    DateTimeOffset TimestampUtc,
    string SourceDevice,
    string Action,
    PermissionCategory Category,
    bool Allowed,
    string Summary
);

public sealed record RoutedIntent(
    TargetDevice Target,
    string Action,
    Dictionary<string, string> Parameters,
    PermissionCategory Category,
    bool IsEmergencyLockdown,
    string OriginalText,
    string DetectedLanguage
);
