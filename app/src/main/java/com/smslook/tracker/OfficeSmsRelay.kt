package com.smslook.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executor

private const val OWNER = "officeUser"
private const val MESSAGE = "trackingSms"

class OfficeSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        val message = parts.filterNotNull().joinToString(separator = "") { it.messageBody.orEmpty() }.trim()
        if (!TrackingSms.matches(message)) return
        val office = Prefs(context).session?.takeIf { it.role == MobileRole.OFICINA } ?: return

        val hash = MessageDigest.getInstance("SHA-256").digest(message.toByteArray(Charsets.UTF_8))
        val key = hash.joinToString("") { "%02x".format(it) }
        val work = OneTimeWorkRequestBuilder<OfficeSmsWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(OWNER to office.userId, MESSAGE to message))
            .build()
        val pending = goAsync()
        try {
            val result = WorkManager.getInstance(context)
                .enqueueUniqueWork("sms:${office.userId}:$key", ExistingWorkPolicy.KEEP, work).result
            result.addListener({
                try {
                    result.get()
                } catch (error: Exception) {
                    Log.e("OfficeSmsReceiver", "No se pudo guardar el trabajo de reenvío.", error)
                } finally {
                    pending.finish()
                }
            }, Executor { it.run() })
        } catch (error: RuntimeException) {
            pending.finish()
            Log.e("OfficeSmsReceiver", "No se pudo programar el reenvío.", error)
        }
    }
}

class OfficeSmsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val owner = inputData.getString(OWNER) ?: return Result.failure()
        val message = inputData.getString(MESSAGE) ?: return Result.failure()
        val prefs = Prefs(applicationContext)
        val session = prefs.session?.takeIf { it.role == MobileRole.OFICINA && it.userId == owner }
            ?: return Result.retry()

        return try {
            GpsApi().forwardSms(session, message)
            if (prefs.session == session) prefs.officeEvent = "Último SMS registrado en api-gps."
            Result.success()
        } catch (error: ApiFailure) {
            when {
                error.status == 401 || error.status == 403 -> {
                    if (prefs.session == session) {
                        prefs.officeEvent = "Volvé a iniciar sesión para reenviar los SMS pendientes."
                        prefs.invalidateSession()
                    }
                    Result.retry()
                }
                error.status == 408 || error.status == 429 || error.status >= 500 ||
                    error.type == "urn:smslook:sms-route-pending" -> Result.retry()
                else -> {
                    if (prefs.session == session) prefs.officeEvent = "Un SMS de rastreo fue rechazado por api-gps."
                    Result.failure()
                }
            }
        } catch (_: IOException) {
            Result.retry()
        }
    }
}
