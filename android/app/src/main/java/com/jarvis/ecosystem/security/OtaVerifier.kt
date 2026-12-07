package com.jarvis.ecosystem.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.util.Base64

data class OtaReleaseManifest(
    val artifactId: String,
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256Hex: String,
    val signatureBase64: String
)

/**
 * Cryptographic & Android PackageManager verification for private OTA updates.
 */
object OtaVerifier {

    fun buildCanonicalManifest(m: OtaReleaseManifest): String =
        "JARVIS-OTA-V1|${m.artifactId}|${m.packageName}|${m.versionCode}|${m.versionName}|${m.fileName}|${m.sizeBytes}|${m.sha256Hex.lowercase()}"

    fun verifyManifestSignature(manifest: OtaReleaseManifest, laptopSigningPublicKeyBase64: String): Boolean {
        return try {
            val pub = Base64.getDecoder().decode(laptopSigningPublicKeyBase64)
            val sig = Base64.getDecoder().decode(manifest.signatureBase64)
            val canonical = buildCanonicalManifest(manifest).toByteArray(Charsets.UTF_8)
            JarvisCryptoEngine.verifySignature(pub, canonical, sig)
        } catch (_: Exception) {
            false
        }
    }

    fun isUpdateNewer(manifestVersionCode: Int, installedVersionCode: Long): Boolean =
        manifestVersionCode.toLong() > installedVersionCode

    fun getInstalledVersion(context: Context): Pair<Long, String> {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        return Pair(info.longVersionCode, info.versionName ?: "1.0.0")
    }

    /**
     * Verifies the downloaded APK file's package identity, version code, and signing certificate
     * against the currently installed J.A.R.V.I.S. app before invoking the Android installer.
     */
    fun verifyDownloadedApk(context: Context, apkFile: File, manifest: OtaReleaseManifest): Result<Unit> {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } ?: return Result.failure(SecurityException("Downloaded file is not a valid Android APK."))

        if (archiveInfo.packageName != context.packageName || manifest.packageName != context.packageName) {
            return Result.failure(SecurityException("APK package identity mismatch (${archiveInfo.packageName})."))
        }

        val (installedVersionCode, _) = getInstalledVersion(context)
        if (archiveInfo.longVersionCode != manifest.versionCode.toLong()) {
            return Result.failure(SecurityException("APK version (${archiveInfo.longVersionCode}) does not match signed manifest (${manifest.versionCode})."))
        }
        if (archiveInfo.longVersionCode <= installedVersionCode) {
            return Result.failure(IllegalStateException("APK version (${archiveInfo.longVersionCode}) is not newer than installed ($installedVersionCode)."))
        }

        val installedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, flags)
        }

        val installedCerts = installedInfo.signingInfo?.apkContentsSigners?.map { JarvisCryptoEngine.sha256Hex(it.toByteArray()) }?.toSet() ?: emptySet()
        val archiveCerts = archiveInfo.signingInfo?.apkContentsSigners?.map { JarvisCryptoEngine.sha256Hex(it.toByteArray()) }?.toSet() ?: emptySet()
        if (installedCerts.isEmpty() || archiveCerts.isEmpty() || installedCerts.intersect(archiveCerts).isEmpty()) {
            return Result.failure(SecurityException("APK signing certificate does not match the installed J.A.R.V.I.S. app."))
        }

        return Result.success(Unit)
    }
}
