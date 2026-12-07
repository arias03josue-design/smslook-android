package com.smslook.tracker

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class MobileRole { CHOFER, OFICINA }
data class Session(val userId: String, val renewalCredential: String, val role: MobileRole)
data class Vehicle(val id: String, val plate: String, val make: String, val model: String) {
    override fun toString() = "$plate · $make $model"
}
data class MessageSettings(val minutes: Int, val phone: String?)
data class ApiFailure(val status: Int, val type: String, override val message: String) : IOException(message)

class GpsApi {
    suspend fun login(username: String, password: String): Session {
        val body = JSONObject().put("username", username).put("password", password)
        val response = JSONObject(request("POST", "/auth/mobile/login", body = body))
        val session = Session(response.getString("driverId"), response.getString("renewalCredential"),
            MobileRole.valueOf(response.getString("role")))
        accessLock.withLock { cachedAccess = accessFrom(session, response) }
        return session
    }

    suspend fun vehicles(session: Session): List<Vehicle> {
        val vehicles = JSONArray(authenticated(session, "GET", "/driver/vehicles"))
        return List(vehicles.length()) { index ->
            val item = vehicles.getJSONObject(index)
            Vehicle(item.getString("id"), item.getString("chapa"), item.getString("marca"), item.getString("modelo"))
        }
    }

    suspend fun settings(session: Session): MessageSettings {
        val interval = authenticated(session, "GET", "/driver/settings/message-interval").trim().toInt()
        check(interval > 0) { "El intervalo de envío configurado no es válido." }
        val number = try {
            JSONTokener(authenticated(session, "GET", "/driver/settings/message-phone")).nextValue() as String
        } catch (error: ApiFailure) {
            if (error.status != 404 || error.type != "urn:smslook:message-phone-not-configured") throw error
            null
        }
        return MessageSettings(interval, number)
    }

    suspend fun activate(session: Session, payload: JSONObject) {
        authenticated(session, "PUT", "/driver/route", payload)
    }

    suspend fun report(session: Session, point: JSONObject) {
        authenticated(session, "PUT", "/driver/coordinate", point)
    }

    suspend fun smsSigningKey(session: Session): String? = accessToken(session).smsKey

    suspend fun forwardSms(session: Session, message: String) {
        authenticated(session, "PUT", "/office/sms", JSONObject().put("message", message))
    }

    private suspend fun authenticated(session: Session, method: String, path: String, body: JSONObject? = null): String {
        val token = accessToken(session)
        return try {
            request(method, path, token.value, body)
        } catch (error: ApiFailure) {
            if (error.status != 401) throw error
            accessLock.withLock { if (cachedAccess === token) cachedAccess = null }
            request(method, path, accessToken(session).value, body)
        }
    }

    private suspend fun accessToken(session: Session): AccessToken = accessLock.withLock {
        val existing = cachedAccess
        if (existing != null && existing.session == session && existing.expiresAt > SystemClock.elapsedRealtime() + 60_000) {
            return@withLock existing
        }
        val body = JSONObject().put("renewalCredential", session.renewalCredential)
        val path = if (session.role == MobileRole.OFICINA) "/auth/office/refresh" else "/auth/driver/refresh"
        val response = JSONObject(request("POST", path, body = body))
        accessFrom(session, response).also { cachedAccess = it }
    }

    private fun accessFrom(session: Session, response: JSONObject) = AccessToken(
        session, response.getString("accessToken"), SystemClock.elapsedRealtime() + response.getLong("expiresIn") * 1_000L,
        if (response.isNull("smsKey")) null else response.getString("smsKey")
    )

    private data class AccessToken(val session: Session, val value: String, val expiresAt: Long, val smsKey: String?)

    private suspend fun request(
        method: String, path: String, token: String? = null, body: JSONObject? = null
    ): String = withContext(Dispatchers.IO) {
        val connection = URL(BuildConfig.GPS_API_URL.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/json")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val response = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val problem = runCatching { JSONObject(response) }.getOrNull()
                val description = problem?.optString("detail").orEmpty().ifEmpty {
                    problem?.optString("title").orEmpty().ifEmpty { "La API respondió con código $status." }
                }
                throw ApiFailure(status, problem?.optString("type").orEmpty(), description)
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private val accessLock = Mutex()
        private var cachedAccess: AccessToken? = null

        fun online(context: Context): Boolean {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val capabilities = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
    }
}
