package com.jarvis.ecosystem

import com.jarvis.ecosystem.ai.HinglishCommandRouter
import com.jarvis.ecosystem.model.PermissionCategory
import com.jarvis.ecosystem.model.TargetDevice
import com.jarvis.ecosystem.security.JarvisCryptoEngine
import org.junit.Assert.*
import org.junit.Test

class JarvisAndroidTests {

    @Test
    fun cryptoEngine_ecdhAndSignedEnvelope_roundTripsAndRejectsTampering() {
        val phone = JarvisCryptoEngine.generateDeviceKeyPair()
        val laptop = JarvisCryptoEngine.generateDeviceKeyPair()

        val k1 = JarvisCryptoEngine.deriveSessionKey(phone.ecdhPrivatePkcs8, laptop.ecdhPublicSpki, "salt-xyz")
        val k2 = JarvisCryptoEngine.deriveSessionKey(laptop.ecdhPrivatePkcs8, phone.ecdhPublicSpki, "salt-xyz")
        assertArrayEquals(k1, k2)

        val payload = """{"action":"system.battery"}"""
        val env = JarvisCryptoEngine.sealEnvelope(
            senderDeviceId = "oneplus-13",
            targetDeviceId = "win-laptop",
            sessionId = "sess-1",
            messageType = "CommandRequest",
            plaintextJson = payload,
            sessionKey = k1,
            senderSigningPrivatePkcs8 = phone.signingPrivatePkcs8
        )

        val opened = JarvisCryptoEngine.openEnvelope(env, k2, phone.signingPublicSpki)
        assertEquals(payload, opened)

        val tampered = env.copy(ciphertextBase64 = "dGFtcGVyZWQ=")
        var failed = false
        try {
            JarvisCryptoEngine.openEnvelope(tampered, k2, phone.signingPublicSpki)
        } catch (_: SecurityException) {
            failed = true
        }
        assertTrue("Tampered envelope must fail signature verification", failed)
    }

    @Test
    fun hinglishCommandRouter_routesVoiceCommandsAccurately() {
        val r1 = HinglishCommandRouter.route("Jarvis, mere laptop par Chrome kholo.")
        assertEquals(TargetDevice.Windows, r1.target)
        assertEquals("app.open", r1.action)
        assertEquals("chrome", r1.parameters["app"])
        assertEquals("Hinglish", r1.detectedLanguage)

        val r2 = HinglishCommandRouter.route("Jarvis, laptop lock kar do.")
        assertEquals("device.lock", r2.action)

        val r3 = HinglishCommandRouter.route("Jarvis, mera laptop kahan hai?")
        assertEquals(TargetDevice.Windows, r3.target)
        assertEquals("location.get", r3.action)

        val r4 = HinglishCommandRouter.route("Jarvis, lockdown.")
        assertTrue(r4.isEmergencyLockdown)
        assertEquals("security.lockdown", r4.action)

        val r5 = HinglishCommandRouter.route("Jarvis, laptop shutdown kar do.")
        assertEquals("power.shutdown", r5.action)
        assertEquals(PermissionCategory.CategoryD_SensitiveActions, r5.category)
    }
}
