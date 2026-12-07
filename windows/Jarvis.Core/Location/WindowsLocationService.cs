using Jarvis.Core.Models;
using Jarvis.Core.Security;
using Jarvis.Core.Storage;
using Jarvis.Core.SystemIntel;
using Windows.Devices.Geolocation;

namespace Jarvis.Core.Location;

/// <summary>
/// Collects real Windows laptop location using Windows.Devices.Geolocation.Geolocator.
/// Persists location-sharing pause state across restarts and never fabricates GPS coordinates.
/// </summary>
public sealed class WindowsLocationService
{
    private const string PauseKey = "jarvis_location_paused_v1";
    private readonly string _deviceId;
    private readonly string _deviceName;
    private readonly JarvisDatabase _database;
    private readonly DpapiSecretStore? _secretStore;
    private bool _isLocationSharingPaused;

    public bool IsLocationSharingPaused
    {
        get => _isLocationSharingPaused;
        set
        {
            _isLocationSharingPaused = value;
            _secretStore?.SaveStringSecret(PauseKey, value ? "1" : "0");
        }
    }

    public int RetentionDays { get; set; } = 7;
    public DeviceLocationReport? LastKnownLocation { get; private set; }

    public WindowsLocationService(
        string deviceId,
        string deviceName,
        JarvisDatabase database,
        DpapiSecretStore? secretStore = null)
    {
        _deviceId = deviceId;
        _deviceName = deviceName;
        _database = database;
        _secretStore = secretStore;
        _isLocationSharingPaused = _secretStore?.LoadStringSecret(PauseKey) == "1";
        LastKnownLocation = _database.GetLocationHistory(deviceId, 1).FirstOrDefault();
    }

    public async Task<DeviceLocationReport> GetCurrentLocationAsync(CancellationToken ct = default)
    {
        var (_, batteryPct, isCharging) = HardwareDetector.GetBatteryStatus();

        if (IsLocationSharingPaused)
        {
            return new DeviceLocationReport(
                DeviceId: _deviceId,
                DeviceName: _deviceName,
                Platform: "Windows",
                Status: LocationStatus.Paused,
                Latitude: null,
                Longitude: null,
                AccuracyMeters: null,
                Provider: "UserPaused",
                TimestampUtc: DateTimeOffset.UtcNow,
                BatteryPercent: batteryPct,
                IsCharging: isCharging,
                Note: "Location sharing is paused by the owner."
            );
        }

        try
        {
            var accessStatus = await Geolocator.RequestAccessAsync().AsTask(ct);
            if (accessStatus == GeolocationAccessStatus.Denied)
            {
                return new DeviceLocationReport(
                    DeviceId: _deviceId,
                    DeviceName: _deviceName,
                    Platform: "Windows",
                    Status: LocationStatus.PermissionDenied,
                    Latitude: null,
                    Longitude: null,
                    AccuracyMeters: null,
                    Provider: "WindowsLocationAPI",
                    TimestampUtc: DateTimeOffset.UtcNow,
                    BatteryPercent: batteryPct,
                    IsCharging: isCharging,
                    Note: "Enable Windows Settings > Privacy & security > Location to allow laptop location."
                );
            }

            var geolocator = new Geolocator
            {
                DesiredAccuracy = PositionAccuracy.Default
            };

            using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeoutCts.CancelAfter(TimeSpan.FromSeconds(10));

            Geoposition pos = await geolocator
                .GetGeopositionAsync(maximumAge: TimeSpan.FromMinutes(2), timeout: TimeSpan.FromSeconds(8))
                .AsTask(timeoutCts.Token);

            var coord = pos.Coordinate;
            double lat = coord.Point.Position.Latitude;
            double lon = coord.Point.Position.Longitude;
            double accuracy = coord.Accuracy;
            string source = coord.PositionSource.ToString();

            var status = accuracy > 500 ? LocationStatus.Approximate : LocationStatus.Available;
            var report = new DeviceLocationReport(
                DeviceId: _deviceId,
                DeviceName: _deviceName,
                Platform: "Windows",
                Status: status,
                Latitude: lat,
                Longitude: lon,
                AccuracyMeters: Math.Round(accuracy, 1),
                Provider: $"WindowsLocation ({source})",
                TimestampUtc: coord.Timestamp.ToUniversalTime(),
                BatteryPercent: batteryPct,
                IsCharging: isCharging,
                Note: status == LocationStatus.Approximate
                    ? "Approximate Wi-Fi/IP-assisted Windows location (no hardware GPS)."
                    : "Verified Windows Location API fix."
            );

            LastKnownLocation = report;
            _database.SaveLocationReport(report);
            _database.PurgeLocationHistoryOlderThan(TimeSpan.FromDays(Math.Max(1, RetentionDays)));
            return report;
        }
        catch (Exception ex)
        {
            if (LastKnownLocation is not null && LastKnownLocation.Latitude.HasValue)
            {
                return LastKnownLocation with
                {
                    Status = LocationStatus.OfflineCached,
                    BatteryPercent = batteryPct,
                    IsCharging = isCharging,
                    Note = $"Live Windows location unavailable ({ex.Message}); showing last cached position."
                };
            }

            return new DeviceLocationReport(
                DeviceId: _deviceId,
                DeviceName: _deviceName,
                Platform: "Windows",
                Status: LocationStatus.Unavailable,
                Latitude: null,
                Longitude: null,
                AccuracyMeters: null,
                Provider: "WindowsLocationAPI",
                TimestampUtc: DateTimeOffset.UtcNow,
                BatteryPercent: batteryPct,
                IsCharging: isCharging,
                Note: $"Location unavailable on this laptop ({ex.Message}). Never fabricated."
            );
        }
    }
}
