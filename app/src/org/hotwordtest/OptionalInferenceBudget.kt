package org.hotwordtest

import android.content.Context
import android.os.Build
import android.os.PowerManager

/** Keep primary decoding running and defer optional probes when Android reports heavy throttling. */
internal class OptionalInferenceBudget(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private var nextSampleNanos = 0L
    private var allowed = true

    fun allowsExtraWork(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || power == null) return true
        val now = System.nanoTime()
        if (nextSampleNanos == 0L || now - nextSampleNanos >= 0L) {
            // Recheck periodically instead of calling a system service for each audio frame.
            allowed = try {
                power.currentThermalStatus < PowerManager.THERMAL_STATUS_SEVERE
            } catch (_: RuntimeException) {
                true
            }
            nextSampleNanos = now + 1_000_000_000L
        }
        return allowed
    }
}
