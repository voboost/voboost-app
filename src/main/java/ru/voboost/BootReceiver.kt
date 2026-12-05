package ru.voboost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restores OTA and Cluster delivery scheduling after device boot. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ClusterScheduler.schedule(context = context)
            ClusterScheduler.wake(context)
            OtaScheduler.schedule(context)
        }
    }
}
