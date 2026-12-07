package com.smslook.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).route == null) return
        try {
            TrackingService.start(context)
        } catch (error: RuntimeException) {
            Log.w("BootReceiver", "El rastreo se reanudará al abrir la app.", error)
        }
    }
}
