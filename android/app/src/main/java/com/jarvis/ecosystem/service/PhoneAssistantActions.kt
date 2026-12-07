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

/**
 * Official, root-free Android personal assistant actions:
 * Answer/Decline calls (TelecomManager), Call contact, Send WhatsApp/SMS message,
 * Turn-by-turn Maps navigation, Play on YouTube, Calendar events, and Timers.
 */
object PhoneAssistantActions {

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun answerIncomingCall(context: Context): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return Pair(false, "Grant 'Phone' (Answer Phone Calls) permission in Android Settings for J.A.R.V.I.S.")
        }
        return try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            tm.acceptRingingCall()
            Pair(true, "Answered incoming call.")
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

    fun lookupPhoneNumber(context: Context, nameOrNumber: String): String? {
        val cleaned = nameOrNumber.trim()
        val digitsOnly = cleaned.filter { it.isDigit() || it == '+' }
        if (digitsOnly.length >= 7) return digitsOnly

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }

        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$cleaned%"),
            null
        ) ?: return null

        cursor.use {
            if (it.moveToFirst()) {
                return it.getString(1)?.trim()
            }
        }
        return null
    }

    fun callContact(context: Context, target: String): Pair<Boolean, String> {
        val number = lookupPhoneNumber(context, target)
            ?: return Pair(false, "Could not find '$target' in contacts (grant Contacts permission or speak the phone number).")

        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(number)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            Pair(true, if (hasCallPerm) "Calling $target ($number)." else "Opened dialer for $target ($number).")
        }.getOrElse { Pair(false, "Failed to place call: ${it.message}") }
    }

    fun sendMessage(context: Context, recipient: String, message: String, preferWhatsApp: Boolean): Pair<Boolean, String> {
        val number = lookupPhoneNumber(context, recipient)
            ?: return Pair(false, "Could not find '$recipient' in contacts (grant Contacts permission or include phone number).")

        val normalizedDigits = number.filter { it.isDigit() }
        if (preferWhatsApp && normalizedDigits.length >= 10) {
            val waUrl = "https://wa.me/$normalizedDigits?text=${Uri.encode(message)}"
            val waIntent = Intent(Intent.ACTION_VIEW, Uri.parse(waUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching { context.startActivity(waIntent) }.isSuccess
            if (ok) return Pair(true, "Opened WhatsApp message to $recipient: \"$message\".")
        }

        val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(smsIntent)
            Pair(true, "Prepared SMS to $recipient ($number): \"$message\".")
        }.getOrElse { Pair(false, "Failed to open messaging app: ${it.message}") }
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
