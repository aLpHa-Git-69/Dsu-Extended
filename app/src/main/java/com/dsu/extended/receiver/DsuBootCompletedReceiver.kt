package com.dsu.extended.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.dsu.extended.util.AppLogger
import com.dsu.extended.util.DsuBootLogger

/**
 * Automatically collects persistent DSU boot logs + raw pstore/last_kmsg
 * when the device reboots back into the main (host) OS after a DSU boot
 * attempt (including stuck splash/boot animation or fastboot/recovery return).
 */
class DsuBootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            return
        }
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val saved = DsuBootLogger.collectIfPending(appContext)
                if (saved != null) {
                    AppLogger.i("DsuBootCompletedReceiver", "Auto-captured DSU boot log", "file" to saved.filePath)
                }
            } catch (t: Throwable) {
                AppLogger.w("DsuBootCompletedReceiver", "Auto-capture failed", "error" to (t.message ?: "unknown"))
            } finally {
                pending.finish()
            }
        }
    }
}
