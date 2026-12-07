package com.smslook.tracker

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject
import java.util.UUID

data class TrackingRoute(
    val id: String,
    val driverId: String,
    val vehicleId: String,
    val plate: String,
    val firstPoint: String? = null,
    val activationSmsSent: Boolean = false,
    val confirmed: Boolean = false
) {
    fun activation(point: JSONObject) = JSONObject().put("vehicleId", vehicleId).put("firstPoint", point)
}

class Prefs(context: Context) {
    val storage = context.applicationContext.getSharedPreferences("smslook_driver", Context.MODE_PRIVATE)

    val session: Session?
        get() {
            val id = storage.getString("driver", null) ?: return null
            val encrypted = storage.getString("renewal", null) ?: return null
            val credential = SessionCipher.decrypt(id, encrypted) ?: return null
            val role = if (storage.getString("role", null) == MobileRole.OFICINA.name) MobileRole.OFICINA else MobileRole.CHOFER
            return Session(id, credential, role)
        }

    fun saveLogin(session: Session, settings: MessageSettings?, smsKey: String?) {
        val encrypted = SessionCipher.encrypt(session.userId, session.renewalCredential)
        val encryptedKey = smsKey?.let { SessionCipher.encrypt("${session.userId}:sms", it) }
        storage.edit {
            putString("driver", session.userId)
            putString("role", session.role.name)
            putString("renewal", encrypted)
            putString("smsKey", encryptedKey)
            remove("token")
            if (settings != null) {
                putInt("minutes", settings.minutes)
                putString("phone", settings.phone)
            }
        }
    }

    fun invalidateSession() = storage.edit { remove("renewal"); remove("smsKey") }

    fun smsKey(userId: String): String? = storage.getString("smsKey", null)?.let {
        SessionCipher.decrypt("$userId:sms", it)
    }

    fun saveSmsKey(userId: String, key: String) = storage.edit {
        putString("smsKey", SessionCipher.encrypt("$userId:sms", key))
    }

    var officeEvent: String
        get() = storage.getString("officeEvent", "").orEmpty()
        set(value) = storage.edit { putString("officeEvent", value) }

    var settings: MessageSettings
        get() = MessageSettings(storage.getInt("minutes", 5), storage.getString("phone", null))
        set(value) = storage.edit {
            putInt("minutes", value.minutes)
            putString("phone", value.phone)
        }

    var route: TrackingRoute?
        get() = storage.getString("route", null)?.let {
            val value = JSONObject(it)
            TrackingRoute(
                value.getString("id"), value.getString("driver"), value.getString("vehicle"),
                value.getString("plate"), value.optString("firstPoint").ifEmpty { null },
                value.optBoolean("activationSmsSent"), value.optBoolean("confirmed")
            )
        }
        set(value) = storage.edit(commit = true) {
            putString("route", value?.let {
                JSONObject().put("id", it.id).put("driver", it.driverId)
                    .put("vehicle", it.vehicleId).put("plate", it.plate)
                    .put("firstPoint", it.firstPoint).put("activationSmsSent", it.activationSmsSent)
                    .put("confirmed", it.confirmed).toString()
            })
        }

    fun prepareRoute(session: Session, vehicle: Vehicle) {
        if (route != null || session.role != MobileRole.CHOFER) return
        event = "Obteniendo la ubicación para activar la ruta…"
        route = TrackingRoute(UUID.randomUUID().toString(), session.userId, vehicle.id, vehicle.plate)
    }

    var event: String
        get() = storage.getString("event", "").orEmpty()
        set(value) = storage.edit { putString("event", value) }
}
