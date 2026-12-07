using System.Text.Json;
using Jarvis.Core.Models;
using Jarvis.Core.Security;
using Microsoft.Data.Sqlite;

namespace Jarvis.Core.Storage;

/// <summary>
/// Local SQLite storage with DPAPI-encrypted sensitive columns (location coordinates, memory, device keys).
/// Supports configurable location retention and complete user-initiated data deletion.
/// </summary>
public sealed class JarvisDatabase
{
    private readonly string _connectionString;
    private readonly DpapiSecretStore _secretStore;
    private readonly object _lock = new();

    public string DatabasePath { get; }

    public JarvisDatabase(string baseDataDirectory, DpapiSecretStore secretStore)
    {
        Directory.CreateDirectory(baseDataDirectory);
        DatabasePath = Path.Combine(baseDataDirectory, "jarvis_local.db");
        _connectionString = new SqliteConnectionStringBuilder { DataSource = DatabasePath }.ToString();
        _secretStore = secretStore;
        InitializeSchema();
    }

    private void InitializeSchema()
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                CREATE TABLE IF NOT EXISTS PairedDevices (
                    DeviceId TEXT PRIMARY KEY,
                    DeviceName TEXT NOT NULL,
                    Platform TEXT NOT NULL,
                    SigningPublicKeyBase64 TEXT NOT NULL,
                    KeyAgreementPublicKeyBase64 TEXT NOT NULL,
                    PairedAtUtc TEXT NOT NULL,
                    LastSeenUtc TEXT NULL,
                    IsRevoked INTEGER NOT NULL DEFAULT 0,
                    LastKnownLanEndpoint TEXT NULL,
                    LastKnownVpnEndpoint TEXT NULL
                );

                CREATE TABLE IF NOT EXISTS LocationHistory (
                    Id INTEGER PRIMARY KEY AUTOINCREMENT,
                    DeviceId TEXT NOT NULL,
                    TimestampUtc TEXT NOT NULL,
                    EncryptedPayload TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS ActivityLogs (
                    Id INTEGER PRIMARY KEY AUTOINCREMENT,
                    TimestampUtc TEXT NOT NULL,
                    SourceDevice TEXT NOT NULL,
                    Action TEXT NOT NULL,
                    Category INTEGER NOT NULL,
                    Allowed INTEGER NOT NULL,
                    Summary TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS LocalMemory (
                    Key TEXT PRIMARY KEY,
                    EncryptedValue TEXT NOT NULL,
                    UpdatedAtUtc TEXT NOT NULL
                );
            ";
            cmd.ExecuteNonQuery();
        }
    }

    public void UpsertPairedDevice(PairedDeviceRecord device)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                INSERT INTO PairedDevices
                    (DeviceId, DeviceName, Platform, SigningPublicKeyBase64, KeyAgreementPublicKeyBase64,
                     PairedAtUtc, LastSeenUtc, IsRevoked, LastKnownLanEndpoint, LastKnownVpnEndpoint)
                VALUES
                    ($id, $name, $platform, $signPub, $ecdhPub, $pairedAt, $lastSeen, $revoked, $lan, $vpn)
                ON CONFLICT(DeviceId) DO UPDATE SET
                    DeviceName = excluded.DeviceName,
                    SigningPublicKeyBase64 = excluded.SigningPublicKeyBase64,
                    KeyAgreementPublicKeyBase64 = excluded.KeyAgreementPublicKeyBase64,
                    LastSeenUtc = excluded.LastSeenUtc,
                    IsRevoked = excluded.IsRevoked,
                    LastKnownLanEndpoint = excluded.LastKnownLanEndpoint,
                    LastKnownVpnEndpoint = excluded.LastKnownVpnEndpoint;
            ";
            cmd.Parameters.AddWithValue("$id", device.DeviceId);
            cmd.Parameters.AddWithValue("$name", device.DeviceName);
            cmd.Parameters.AddWithValue("$platform", device.Platform);
            cmd.Parameters.AddWithValue("$signPub", device.SigningPublicKeyBase64);
            cmd.Parameters.AddWithValue("$ecdhPub", device.KeyAgreementPublicKeyBase64);
            cmd.Parameters.AddWithValue("$pairedAt", device.PairedAtUtc.ToString("O"));
            cmd.Parameters.AddWithValue("$lastSeen", (object?)device.LastSeenUtc?.ToString("O") ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$revoked", device.IsRevoked ? 1 : 0);
            cmd.Parameters.AddWithValue("$lan", (object?)device.LastKnownLanEndpoint ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$vpn", (object?)device.LastKnownVpnEndpoint ?? DBNull.Value);
            cmd.ExecuteNonQuery();
        }
    }

    public PairedDeviceRecord? GetPairedDevice(string deviceId)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT * FROM PairedDevices WHERE DeviceId = $id;";
            cmd.Parameters.AddWithValue("$id", deviceId);
            using var reader = cmd.ExecuteReader();
            if (!reader.Read()) return null;
            return ReadPairedDevice(reader);
        }
    }

    public List<PairedDeviceRecord> GetAllPairedDevices()
    {
        lock (_lock)
        {
            var list = new List<PairedDeviceRecord>();
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT * FROM PairedDevices ORDER BY PairedAtUtc DESC;";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                list.Add(ReadPairedDevice(reader));
            }
            return list;
        }
    }

    public void RevokePairedDevice(string deviceId)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "UPDATE PairedDevices SET IsRevoked = 1 WHERE DeviceId = $id;";
            cmd.Parameters.AddWithValue("$id", deviceId);
            cmd.ExecuteNonQuery();
        }
    }

    public void SaveLocationReport(DeviceLocationReport report)
    {
        string json = JsonSerializer.Serialize(report);
        string encrypted = _secretStore.ProtectString(json);
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                INSERT INTO LocationHistory (DeviceId, TimestampUtc, EncryptedPayload)
                VALUES ($deviceId, $ts, $payload);
            ";
            cmd.Parameters.AddWithValue("$deviceId", report.DeviceId);
            cmd.Parameters.AddWithValue("$ts", report.TimestampUtc.ToString("O"));
            cmd.Parameters.AddWithValue("$payload", encrypted);
            cmd.ExecuteNonQuery();
        }
    }

    public List<DeviceLocationReport> GetLocationHistory(string? deviceId = null, int limit = 50)
    {
        lock (_lock)
        {
            var list = new List<DeviceLocationReport>();
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = deviceId is null
                ? "SELECT EncryptedPayload FROM LocationHistory ORDER BY Id DESC LIMIT $limit;"
                : "SELECT EncryptedPayload FROM LocationHistory WHERE DeviceId = $deviceId ORDER BY Id DESC LIMIT $limit;";
            if (deviceId is not null) cmd.Parameters.AddWithValue("$deviceId", deviceId);
            cmd.Parameters.AddWithValue("$limit", limit);

            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                try
                {
                    string decrypted = _secretStore.UnprotectString(reader.GetString(0));
                    var report = JsonSerializer.Deserialize<DeviceLocationReport>(decrypted);
                    if (report is not null) list.Add(report);
                }
                catch
                {
                    // Skip corrupted/unreadable record
                }
            }
            return list;
        }
    }

    public int PurgeLocationHistoryOlderThan(TimeSpan retention)
    {
        DateTimeOffset cutoff = DateTimeOffset.UtcNow - retention;
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "DELETE FROM LocationHistory WHERE TimestampUtc < $cutoff;";
            cmd.Parameters.AddWithValue("$cutoff", cutoff.ToString("O"));
            return cmd.ExecuteNonQuery();
        }
    }

    public int DeleteAllLocationHistory()
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "DELETE FROM LocationHistory;";
            return cmd.ExecuteNonQuery();
        }
    }

    public void LogActivity(string sourceDevice, string action, PermissionCategory category, bool allowed, string summary)
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                INSERT INTO ActivityLogs (TimestampUtc, SourceDevice, Action, Category, Allowed, Summary)
                VALUES ($ts, $src, $action, $cat, $allowed, $summary);
            ";
            cmd.Parameters.AddWithValue("$ts", DateTimeOffset.UtcNow.ToString("O"));
            cmd.Parameters.AddWithValue("$src", sourceDevice);
            cmd.Parameters.AddWithValue("$action", action);
            cmd.Parameters.AddWithValue("$cat", (int)category);
            cmd.Parameters.AddWithValue("$allowed", allowed ? 1 : 0);
            cmd.Parameters.AddWithValue("$summary", summary);
            cmd.ExecuteNonQuery();
        }
    }

    public List<ActivityLogEntry> GetActivityLogs(int limit = 100)
    {
        lock (_lock)
        {
            var list = new List<ActivityLogEntry>();
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT Id, TimestampUtc, SourceDevice, Action, Category, Allowed, Summary FROM ActivityLogs ORDER BY Id DESC LIMIT $limit;";
            cmd.Parameters.AddWithValue("$limit", limit);
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                list.Add(new ActivityLogEntry(
                    Id: reader.GetInt64(0),
                    TimestampUtc: DateTimeOffset.Parse(reader.GetString(1)),
                    SourceDevice: reader.GetString(2),
                    Action: reader.GetString(3),
                    Category: (PermissionCategory)reader.GetInt32(4),
                    Allowed: reader.GetInt32(5) == 1,
                    Summary: reader.GetString(6)
                ));
            }
            return list;
        }
    }

    public void SaveMemory(string key, string value)
    {
        string encrypted = _secretStore.ProtectString(value);
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                INSERT INTO LocalMemory (Key, EncryptedValue, UpdatedAtUtc)
                VALUES ($k, $v, $ts)
                ON CONFLICT(Key) DO UPDATE SET EncryptedValue = excluded.EncryptedValue, UpdatedAtUtc = excluded.UpdatedAtUtc;
            ";
            cmd.Parameters.AddWithValue("$k", key);
            cmd.Parameters.AddWithValue("$v", encrypted);
            cmd.Parameters.AddWithValue("$ts", DateTimeOffset.UtcNow.ToString("O"));
            cmd.ExecuteNonQuery();
        }
    }

    public Dictionary<string, string> GetAllMemories()
    {
        lock (_lock)
        {
            var dict = new Dictionary<string, string>();
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT Key, EncryptedValue FROM LocalMemory ORDER BY UpdatedAtUtc DESC;";
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                try
                {
                    dict[reader.GetString(0)] = _secretStore.UnprotectString(reader.GetString(1));
                }
                catch { }
            }
            return dict;
        }
    }

    public void DeleteAllMemories()
    {
        lock (_lock)
        {
            using var conn = new SqliteConnection(_connectionString);
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "DELETE FROM LocalMemory;";
            cmd.ExecuteNonQuery();
        }
    }

    private static PairedDeviceRecord ReadPairedDevice(SqliteDataReader r)
    {
        return new PairedDeviceRecord(
            DeviceId: r.GetString(0),
            DeviceName: r.GetString(1),
            Platform: r.GetString(2),
            SigningPublicKeyBase64: r.GetString(3),
            KeyAgreementPublicKeyBase64: r.GetString(4),
            PairedAtUtc: DateTimeOffset.Parse(r.GetString(5)),
            LastSeenUtc: r.IsDBNull(6) ? null : DateTimeOffset.Parse(r.GetString(6)),
            IsRevoked: r.GetInt32(7) == 1,
            LastKnownLanEndpoint: r.IsDBNull(8) ? null : r.GetString(8),
            LastKnownVpnEndpoint: r.IsDBNull(9) ? null : r.GetString(9)
        );
    }
}
