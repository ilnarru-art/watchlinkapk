package com.example.watchlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Запускает службу связи после перезагрузки часов, если пользователь её включал. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("watchlink", Context.MODE_PRIVATE)
        if (prefs.getBoolean("enabled", false)) {
            context.startForegroundService(Intent(context, WatchService::class.java))
        }
    }
}
