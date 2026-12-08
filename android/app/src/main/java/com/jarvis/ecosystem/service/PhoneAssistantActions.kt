package com.jarvis.ecosystem.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat

enum class MessageAppChoice(val label: String, val packageName: String?) {
    WhatsApp("WhatsApp", "com.whatsapp"),
    WhatsAppBusiness("WhatsApp Business", "com.whatsapp.w4b"),
    SMS("SMS", null)
}

enum class DraftTone(val label: String) {
    Personal("Personal"),
    Work("Work")
}

data class NormalizedPhoneResult(
    val normalizedE164: String,
    val waDigits: String,
    val lastFour: String,
    val needsCountryCodeConfirmation: Boolean,
    val note: String
)

data class SmartContactCandidate(
    val contactId: String,
    val displayName: String,
    val phoneLabel: String,
    val rawNumber: String,
    val normalizedE164: String,
    val lastFour: String,
    val aliasTag: String? = null,
    val preferredApp: MessageAppChoice? = null
)

data class CommunicationDraft(
    val draftId: String,
    val recipientName: String,
    val recipientNumberE164: String,
    val lastFour: String,
    val app: MessageAppChoice,
    val tone: DraftTone,
    val body: String,
    val status: String, // "Draft ready", "Opened on phone", "Queued", "Expired", "Failed"
    val sourceDevice: String = "Phone",
    val expiresAtUtc: String? = null,
    val needsCountryCode: Boolean = false
)

data class CallbackReminder(
    val id: String,
    val contactName: String,
    val phoneE164: String,
    val note: String,
    val triggerKind: String, // "In 30 min", "Tonight", "Tomorrow", "Back at my laptop", "Custom"
    val dueAtEpochMs: Long?,
    val triggerOnLaptopReconnect: Boolean = false,
    val deliveredOnce: Boolean = false,
    val done: Boolean = false
)

/**
 * Pure, unit-testable phone number normalizer for Indian (+91) and international E.164 numbers.
 * Flags ambiguous country codes so JARVIS asks before opening WhatsApp.
 */
object SmartPhoneNumberNormalizer {
    fun normalize(raw: String, defaultCountryCode: String = "91"): NormalizedPhoneResult {
        val trimmed = raw.trim()
        val hasPlus = trimmed.startsWith("+")
        val hasDoubleZero = trimmed.startsWith("00")
        val digits = trimmed.filter { it.isDigit() }
        val last4 = if (digits.length >= 4) digits.takeLast(4) else digits

        if (digits.isEmpty()) {
            return NormalizedPhoneResult("", "", "", true, "No phone digits provided.")
        }

        // Explicit international format (+1..., +44..., +91...)
        if (hasPlus) {
            return if (digits.length in 10..15) {
                NormalizedPhoneResult("+$digits", digits, last4, false, "International E.164 format")
            } else {
                NormalizedPhoneResult("+$digits", digits, last4, true, "Verify international country code & length")
            }
        }

        // 00-prefixed international format -> ask to confirm country code
        if (hasDoubleZero && digits.length >= 11) {
            val stripped = digits.drop(2)
            return NormalizedPhoneResult("+$stripped", stripped, last4, true, "00-prefix detected; confirm country code +${stripped.take(2)}")
        }

        // Standard Indian 10-digit mobile number (starts with 6-9)
        if (digits.length == 10 && digits.first() in listOf('6', '7', '8', '9')) {
            val full = "$defaultCountryCode$digits"
            return NormalizedPhoneResult("+$full", full, last4, false, "Normalized Indian mobile (+$defaultCountryCode)")
        }

        // Indian 11-digit with leading 0 (09876543210)
        if (digits.length == 11 && digits.startsWith("0") && digits[1] in listOf('6', '7', '8', '9')) {
            val full = "$defaultCountryCode${digits.drop(1)}"
            return NormalizedPhoneResult("+$full", full, last4, false, "Stripped leading 0 (+$defaultCountryCode)")
        }

        // Indian 12-digit with 91 prefix (919876543210)
        if (digits.length == 12 && digits.startsWith("91") && digits[2] in listOf('6', '7', '8', '9')) {
            return NormalizedPhoneResult("+$digits", digits, last4, false, "Indian E.164 (+91)")
        }

        // Ambiguous length or non-Indian local number without '+'
        return NormalizedPhoneResult(
            normalizedE164 = "+$digits",
            waDigits = digits,
            lastFour = last4,
            needsCountryCodeConfirmation = true,
            note = "Country code ambiguous — please confirm prefix before sending via WhatsApp."
        )
    }

    fun applyTone(body: String, tone: DraftTone): String {
        val clean = body.trim()
        if (clean.isBlank()) return clean
        return when (tone) {
            DraftTone.Personal -> clean
            DraftTone.Work -> {
                val base = clean.replaceFirstChar { it.uppercase() }
                if (base.startsWith("Hi", ignoreCase = true) || base.startsWith("Hello", ignoreCase = true)) base
                else "Hi, $base"
            }
        }
    }
}

/**
 * Official, root-free Android personal communication & assistant actions.
 * Uses system Phone app (ACTION_DIAL) for calling and leaves final send inside WhatsApp/SMS.
 */
object PhoneAssistantActions {

    fun availableMessagingApps(context: Context): List<MessageAppChoice> {
        val pm = context.packageManager
        val list = mutableListOf<MessageAppChoice>()
        if (pm.getLaunchIntentForPackage("com.whatsapp") != null) list.add(MessageAppChoice.WhatsApp)
        if (pm.getLaunchIntentForPackage("com.whatsapp.w4b") != null) list.add(MessageAppChoice.WhatsAppBusiness)
        list.add(MessageAppChoice.SMS)
        return list
    }

    /**
     * Resolves ALL matching contact candidates (never silently picking only the first match).
     * Supports saved Hinglish aliases ("Mummy", "office wale Rahul") + Android ContactsContract.
     */
    fun resolveContactCandidates(
        context: Context,
        query: String,
        savedAliases: Map<String, SmartContactCandidate> = emptyMap()
    ): List<SmartContactCandidate> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val lower = q.lowercase()
        val results = LinkedHashMap<String, SmartContactCandidate>()

        // 1. Direct phone number input
        val digitsOnly = q.filter { it.isDigit() || it == '+' }
        if (digitsOnly.filter { it.isDigit() }.length >= 7) {
            val norm = SmartPhoneNumberNormalizer.normalize(digitsOnly)
            results[norm.normalizedE164] = SmartContactCandidate(
                contactId = "direct-${norm.lastFour}",
                displayName = q,
                phoneLabel = "Direct",
                rawNumber = q,
                normalizedE164 = norm.normalizedE164,
                lastFour = norm.lastFour
            )
            return results.values.toList()
        }

        // 2. Saved aliases ("Mummy", "office wale Rahul", etc.)
        for ((aliasKey, candidate) in savedAliases) {
            if (aliasKey.lowercase().contains(lower) || lower.contains(aliasKey.lowercase()) ||
                candidate.displayName.lowercase().contains(lower)
            ) {
                results[candidate.normalizedE164] = candidate.copy(aliasTag = aliasKey)
            }
        }

        // 3. Android ContactsContract lookup (all matching contacts + all their numbers)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            val tokens = lower.split(Regex("\\s+")).filter {
                it.length >= 2 && it !in setOf("wale", "wali", "vala", "vali", "ko", "se", "office", "home", "ghar")
            }
            val searchTerms = if (tokens.isEmpty()) listOf(lower) else (listOf(lower) + tokens).distinct()

            for (term in searchTerms) {
                val cursor = runCatching {
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(
                            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER,
                            ContactsContract.CommonDataKinds.Phone.TYPE,
                            ContactsContract.CommonDataKinds.Phone.LABEL
                        ),
                        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                        arrayOf("%$term%"),
                        null
                    )
                }.getOrNull() ?: continue

                cursor.use {
                    while (it.moveToNext()) {
                        val cid = it.getString(0) ?: ""
                        val name = it.getString(1)?.trim() ?: continue
                        val rawNum = it.getString(2)?.trim() ?: continue
                        val type = it.getInt(3)
                        val customLabel = it.getString(4)
                        val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                            context.resources, type, customLabel
                        )?.toString() ?: "Mobile"
                        val norm = SmartPhoneNumberNormalizer.normalize(rawNum)
                        if (norm.normalizedE164.isNotBlank() && !results.containsKey(norm.normalizedE164)) {
                            results[norm.normalizedE164] = SmartContactCandidate(
                                contactId = cid,
                                displayName = name,
                                phoneLabel = label,
                                rawNumber = rawNum,
                                normalizedE164 = norm.normalizedE164,
                                lastFour = norm.lastFour
                            )
                        }
                    }
                }
            }
        }

        return results.values.toList()
    }

    /**
     * Opens an editable draft in WhatsApp, WhatsApp Business, or SMS.
     * Leaves the final Send tap strictly inside the messaging app.
     */
    fun openMessageDraft(context: Context, draft: CommunicationDraft): Pair<String, String> {
        val norm = SmartPhoneNumberNormalizer.normalize(draft.recipientNumberE164)
        val text = SmartPhoneNumberNormalizer.applyTone(draft.body, draft.tone)

        if (draft.app == MessageAppChoice.WhatsApp || draft.app == MessageAppChoice.WhatsAppBusiness) {
            val pkg = draft.app.packageName!!
            val installed = context.packageManager.getLaunchIntentForPackage(pkg) != null
            if (!installed) {
                val alts = availableMessagingApps(context).joinToString(", ") { it.label }
                return Pair("Failed", "${draft.app.label} is not installed. Available choices: $alts.")
            }
            if (norm.waDigits.length < 10) {
                return Pair("Failed", "Phone number '${draft.recipientNumberE164}' needs a valid country code for ${draft.app.label}.")
            }
            val url = "https://wa.me/${norm.waDigits}?text=${Uri.encode(text)}"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                context.startActivity(intent)
                Pair("Opened on phone", "Opened ${draft.app.label} draft for ${draft.recipientName} (••••${norm.lastFour}). Tap Send in app.")
            }.getOrElse {
                Pair("Failed", "Could not open ${draft.app.label}: ${it.message}")
            }
        }

        val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(norm.normalizedE164)}")).apply {
            putExtra("sms_body", text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(smsIntent)
            Pair("Opened on phone", "Opened SMS draft for ${draft.recipientName} (••••${norm.lastFour}). Tap Send in app.")
        }.getOrElse {
            Pair("Failed", "Could not open SMS app: ${it.message}")
        }
    }

    /**
     * Primary calling flow via the official system Phone app (ACTION_DIAL) so SIM selection
     * and final call placement stay inside Android's supported dialer.
     */
    fun openSystemDialer(context: Context, displayName: String, numberE164: String): Pair<Boolean, String> {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(numberE164)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            Pair(true, "Opened system Phone dialer for $displayName ($numberE164).")
        }.getOrElse { Pair(false, "Could not open Phone app: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun answerIncomingCall(context: Context): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return Pair(false, "Grant 'Phone' (Answer Phone Calls) permission in Android Settings for J.A.R.V.I.S.")
        }
        return try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            tm.acceptRingingCall()
            Pair(true, "Answered incoming call (experimental on OEM dialers).")
        } catch (e: Exception) {
            Pair(false, "Could not answer call: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun declineCall(context: Context): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return Pair(false, "Grant 'Phone' (Answer Phone Calls) permission in Android Settings for J.A.R.V.I.S.")
        }
        return try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val ended = tm.endCall()
            if (ended) Pair(true, "Declined / ended call.")
            else Pair(false, "No active or ringing call to decline.")
        } catch (e: Exception) {
            Pair(false, "Could not decline call: ${e.message}")
        }
    }

    fun lookupPhoneNumber(context: Context, nameOrNumber: String): String? =
        resolveContactCandidates(context, nameOrNumber).firstOrNull()?.normalizedE164

    fun callContact(context: Context, target: String): Pair<Boolean, String> {
        val matches = resolveContactCandidates(context, target)
        if (matches.isEmpty()) {
            return Pair(false, "Could not find '$target' in contacts (grant Contacts permission or speak the phone number).")
        }
        if (matches.size > 1) {
            val summary = matches.take(3).joinToString(", ") { "${it.displayName} (${it.phoneLabel} ••••${it.lastFour})" }
            return Pair(false, "Multiple matches for '$target': $summary. Choose the contact in J.A.R.V.I.S. People.")
        }
        val match = matches.first()
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (hasCallPerm) {
            val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(match.normalizedE164)}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(callIntent)
                Pair(true, "Calling ${match.displayName} (••••${match.lastFour}).")
            }.getOrElse { openSystemDialer(context, match.displayName, match.normalizedE164) }
        }
        return openSystemDialer(context, match.displayName, match.normalizedE164)
    }

    fun sendMessage(context: Context, recipient: String, message: String, preferWhatsApp: Boolean): Pair<Boolean, String> {
        val matches = resolveContactCandidates(context, recipient)
        if (matches.isEmpty()) {
            return Pair(false, "Could not find '$recipient' in contacts (grant Contacts permission or include phone number).")
        }
        if (matches.size > 1) {
            val summary = matches.take(3).joinToString(", ") { "${it.displayName} (${it.phoneLabel} ••••${it.lastFour})" }
            return Pair(false, "Multiple matches for '$recipient': $summary. Choose the contact in J.A.R.V.I.S. People.")
        }
        val match = matches.first()
        val draft = CommunicationDraft(
            draftId = "draft-${System.currentTimeMillis()}",
            recipientName = match.displayName,
            recipientNumberE164 = match.normalizedE164,
            lastFour = match.lastFour,
            app = if (preferWhatsApp) MessageAppChoice.WhatsApp else MessageAppChoice.SMS,
            tone = DraftTone.Personal,
            body = message,
            status = "Draft ready"
        )
        val (status, msg) = openMessageDraft(context, draft)
        return Pair(status == "Opened on phone", msg)
    }

    fun navigateTo(context: Context, destination: String): Pair<Boolean, String> {
        val navUri = Uri.parse("google.navigation:q=${Uri.encode(destination)}")
        val navIntent = Intent(Intent.ACTION_VIEW, navUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(navIntent) }.isSuccess) {
            return Pair(true, "Started navigation route to '$destination' from your location.")
        }
        val geoUri = Uri.parse("geo:0,0?q=${Uri.encode(destination)}")
        val geoIntent = Intent(Intent.ACTION_VIEW, geoUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(geoIntent)
            Pair(true, "Opened map route for '$destination'.")
        }.getOrElse { Pair(false, "No maps app available to open route.") }
    }

    fun playOnYouTube(context: Context, query: String): Pair<Boolean, String> {
        val url = if (query.isBlank()) "https://www.youtube.com/"
        else "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            Pair(true, if (query.isBlank()) "Opened YouTube." else "Opened YouTube to play '$query'.")
        }.getOrElse { Pair(false, "Could not open YouTube: ${it.message}") }
    }

    fun createCalendarEvent(context: Context, title: String): Pair<Boolean, String> {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title.ifBlank { "J.A.R.V.I.S. Blocked Time" })
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            Pair(true, "Opened Calendar to schedule '$title'.")
        }.getOrElse { Pair(false, "No calendar app available: ${it.message}") }
    }

    fun setTimer(context: Context, minutes: Int): Pair<Boolean, String> {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
            putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S. Timer")
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            Pair(true, "Set timer for $minutes minute(s).")
        }.getOrElse { Pair(false, "Could not set timer: ${it.message}") }
    }
}
