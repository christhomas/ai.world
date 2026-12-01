package world.ai.ai_world_flutter

import android.os.SystemClock
import android.util.Log

/**
 * Where the platform thread's time goes, in the TV playtest build only: each channel method's
 * calls and the time its handler took, summed over five seconds. The thread runs every channel
 * handler, and on the TV it was the one thread with no time to spare.
 */
internal object PlatformTiming {
    @Volatile var enabled = false
    private val totals = HashMap<String, LongArray>()
    private var reportAt = 0L

    inline fun <T> time(method: String, block: () -> T): T {
        if (!enabled) return block()
        val began = SystemClock.elapsedRealtimeNanos()
        try {
            return block()
        } finally {
            record(method, SystemClock.elapsedRealtimeNanos() - began)
        }
    }

    fun record(method: String, nanos: Long) {
        val total = totals.getOrPut(method) { LongArray(2) }
        total[0]++
        total[1] += nanos
        val now = SystemClock.elapsedRealtime()
        if (reportAt == 0L) reportAt = now
        if (now - reportAt < 5000) return
        Log.i("AIWorldRenderer", "TV_PIPELINE platform ${now - reportAt}ms " +
            totals.entries.joinToString(" ") { (name, t) -> "$name=${t[0]}x/${t[1] / 1_000_000}ms" })
        totals.clear()
        reportAt = now
    }
}
