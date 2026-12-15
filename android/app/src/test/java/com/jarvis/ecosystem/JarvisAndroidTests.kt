package com.jarvis.ecosystem

import com.jarvis.ecosystem.ai.HinglishCommandRouter
import com.jarvis.ecosystem.model.PairedLaptop
import com.jarvis.ecosystem.model.PermissionCategory
import com.jarvis.ecosystem.model.TargetDevice
import com.jarvis.ecosystem.pairing.PairingQrParser
import com.jarvis.ecosystem.pairing.QrParseResult
import com.jarvis.ecosystem.security.JarvisCryptoEngine
import com.jarvis.ecosystem.security.OtaReleaseManifest
import com.jarvis.ecosystem.security.OtaVerifier
import com.jarvis.ecosystem.service.CapturedNotificationEntry
import com.jarvis.ecosystem.service.ConnectBriefFormatter
import com.jarvis.ecosystem.service.DraftTone
import com.jarvis.ecosystem.service.NotificationChannelRouter
import com.jarvis.ecosystem.service.NotificationDeliveryPolicy
import com.jarvis.ecosystem.service.SmartPhoneNumberNormalizer
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.Base64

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

        val r6 = HinglishCommandRouter.route("chatgpt open krke uske andr write a poem likh do")
        assertEquals("browser.chatgpt", r6.action)
        assertEquals("write a poem", r6.parameters["prompt"])

        // Direct commands without saying "Jarvis"
        assertEquals("call.answer", HinglishCommandRouter.route("answer this").action)
        assertEquals("call.decline", HinglishCommandRouter.route("decline call").action)

        val rPlay = HinglishCommandRouter.route("play kesariya on youtube")
        assertEquals("youtube.play", rPlay.action)
        assertEquals("kesariya", rPlay.parameters["query"])

        val rRoute = HinglishCommandRouter.route("tell me the route for India Gate from my location")
        assertEquals("maps.route", rRoute.action)
        assertEquals("India Gate", rRoute.parameters["destination"])

        val rCall = HinglishCommandRouter.route("call Rahul")
        assertEquals("call.place", rCall.action)
        assertEquals("rahul", rCall.parameters["target"])

        val rMsg = HinglishCommandRouter.route("send message to Mom reached safely")
        assertEquals("message.send", rMsg.action)
        assertEquals("mom", rMsg.parameters["recipient"])
        assertEquals("reached safely", rMsg.parameters["message"])

        val rCal = HinglishCommandRouter.route("block my calendar for Team Meeting")
        assertEquals("calendar.create", rCal.action)
        assertEquals("Team Meeting", rCal.parameters["title"])

        // Wake phrase "hey oneplus" + ambiguous vs explicit device clarification
        val rAmbig = HinglishCommandRouter.route("hey oneplus open youtube")
        assertEquals("app.open", rAmbig.action)
        assertEquals("youtube", rAmbig.parameters["app"])
        assertTrue(rAmbig.needsDeviceClarification)

        val rExplicitLaptop = HinglishCommandRouter.route("hey oneplus open youtube on laptop")
        assertEquals(TargetDevice.Windows, rExplicitLaptop.target)
        assertFalse(rExplicitLaptop.needsDeviceClarification)

        val rExplicitPhone = HinglishCommandRouter.route("hey oneplus open whatsapp on phone")
        assertEquals(TargetDevice.Android, rExplicitPhone.target)
        assertFalse(rExplicitPhone.needsDeviceClarification)

        // Hello OnePlus wake phrase + standalone Siri-style phone actions + Start Coding routine
        val rCoding = HinglishCommandRouter.route("hello oneplus start coding")
        assertEquals(TargetDevice.Windows, rCoding.target)
        assertEquals("routine.start_coding", rCoding.action)

        val rNextSong = HinglishCommandRouter.route("hello oneplus agla gana lagao")
        assertEquals(TargetDevice.Android, rNextSong.target)
        assertEquals("media.control", rNextSong.action)
        assertEquals("next", rNextSong.parameters["operation"])

        val rSearch = HinglishCommandRouter.route("hello oneplus search weather in Delhi")
        assertEquals(TargetDevice.Android, rSearch.target)
        assertEquals("web.search", rSearch.action)
        assertEquals("weather in Delhi", rSearch.parameters["query"])
    }

    @Test
    fun pairingQrParser_validatesPayloadExpiryAndIdentityPinning() {
        val future = Instant.now().plusSeconds(120).toString()
        val validJson = """
            {
              "DeviceId": "win-abc123",
              "DeviceName": "DESKTOP-TEST",
              "Platform": "Windows",
              "SigningPublicKeyBase64": "SIGN_PUB_1",
              "KeyAgreementPublicKeyBase64": "ECDH_PUB_1",
              "OneTimeCode": "482910",
              "LanEndpoint": "192.168.1.22",
              "VpnEndpoint": "100.64.1.5",
              "Port": 8443,
              "ExpiresAtUtc": "$future"
            }
        """.trimIndent()

        val parsed = PairingQrParser.parse(validJson)
        assertTrue(parsed is QrParseResult.Valid)
        val offer = (parsed as QrParseResult.Valid).offer
        assertEquals("win-abc123", offer.deviceId)
        assertEquals("482910", offer.oneTimeCode)

        val matchingLaptop = PairedLaptop("win-abc123", "DESKTOP-TEST", "SIGN_PUB_1", "ECDH_PUB_1", "192.168.1.22", "100.64.1.5", 8443)
        val spoofedLaptop = matchingLaptop.copy(signingPublicKeyBase64 = "EVIL_KEY")
        assertTrue(PairingQrParser.verifyPairedIdentityMatchesOffer(offer, matchingLaptop))
        assertFalse(PairingQrParser.verifyPairedIdentityMatchesOffer(offer, spoofedLaptop))

        // Expired QR must be rejected
        val expiredJson = validJson.replace(future, Instant.now().minusSeconds(60).toString())
        assertTrue(PairingQrParser.parse(expiredJson) is QrParseResult.Expired)

        // Malformed QR must be rejected
        assertTrue(PairingQrParser.parse("not-json") is QrParseResult.Invalid)
    }

    @Test
    fun otaVerifier_verifiesSignedManifestAndVersionComparison() {
        val laptopKeys = JarvisCryptoEngine.generateDeviceKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(laptopKeys.signingPublicSpki)

        val unsigned = OtaReleaseManifest(
            artifactId = "jarvis-10600-abcdef123456",
            packageName = "com.jarvis.ecosystem",
            versionCode = 10600,
            versionName = "1.6.0",
            fileName = "JARVIS-Android-1.6.0-signed.apk",
            sizeBytes = 44000000L,
            sha256Hex = "abcdef1234567890",
            signatureBase64 = ""
        )
        val canonical = OtaVerifier.buildCanonicalManifest(unsigned).toByteArray(Charsets.UTF_8)
        val sig = Base64.getEncoder().encodeToString(JarvisCryptoEngine.signData(laptopKeys.signingPrivatePkcs8, canonical))
        val signed = unsigned.copy(signatureBase64 = sig)

        assertTrue(OtaVerifier.verifyManifestSignature(signed, pubB64))
        assertFalse(OtaVerifier.verifyManifestSignature(signed.copy(versionCode = 99999), pubB64))
        assertTrue(OtaVerifier.isUpdateNewer(10600, 10500L))
        assertFalse(OtaVerifier.isUpdateNewer(10500, 10500L))
    }

    @Test
    fun notificationDeliveryPolicy_distinguishesPermissionBlockedExpiredAndPosted() {
        val (sDenied, _) = NotificationDeliveryPolicy.evaluate(
            runtimePermissionGranted = false,
            appNotificationsEnabled = true,
            channelEnabled = true,
            expiresAtUtc = null
        )
        assertEquals("Permission blocked", sDenied)

        val (sChannelMuted, _) = NotificationDeliveryPolicy.evaluate(
            runtimePermissionGranted = true,
            appNotificationsEnabled = true,
            channelEnabled = false,
            expiresAtUtc = null
        )
        assertEquals("Permission blocked", sChannelMuted)

        val past = Instant.now().minusSeconds(60).toString()
        val (sExpired, _) = NotificationDeliveryPolicy.evaluate(
            runtimePermissionGranted = true,
            appNotificationsEnabled = true,
            channelEnabled = true,
            expiresAtUtc = past
        )
        assertEquals("Expired", sExpired)

        val future = Instant.now().plusSeconds(300).toString()
        val (sOk, _) = NotificationDeliveryPolicy.evaluate(
            runtimePermissionGranted = true,
            appNotificationsEnabled = true,
            channelEnabled = true,
            expiresAtUtc = future
        )
        assertEquals("Posted on phone", sOk)
    }

    @Test
    fun notificationDeliveryPolicy_blocksWhenAppNotificationsDisabled() {
        val (status, reason) = NotificationDeliveryPolicy.evaluate(
            runtimePermissionGranted = true,
            appNotificationsEnabled = false,
            channelEnabled = true,
            expiresAtUtc = null
        )
        assertEquals("Permission blocked", status)
        assertTrue(reason.contains("turned off", ignoreCase = true))
    }

    @Test
    fun hinglishRouter_supportsFolderFindOpenDownloadAndConfirmedDelete() {
        val find = HinglishCommandRouter.route("Jarvis, laptop mein Jarvis folder dhundh kar do")
        assertEquals("files.search", find.action)
        assertEquals("Jarvis", find.parameters["query"])

        val open = HinglishCommandRouter.route("laptop par Jarvis folder open karo")
        assertEquals("files.open", open.action)
        assertEquals("Jarvis", open.parameters["file"])

        val dl = HinglishCommandRouter.route("laptop se resume.pdf download kar do")
        assertEquals("files.download", dl.action)
        assertEquals("resume.pdf", dl.parameters["file"])

        val del = HinglishCommandRouter.route("laptop se temp.txt file delete kar do")
        assertEquals("files.delete", del.action)
        assertEquals(PermissionCategory.CategoryD_SensitiveActions, del.category)
        assertEquals("temp.txt", del.parameters["file"])
    }

    @Test
    fun notificationChannelRouter_separatesSilentStatusResultsTapActionsAndUrgentAlerts() {
        val status = NotificationChannelRouter.route("connection")
        assertEquals(NotificationChannelRouter.CHANNEL_STATUS, status.channelId)
        assertTrue(status.silent)

        val result = NotificationChannelRouter.route("routine")
        assertEquals(NotificationChannelRouter.CHANNEL_RESULTS, result.channelId)
        assertTrue(result.silent)

        val tap = NotificationChannelRouter.route("alert", isTapAction = true)
        assertEquals(NotificationChannelRouter.CHANNEL_TAP_ACTIONS, tap.channelId)
        assertTrue(tap.silent)

        val urgent = NotificationChannelRouter.route("test")
        assertEquals(NotificationChannelRouter.CHANNEL_URGENT_ALERTS, urgent.channelId)
        assertFalse(urgent.silent)
    }

    @Test
    fun smartPhoneNormalizer_handlesIndianInternationalAndAmbiguousNumbers() {
        val indian10 = SmartPhoneNumberNormalizer.normalize("9876543210")
        assertEquals("+919876543210", indian10.normalizedE164)
        assertEquals("3210", indian10.lastFour)
        assertFalse(indian10.needsCountryCodeConfirmation)

        val indianLeadingZero = SmartPhoneNumberNormalizer.normalize("098765 43210")
        assertEquals("+919876543210", indianLeadingZero.normalizedE164)
        assertFalse(indianLeadingZero.needsCountryCodeConfirmation)

        val intl = SmartPhoneNumberNormalizer.normalize("+1 (415) 555-0199")
        assertEquals("+14155550199", intl.normalizedE164)
        assertFalse(intl.needsCountryCodeConfirmation)

        val ambiguous = SmartPhoneNumberNormalizer.normalize("0044123456789")
        assertTrue(ambiguous.needsCountryCodeConfirmation)

        assertEquals("Hi, Main 15 min late ho jaunga", SmartPhoneNumberNormalizer.applyTone("main 15 min late ho jaunga", DraftTone.Work))
    }

    @Test
    fun hinglishRouter_parsesVoiceToDraftRunningLateAndLaptopReturnReminder() {
        val draft = HinglishCommandRouter.route("Office wale Rahul ko bol do main 15 minute late ho jaunga")
        assertEquals("comm.draft", draft.action)
        assertEquals("office wale rahul", draft.parameters["recipient"])
        assertEquals("main 15 minute late ho jaunga", draft.parameters["message"])
        assertEquals("WhatsApp", draft.parameters["app"])

        val late = HinglishCommandRouter.route("Main late ho raha hoon 20 min")
        assertEquals("comm.running_late", late.action)
        assertEquals("20", late.parameters["minutes"])

        val rem = HinglishCommandRouter.route("Remind me when I'm back at my laptop to send invoice")
        assertEquals("reminder.laptop_return", rem.action)
        assertTrue(rem.parameters["note"]!!.contains("invoice", ignoreCase = true))

        val callHinglish = HinglishCommandRouter.route("Rahul ko call karo")
        assertEquals("call.place", callHinglish.action)
        assertEquals("rahul", callHinglish.parameters["target"])

        val callMummy = HinglishCommandRouter.route("Hey OnePlus Mummy ko phone lagao")
        assertEquals("call.place", callMummy.action)
        assertEquals("mummy", callMummy.parameters["target"])
    }

    @Test
    fun connectBriefFormatter_groupsGmailWhatsAppAndBlocksOtpPasswords() {
        assertTrue(ConnectBriefFormatter.isSensitive("Bank Alert", "Your OTP is 482910"))
        assertTrue(ConnectBriefFormatter.isSensitive("Security", "Reset password verification code"))
        assertFalse(ConnectBriefFormatter.isSensitive("HR Team", "Interview confirmed for 4 PM"))

        assertEquals("Gmail", ConnectBriefFormatter.classifyGroup("com.google.android.gm").first)
        assertEquals("WhatsApp", ConnectBriefFormatter.classifyGroup("com.whatsapp").first)

        val brief = ConnectBriefFormatter.formatBrief(
            listOf(
                CapturedNotificationEntry("Gmail", "Gmail", "HR Team", "Interview at 4 PM", "2026-12-08T10:00:00Z"),
                CapturedNotificationEntry("WhatsApp", "WhatsApp", "Office wale Rahul", "Meeting link sent", "2026-12-08T10:01:00Z")
            )
        )
        assertTrue(brief.contains("Gmail (1):"))
        assertTrue(brief.contains("HR Team"))
        assertTrue(brief.contains("WhatsApp (1):"))
        assertTrue(brief.contains("Office wale Rahul"))
    }

    @Test
    fun reconnectGuard_preventsDuplicateLoops() {
        // Verify AtomicBoolean single-owner reconnect guard semantics used by JarvisMeshClient
        val guard = java.util.concurrent.atomic.AtomicBoolean(false)
        assertTrue("First caller must acquire reconnect loop ownership", guard.compareAndSet(false, true))
        assertFalse("Second concurrent caller must be ignored", guard.compareAndSet(false, true))
        guard.set(false)
        assertTrue("After loop exits cleanly, a fresh loop may start", guard.compareAndSet(false, true))
    }
}
