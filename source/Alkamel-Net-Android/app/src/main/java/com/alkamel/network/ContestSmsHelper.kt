package com.alkamel.network

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import java.util.concurrent.atomic.AtomicInteger

object ContestSmsHelper {

    const val CONTEST_PHONE = "712180074"
    const val ACTION_CONTEST_SMS_SENT = "com.alkamel.network.ACTION_CONTEST_SMS_SENT"
    const val EXTRA_SMS_BODY = "extra_sms_body"
    const val EXTRA_SMS_DIGITS = "extra_sms_digits"

    const val SALAFNI_PHONE = "712180074"
    const val SALAFNI_MESSAGE = "سلفني"
    const val ACTION_SALAFNI_SMS_SENT = "com.alkamel.network.ACTION_SALAFNI_SMS_SENT"

    private val requestCodeSeq = AtomicInteger(9100)

    fun normalizeDigits(raw: String): String {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '0'..'9' -> out.append(ch)
                in '\u0660'..'\u0669' -> out.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> out.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
            }
        }
        return out.toString()
    }

    fun buildSmsBody(digits: String): String = "ج$digits"

    private fun defaultSmsManager(context: Context): SmsManager? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
    }

    fun sendDirectSms(context: Context, digits: String): Result<String> {
        val cleanDigits = normalizeDigits(digits)
        if (cleanDigits.isEmpty()) {
            return Result.failure(IllegalArgumentException("يرجى إدخال الإجابة بالأرقام فقط"))
        }
        val body = buildSmsBody(cleanDigits)
        return try {
            val smsManager = defaultSmsManager(context)
                ?: return Result.failure(IllegalStateException("خدمة الرسائل النصية غير متوفرة على هذا الجهاز"))

            val sentIntent = Intent(ACTION_CONTEST_SMS_SENT).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_SMS_BODY, body)
                putExtra(EXTRA_SMS_DIGITS, cleanDigits)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCodeSeq.incrementAndGet(),
                sentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            smsManager.sendTextMessage(CONTEST_PHONE, null, body, pendingIntent, null)
            Result.success(body)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun sendSalafniSms(context: Context): Result<String> {
        val body = SALAFNI_MESSAGE
        return try {
            val smsManager = defaultSmsManager(context)
                ?: return Result.failure(IllegalStateException("خدمة الرسائل النصية غير متوفرة على هذا الجهاز"))

            val sentIntent = Intent(ACTION_SALAFNI_SMS_SENT).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_SMS_BODY, body)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCodeSeq.incrementAndGet(),
                sentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            smsManager.sendTextMessage(SALAFNI_PHONE, null, body, pendingIntent, null)
            Result.success(body)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSmsAppFallback(activity: Activity, digits: String): Boolean {
        val cleanDigits = normalizeDigits(digits)
        if (cleanDigits.isEmpty()) return false
        return openSmsComposer(activity, CONTEST_PHONE, buildSmsBody(cleanDigits))
    }

    fun openSalafniSmsAppFallback(activity: Activity): Boolean {
        return openSmsComposer(activity, SALAFNI_PHONE, SALAFNI_MESSAGE)
    }

    private fun openSmsComposer(activity: Activity, phone: String, body: String): Boolean {
        val sendToIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phone")).apply {
            putExtra("sms_body", body)
        }
        return try {
            activity.startActivity(sendToIntent)
            true
        } catch (_: ActivityNotFoundException) {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse("sms:$phone")).apply {
                putExtra("sms_body", body)
            }
            try {
                activity.startActivity(viewIntent)
                true
            } catch (_: Exception) {
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
