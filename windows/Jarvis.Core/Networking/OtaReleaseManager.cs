using System.Text;
using System.Text.RegularExpressions;
using Jarvis.Core.Security;

namespace Jarvis.Core.Networking;

public sealed record OtaReleaseManifest(
    string ArtifactId,
    string PackageName,
    int VersionCode,
    string VersionName,
    string FileName,
    long SizeBytes,
    string Sha256Hex,
    DateTimeOffset UpdatedAtUtc,
    string SignatureBase64
);

/// <summary>
/// Selects Android OTA releases strictly by verified semantic version metadata (highest valid version),
/// generates a laptop-signed release manifest (ECDSA SHA-256 DER), and serves the exact artifact by ID.
/// </summary>
public sealed class OtaReleaseManager
{
    public const string AndroidPackageName = "com.jarvis.ecosystem";
    private readonly IReadOnlyList<string> _searchDirectories;

    public OtaReleaseManager(IEnumerable<string>? customSearchDirectories = null)
    {
        _searchDirectories = customSearchDirectories?.ToList() ??
        [
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "ProjectJARVIS", "ota"),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "Jarvis", "dist", "android")
        ];
    }

    public static bool TryParseApkVersion(string fileName, out int versionCode, out string versionName)
    {
        var m = Regex.Match(fileName, @"^JARVIS-Android-(\d+)\.(\d+)\.(\d+)-signed\.apk$", RegexOptions.IgnoreCase);
        if (!m.Success)
        {
            versionCode = 0;
            versionName = "";
            return false;
        }

        int major = int.Parse(m.Groups[1].Value);
        int minor = int.Parse(m.Groups[2].Value);
        int patch = int.Parse(m.Groups[3].Value);
        versionCode = major * 10000 + minor * 100 + patch;
        versionName = $"{major}.{minor}.{patch}";
        return true;
    }

    public FileInfo? FindHighestVersionApk()
    {
        return _searchDirectories
            .Where(Directory.Exists)
            .SelectMany(d => Directory.EnumerateFiles(d, "JARVIS-Android-*-signed.apk"))
            .Select(p => new FileInfo(p))
            .Select(fi => (File: fi, Valid: TryParseApkVersion(fi.Name, out int vc, out _), VersionCode: vc))
            .Where(x => x.Valid && x.File.Length > 0)
            .OrderByDescending(x => x.VersionCode)
            .ThenByDescending(x => x.File.LastWriteTimeUtc)
            .Select(x => x.File)
            .FirstOrDefault();
    }

    public async Task<FileInfo?> FindArtifactByIdAsync(string artifactId, CancellationToken ct = default)
    {
        foreach (string dir in _searchDirectories.Where(Directory.Exists))
        {
            foreach (string path in Directory.EnumerateFiles(dir, "JARVIS-Android-*-signed.apk"))
            {
                var fi = new FileInfo(path);
                if (!TryParseApkVersion(fi.Name, out int vc, out _)) continue;
                string sha = await CryptoEngine.ComputeFileSha256HexAsync(fi.FullName, ct);
                string id = BuildArtifactId(vc, sha);
                if (string.Equals(id, artifactId, StringComparison.OrdinalIgnoreCase))
                    return fi;
            }
        }
        return null;
    }

    public async Task<OtaReleaseManifest?> GetSignedLatestManifestAsync(
        byte[] laptopSigningPrivatePkcs8,
        CancellationToken ct = default)
    {
        var apk = FindHighestVersionApk();
        if (apk is null || !TryParseApkVersion(apk.Name, out int versionCode, out string versionName))
            return null;

        string sha = await CryptoEngine.ComputeFileSha256HexAsync(apk.FullName, ct);
        string artifactId = BuildArtifactId(versionCode, sha);
        string canonical = BuildCanonicalManifestString(artifactId, AndroidPackageName, versionCode, versionName, apk.Name, apk.Length, sha);
        byte[] sig = CryptoEngine.SignData(laptopSigningPrivatePkcs8, Encoding.UTF8.GetBytes(canonical));

        return new OtaReleaseManifest(
            ArtifactId: artifactId,
            PackageName: AndroidPackageName,
            VersionCode: versionCode,
            VersionName: versionName,
            FileName: apk.Name,
            SizeBytes: apk.Length,
            Sha256Hex: sha,
            UpdatedAtUtc: new DateTimeOffset(apk.LastWriteTimeUtc, TimeSpan.Zero),
            SignatureBase64: Convert.ToBase64String(sig)
        );
    }

    public static bool VerifyManifestSignature(OtaReleaseManifest manifest, byte[] laptopSigningPublicSpki)
    {
        string canonical = BuildCanonicalManifestString(
            manifest.ArtifactId,
            manifest.PackageName,
            manifest.VersionCode,
            manifest.VersionName,
            manifest.FileName,
            manifest.SizeBytes,
            manifest.Sha256Hex);
        byte[] sig = Convert.FromBase64String(manifest.SignatureBase64);
        return CryptoEngine.VerifySignature(laptopSigningPublicSpki, Encoding.UTF8.GetBytes(canonical), sig);
    }

    public static string BuildArtifactId(int versionCode, string sha256Hex) =>
        $"jarvis-{versionCode}-{sha256Hex[..12]}";

    public static string BuildCanonicalManifestString(
        string artifactId,
        string packageName,
        int versionCode,
        string versionName,
        string fileName,
        long sizeBytes,
        string sha256Hex) =>
        $"JARVIS-OTA-V1|{artifactId}|{packageName}|{versionCode}|{versionName}|{fileName}|{sizeBytes}|{sha256Hex.ToLowerInvariant()}";
}
