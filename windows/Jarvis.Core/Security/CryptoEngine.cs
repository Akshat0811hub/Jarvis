using System.Security.Cryptography;
using System.Text;
using Jarvis.Core.Models;

namespace Jarvis.Core.Security;

/// <summary>
/// Cross-platform cryptographic engine using standard NIST P-256 ECDSA (signing),
/// P-256 ECDH (key agreement), HKDF-SHA256, and AES-256-GCM (authenticated encryption).
/// Fully interoperable between .NET 8 (Windows) and Android Keystore / JCA (Kotlin).
/// </summary>
public sealed class CryptoEngine
{
    public const int AesKeySizeBytes = 32;
    public const int GcmNonceSizeBytes = 12;
    public const int GcmTagSizeBytes = 16;

    public sealed record GeneratedKeyPair(
        byte[] SigningPrivateKeyPkcs8,
        byte[] SigningPublicKeySpki,
        byte[] KeyAgreementPrivateKeyPkcs8,
        byte[] KeyAgreementPublicKeySpki
    );

    public static GeneratedKeyPair GenerateDeviceKeyPair()
    {
        using var signingKey = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        using var ecdhKey = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);

        return new GeneratedKeyPair(
            SigningPrivateKeyPkcs8: signingKey.ExportPkcs8PrivateKey(),
            SigningPublicKeySpki: signingKey.ExportSubjectPublicKeyInfo(),
            KeyAgreementPrivateKeyPkcs8: ecdhKey.ExportPkcs8PrivateKey(),
            KeyAgreementPublicKeySpki: ecdhKey.ExportSubjectPublicKeyInfo()
        );
    }

    public static string GenerateSecureOneTimeCode(int digits = 6)
    {
        int max = (int)Math.Pow(10, digits);
        int value = RandomNumberGenerator.GetInt32(0, max);
        return value.ToString($"D{digits}");
    }

    public static string GenerateSecureToken(int numBytes = 32)
    {
        byte[] bytes = RandomNumberGenerator.GetBytes(numBytes);
        return Convert.ToBase64String(bytes);
    }

    public static byte[] DeriveSessionKey(
        byte[] localEcdhPrivatePkcs8,
        byte[] peerEcdhPublicSpki,
        string sessionSalt)
    {
        using var localEcdh = ECDiffieHellman.Create();
        localEcdh.ImportPkcs8PrivateKey(localEcdhPrivatePkcs8, out _);

        using var peerEcdh = ECDiffieHellman.Create();
        peerEcdh.ImportSubjectPublicKeyInfo(peerEcdhPublicSpki, out _);

        byte[] rawShared = localEcdh.DeriveRawSecretAgreement(peerEcdh.PublicKey);
        try
        {
            byte[] salt = SHA256.HashData(Encoding.UTF8.GetBytes(sessionSalt));
            byte[] info = Encoding.UTF8.GetBytes("JARVIS-Mesh-Session-v1");
            return HKDF.DeriveKey(HashAlgorithmName.SHA256, rawShared, AesKeySizeBytes, salt, info);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(rawShared);
        }
    }

    public static (byte[] Nonce, byte[] Ciphertext, byte[] Tag) EncryptAesGcm(
        byte[] key,
        byte[] plaintext,
        byte[]? associatedData = null)
    {
        if (key.Length != AesKeySizeBytes)
            throw new ArgumentException("AES-256 key must be 32 bytes.", nameof(key));

        byte[] nonce = RandomNumberGenerator.GetBytes(GcmNonceSizeBytes);
        byte[] ciphertext = new byte[plaintext.Length];
        byte[] tag = new byte[GcmTagSizeBytes];

        using var aes = new AesGcm(key, GcmTagSizeBytes);
        aes.Encrypt(nonce, plaintext, ciphertext, tag, associatedData);
        return (nonce, ciphertext, tag);
    }

    public static byte[] DecryptAesGcm(
        byte[] key,
        byte[] nonce,
        byte[] ciphertext,
        byte[] tag,
        byte[]? associatedData = null)
    {
        if (key.Length != AesKeySizeBytes)
            throw new ArgumentException("AES-256 key must be 32 bytes.", nameof(key));

        byte[] plaintext = new byte[ciphertext.Length];
        using var aes = new AesGcm(key, GcmTagSizeBytes);
        aes.Decrypt(nonce, ciphertext, tag, plaintext, associatedData);
        return plaintext;
    }

    public static byte[] SignData(byte[] signingPrivatePkcs8, byte[] data)
    {
        using var ecdsa = ECDsa.Create();
        ecdsa.ImportPkcs8PrivateKey(signingPrivatePkcs8, out _);
        // Use ASN.1 DER (RFC 3279) so signatures are 100% wire-compatible with Android JCA SHA256withECDSA
        return ecdsa.SignData(data, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
    }

    public static bool VerifySignature(byte[] signingPublicSpki, byte[] data, byte[] signature)
    {
        try
        {
            using var ecdsa = ECDsa.Create();
            ecdsa.ImportSubjectPublicKeyInfo(signingPublicSpki, out _);
            return ecdsa.VerifyData(data, signature, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
        }
        catch
        {
            return false;
        }
    }

    public static EncryptedEnvelope SealEnvelope(
        string senderDeviceId,
        string targetDeviceId,
        string sessionId,
        string messageType,
        string plaintextJson,
        byte[] sessionKey,
        byte[] senderSigningPrivatePkcs8)
    {
        string messageId = Guid.NewGuid().ToString("D");
        DateTimeOffset now = DateTimeOffset.UtcNow;
        byte[] aad = BuildCanonicalHeaderBytes(messageId, now, senderDeviceId, targetDeviceId, sessionId, messageType);
        byte[] plaintextBytes = Encoding.UTF8.GetBytes(plaintextJson);

        var (nonce, ciphertext, tag) = EncryptAesGcm(sessionKey, plaintextBytes, aad);

        byte[] signInput = Combine(aad, nonce, ciphertext, tag);
        byte[] signature = SignData(senderSigningPrivatePkcs8, signInput);

        return new EncryptedEnvelope(
            Version: "1.0.0",
            MessageId: messageId,
            TimestampUtc: now,
            SenderDeviceId: senderDeviceId,
            TargetDeviceId: targetDeviceId,
            SessionId: sessionId,
            MessageType: messageType,
            NonceBase64: Convert.ToBase64String(nonce),
            CiphertextBase64: Convert.ToBase64String(ciphertext),
            TagBase64: Convert.ToBase64String(tag),
            SignatureBase64: Convert.ToBase64String(signature)
        );
    }

    public static string OpenEnvelope(
        EncryptedEnvelope envelope,
        byte[] sessionKey,
        byte[] senderSigningPublicSpki,
        TimeSpan? maxClockSkew = null)
    {
        TimeSpan skew = maxClockSkew ?? TimeSpan.FromMinutes(5);
        if (Math.Abs((DateTimeOffset.UtcNow - envelope.TimestampUtc).TotalSeconds) > skew.TotalSeconds)
            throw new CryptographicException("Envelope timestamp outside acceptable replay window.");

        byte[] aad = BuildCanonicalHeaderBytes(
            envelope.MessageId,
            envelope.TimestampUtc,
            envelope.SenderDeviceId,
            envelope.TargetDeviceId,
            envelope.SessionId,
            envelope.MessageType);

        byte[] nonce = Convert.FromBase64String(envelope.NonceBase64);
        byte[] ciphertext = Convert.FromBase64String(envelope.CiphertextBase64);
        byte[] tag = Convert.FromBase64String(envelope.TagBase64);
        byte[] signature = Convert.FromBase64String(envelope.SignatureBase64);

        byte[] signInput = Combine(aad, nonce, ciphertext, tag);
        if (!VerifySignature(senderSigningPublicSpki, signInput, signature))
            throw new CryptographicException("Envelope ECDSA signature verification failed.");

        byte[] plaintextBytes = DecryptAesGcm(sessionKey, nonce, ciphertext, tag, aad);
        return Encoding.UTF8.GetString(plaintextBytes);
    }

    public static string ComputeSha256Hex(byte[] data)
    {
        byte[] hash = SHA256.HashData(data);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public static async Task<string> ComputeFileSha256HexAsync(string filePath, CancellationToken ct = default)
    {
        await using var stream = File.OpenRead(filePath);
        byte[] hash = await SHA256.HashDataAsync(stream, ct);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    private static byte[] BuildCanonicalHeaderBytes(
        string messageId,
        DateTimeOffset timestampUtc,
        string senderDeviceId,
        string targetDeviceId,
        string sessionId,
        string messageType)
    {
        string canonical = $"1.0.0|{messageId}|{timestampUtc.ToUnixTimeMilliseconds()}|{senderDeviceId}|{targetDeviceId}|{sessionId}|{messageType}";
        return Encoding.UTF8.GetBytes(canonical);
    }

    private static byte[] Combine(params byte[][] arrays)
    {
        int total = arrays.Sum(a => a.Length);
        byte[] result = new byte[total];
        int offset = 0;
        foreach (var arr in arrays)
        {
            Buffer.BlockCopy(arr, 0, result, offset, arr.Length);
            offset += arr.Length;
        }
        return result;
    }
}
