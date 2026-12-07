package com.smslook.tracker

import android.util.Base64
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object TrackingSms {
    private const val PREFIX = "SMSLOOK1"
    private const val BASE64_URL = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    private val format = Regex("$PREFIX\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}")

    fun matches(message: String) = message.length <= 2048 && format.matches(message)

    fun sign(payload: JSONObject, key: String): String {
        val data = payload.toString().toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.decode(key, Base64.DEFAULT), "HmacSHA256"))
        val signature = Base64.encodeToString(mac.doFinal(data), BASE64_URL)
        return "$PREFIX.${Base64.encodeToString(data, BASE64_URL)}.$signature"
    }
}
