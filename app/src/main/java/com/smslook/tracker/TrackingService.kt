package com.smslook.tracker

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.PowerManager
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.UUID

class TrackingService : LifecycleService() {
    private val prefs by lazy { Prefs(this) }
    private val api = GpsApi()
    private val pending by lazy { PendingPoints(this) }
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var loop: Job? = null
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL, "Rastreo", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val route = prefs.route
        if (route == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop?.isActive == true) {
            if (intent?.action == SYNC_NOW) syncRequests.trySend(Unit)
            return START_STICKY
        }

        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(route, prefs.event),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            )
        } catch (_: SecurityException) {
            prefs.event = "Abrí SMSLook y habilitá el permiso de ubicación para continuar."
            stopSelf()
            return START_NOT_STICKY
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SMSLook::Tracking")
            .apply { acquire() }

        loop = lifecycleScope.launch {
            while (isActive && prefs.route != null) {
                val startedAt = android.os.SystemClock.elapsedRealtime()
                try {
                    cycle()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: ApiFailure) {
                    handleApiFailure(error)
                } catch (error: Exception) {
                    show(error.localizedMessage ?: "No se pudo registrar la ubicación.")
                }
                if (prefs.route != null) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    withTimeoutOrNull((prefs.settings.minutes * 60_000L - elapsed).coerceAtLeast(1_000L)) {
                        syncRequests.receive()
                    }
                }
            }
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        loop?.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private suspend fun cycle() {
        var route = prefs.route ?: return
        val session = prefs.session?.takeIf { it.role == MobileRole.CHOFER && it.userId == route.driverId }
        if (GpsApi.online(this) && session != null) {
            try {
                if (prefs.smsKey(route.driverId) == null) {
                    api.smsSigningKey(session)?.let { prefs.saveSmsKey(route.driverId, it) }
                }
                val settings = api.settings(session)
                if (settings != prefs.settings) prefs.settings = settings
            } catch (error: ApiFailure) {
                if (error.status == 401 || error.status == 403) throw error
                show(error.message)
            } catch (_: IOException) {
                show("Usando la última configuración de envío disponible.")
            }
        }

        val needsFirstPoint = route.firstPoint == null && !route.confirmed
        val point = if (needsFirstPoint) {
            val firstPoint = locate(route) ?: return
            route = route.copy(firstPoint = firstPoint.toString())
            prefs.route = route
            null
        } else {
            locate(route)?.also { position -> withContext(Dispatchers.IO) { pending.add(route.id, position) } }
        }

        if (!GpsApi.online(this)) {
            reportBySms(route, point)
            return
        }
        if (session == null) {
            show("Volvé a iniciar sesión para sincronizar la ruta.")
            return
        }

        try {
            if (!route.confirmed) {
                api.activate(session, route.activation(JSONObject(checkNotNull(route.firstPoint))))
                route = route.copy(firstPoint = null, confirmed = true)
                prefs.route = route
                show("Ruta activada. Primer punto registrado por internet.")
            }
            while (true) {
                val queued = withContext(Dispatchers.IO) { pending.first(route.id) } ?: break
                api.report(session, queued)
                withContext(Dispatchers.IO) { pending.remove(route.id, queued) }
                show("Ubicación registrada por internet.")
            }
        } catch (error: IOException) {
            if (error is ApiFailure || GpsApi.online(this)) throw error
            reportBySms(route, point)
        }
    }

    private suspend fun reportBySms(route: TrackingRoute, point: JSONObject?) {
        if (!route.confirmed && !route.activationSmsSent) {
            sendSms(route.driverId, route.activation(JSONObject(checkNotNull(route.firstPoint))))
            prefs.route = route.copy(activationSmsSent = true)
            show("Activación y primer punto enviados por SMS. Pendiente de confirmar con api-gps.")
        }
        if (point != null) {
            sendSms(route.driverId, point)
            show("Ubicación enviada por SMS.")
        }
    }

    private suspend fun handleApiFailure(error: ApiFailure) {
        val route = prefs.route ?: return
        when {
            error.status == 401 || error.status == 403 -> {
                prefs.invalidateSession()
                show("Volvé a iniciar sesión para seguir enviando por internet.")
            }
            error.status == 409 && (!route.confirmed || error.type == "urn:smslook:route-not-active") -> {
                withContext(Dispatchers.IO) { pending.clear(route.id) }
                prefs.event = error.message
                prefs.route = null
            }
            else -> show(error.message)
        }
    }

    private suspend fun locate(route: TrackingRoute): JSONObject? {
        val location = currentLocation()
        if (location == null) {
            show("Esperando una posición del GPS.")
            return null
        }
        return JSONObject()
            .put("userId", route.driverId)
            .put("routeId", route.id)
            .put("coordinate", String.format(Locale.US, "%.6f,%.6f", location.latitude, location.longitude))
            .put("createdAt", Instant.ofEpochMilli(location.time).toString())
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun currentLocation(): Location? {
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(0)
            .setDurationMillis(30_000)
            .build()
        val cancellation = CancellationTokenSource()
        return try {
            withTimeoutOrNull(35_000) { fused.getCurrentLocation(request, cancellation.token).await() }
        } catch (_: SecurityException) {
            null
        } finally {
            cancellation.cancel()
        }
    }

    private suspend fun sendSms(driverId: String, payload: JSONObject) {
        val number = prefs.settings.phone ?: throw IOException("Falta configurar el número de destino de los SMS.")
        val key = prefs.smsKey(driverId) ?: throw IOException("Conectate a internet para habilitar el envío de SMS de rastreo.")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Habilitá el permiso de SMS para enviar sin internet.")
        }
        val manager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        } ?: throw IOException("El dispositivo no puede enviar SMS.")
        val parts = manager.divideMessage(TrackingSms.sign(payload, key))
        val action = "$packageName.SMS_SENT.${UUID.randomUUID()}"
        val result = CompletableDeferred<Int>()
        var received = 0
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (resultCode != Activity.RESULT_OK || ++received == parts.size) result.complete(resultCode)
            }
        }
        ContextCompat.registerReceiver(this, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val sent = PendingIntent.getBroadcast(
            this, 0, Intent(action).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE
        )
        try {
            manager.sendMultipartTextMessage(
                number, null, parts, ArrayList(List(parts.size) { sent }), null
            )
            when (withTimeoutOrNull(30_000) { result.await() }) {
                Activity.RESULT_OK -> Unit
                SmsManager.RESULT_ERROR_NO_SERVICE -> throw IOException("SMS pendiente. Sin servicio celular.")
                SmsManager.RESULT_ERROR_RADIO_OFF -> throw IOException("SMS pendiente. La radio celular está apagada.")
                else -> throw IOException("No se pudo confirmar el envío por SMS.")
            }
        } finally {
            sent.cancel()
            unregisterReceiver(receiver)
        }
    }

    private fun show(message: String) {
        prefs.event = message
        prefs.route?.let {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(it, message))
        }
    }

    private fun notification(route: TrackingRoute, text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tracker)
            .setContentTitle("SMSLook · ${route.plate}")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "tracking"
        private const val NOTIFICATION_ID = 1
        private const val SYNC_NOW = "com.smslook.tracker.SYNC_NOW"

        fun start(context: Context, syncNow: Boolean = false) {
            val intent = Intent(context, TrackingService::class.java)
            if (syncNow) intent.action = SYNC_NOW
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
