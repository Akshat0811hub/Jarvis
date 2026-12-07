using System.Text.Json;
using Jarvis.Core.Models;
using Jarvis.Core.Security;
using Jarvis.Core.SystemIntel;
using QRCoder;

namespace Jarvis.Core.Networking;

/// <summary>
/// Manages this Windows device's permanent cryptographic identity (protected by DPAPI)
/// and generates short-lived QR / 6-digit OTP pairing offers.
/// </summary>
public sealed class DeviceIdentityManager
{
    private const string DeviceIdKey = "local_device_id";
    private const string SignPrivKey = "local_signing_priv_pkcs8";
    private const string SignPubKey = "local_signing_pub_spki";
    private const string EcdhPrivKey = "local_ecdh_priv_pkcs8";
    private const string EcdhPubKey = "local_ecdh_pub_spki";

    private readonly DpapiSecretStore _secretStore;

    public DeviceIdentity LocalIdentity { get; }
    public byte[] SigningPrivateKeyPkcs8 { get; }
    public byte[] KeyAgreementPrivateKeyPkcs8 { get; }

    public DeviceIdentityManager(DpapiSecretStore secretStore)
    {
        _secretStore = secretStore;

        string? existingId = _secretStore.LoadStringSecret(DeviceIdKey);
        byte[]? signPriv = _secretStore.LoadSecret(SignPrivKey);
        byte[]? signPub = _secretStore.LoadSecret(SignPubKey);
        byte[]? ecdhPriv = _secretStore.LoadSecret(EcdhPrivKey);
        byte[]? ecdhPub = _secretStore.LoadSecret(EcdhPubKey);

        if (existingId is null || signPriv is null || signPub is null || ecdhPriv is null || ecdhPub is null)
        {
            existingId = $"win-{Guid.NewGuid():N}"[..20];
            var pair = CryptoEngine.GenerateDeviceKeyPair();
            signPriv = pair.SigningPrivateKeyPkcs8;
            signPub = pair.SigningPublicKeySpki;
            ecdhPriv = pair.KeyAgreementPrivateKeyPkcs8;
            ecdhPub = pair.KeyAgreementPublicKeySpki;

            _secretStore.SaveStringSecret(DeviceIdKey, existingId);
            _secretStore.SaveSecret(SignPrivKey, signPriv);
            _secretStore.SaveSecret(SignPubKey, signPub);
            _secretStore.SaveSecret(EcdhPrivKey, ecdhPriv);
            _secretStore.SaveSecret(EcdhPubKey, ecdhPub);
        }

        SigningPrivateKeyPkcs8 = signPriv;
        KeyAgreementPrivateKeyPkcs8 = ecdhPriv;
        LocalIdentity = new DeviceIdentity(
            DeviceId: existingId,
            DeviceName: Environment.MachineName,
            Platform: "Windows",
            SigningPublicKeyBase64: Convert.ToBase64String(signPub),
            KeyAgreementPublicKeyBase64: Convert.ToBase64String(ecdhPub),
            CreatedAtUtc: DateTimeOffset.UtcNow
        );
    }

    public PairingOffer CreatePairingOffer(int port = 8443)
    {
        var (lanIp, vpnIp, _) = HardwareDetector.DetectNetworkEndpoints();
        return new PairingOffer(
            DeviceId: LocalIdentity.DeviceId,
            DeviceName: LocalIdentity.DeviceName,
            Platform: LocalIdentity.Platform,
            SigningPublicKeyBase64: LocalIdentity.SigningPublicKeyBase64,
            KeyAgreementPublicKeyBase64: LocalIdentity.KeyAgreementPublicKeyBase64,
            OneTimeCode: CryptoEngine.GenerateSecureOneTimeCode(6),
            LanEndpoint: lanIp,
            VpnEndpoint: vpnIp,
            Port: port,
            ExpiresAtUtc: DateTimeOffset.UtcNow.AddMinutes(3)
        );
    }

    public static byte[] RenderPairingQrPng(PairingOffer offer)
    {
        string json = JsonSerializer.Serialize(offer);
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(json, QRCodeGenerator.ECCLevel.M);
        using var png = new PngByteQRCode(data);
        return png.GetGraphic(8);
    }
}
