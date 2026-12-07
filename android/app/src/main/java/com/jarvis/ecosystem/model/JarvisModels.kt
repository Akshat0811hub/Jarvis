package com.jarvis.ecosystem.model

enum class ConnectionState {
    ConnectedLocally,
    ConnectedRemotely,
    Connecting,
    Reconnecting,
    Offline,
    DeviceUnavailable,
    AuthRequired,
    AccessDenied
}

enum class PermissionCategory {
    CategoryA_Basic,
    CategoryB_DeviceOperations,
    CategoryC_PersonalInformation,
    CategoryD_SensitiveActions
}

enum class LocationStatus {
    Available,
    Approximate,
    PermissionDenied,
    Unavailable,
    Paused,
    OfflineCached
}

enum class TargetDevice {
    Windows,
    Android,
    Both
}

enum class JarvisScreen(val title: String) {
    Welcome("Welcome"),
    DevicePairing("Device Pairing"),
    VoiceEnrolment("Voice Enrolment"),
    AssistantHome("Assistant Home"),
    LiveVoice("Live Voice"),
    DeviceManagement("Devices"),
    FindMyDevices("Find My Devices"),
    LocationMap("Location Map"),
    LaptopControl("Laptop Control"),
    PhoneControl("Phone Control"),
    FileSharing("File Sharing"),
    AiModelSettings("AI Models"),
    MemoryManagement("Memory"),
    PrivacyDashboard("Privacy"),
    SecurityCentre("Security Centre"),
    ConnectionSettings("Connections"),
    AutomationRoutines("Routines"),
    ActivityHistory("Activity Log")
}

data class DeviceIdentity(
    val deviceId: String,
    val deviceName: String,
    val platform: String = "Android",
    val signingPublicKeyBase64: String,
    val keyAgreementPublicKeyBase64: String
)

data class PairedLaptop(
    val deviceId: String,
    val deviceName: String,
    val signingPublicKeyBase64: String,
    val keyAgreementPublicKeyBase64: String,
    val lanEndpoint: String?,
    val vpnEndpoint: String?,
    val port: Int = 8443
)

data class EncryptedEnvelope(
    val version: String,
    val messageId: String,
    val timestampUtc: String,
    val senderDeviceId: String,
    val targetDeviceId: String,
    val sessionId: String,
    val messageType: String,
    val nonceBase64: String,
    val ciphertextBase64: String,
    val tagBase64: String,
    val signatureBase64: String
)

data class CommandRequest(
    val commandId: String,
    val action: String,
    val parameters: Map<String, String> = emptyMap(),
    val userConfirmed: Boolean = false,
    val confirmationToken: String? = null
)

data class CommandResponse(
    val commandId: String,
    val success: Boolean,
    val message: String,
    val dataJson: String? = null,
    val requiresConfirmation: Boolean = false,
    val confirmationToken: String? = null
)

data class DeviceLocationReport(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val status: LocationStatus,
    val latitude: Double?,
    val longitude: Double?,
    val accuracyMeters: Double?,
    val provider: String,
    val timestampUtc: String,
    val batteryPercent: Int?,
    val isCharging: Boolean?,
    val note: String? = null
)

data class RoutedIntent(
    val target: TargetDevice,
    val action: String,
    val parameters: Map<String, String>,
    val category: PermissionCategory,
    val isEmergencyLockdown: Boolean,
    val originalText: String,
    val detectedLanguage: String,
    val needsDeviceClarification: Boolean = false
)

data class ActivityLogItem(
    val timestamp: String,
    val source: String,
    val action: String,
    val allowed: Boolean,
    val summary: String
)

data class AutomationRoutine(
    val id: String,
    val name: String,
    val description: String,
    val steps: List<Pair<String, Map<String, String>>>
)

data class FileIndexEntry(
    val folderAlias: String,
    val fileName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val lastModifiedUtc: String,
    val extension: String
)

data class FileIndexSnapshot(
    val deviceId: String,
    val deviceName: String,
    val capturedAtUtc: String,
    val files: List<FileIndexEntry>
)

data class PendingFileRequest(
    val id: String,
    val folderAlias: String,
    val relativePath: String,
    val fileName: String,
    val requestedAtUtc: String
)
