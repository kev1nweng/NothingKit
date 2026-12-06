package io.github.kev1nweng.nothingkit.xposed.util

/**
 * Recent values of something a finger drags, for its speed at release (like `VelocityTracker`,
 * for any value): a least-squares line through the samples within [WINDOW_MS] of the newest. A
 * finger that stopped [STILL_MS] before the release has no speed. Not thread-safe.
 */
class SpeedSamples {
    private val time = LongArray(SIZE)
    private val value = FloatArray(SIZE)
    private var count = 0
    private var head = 0

    fun clear() {
        count = 0
        head = 0
    }

    /** [v] at uptime [ms]; a sample in the same millisecond replaces the last. */
    fun add(ms: Long, v: Float) {
        val prev = (head + SIZE - 1) % SIZE
        if (count > 0 && time[prev] == ms) {
            value[prev] = v
            return
        }
        time[head] = ms
        value[head] = v
        head = (head + 1) % SIZE
        if (count < SIZE) count++
    }

    /** Units per second at the newest sample, 0 without enough samples or after a stop. */
    fun rate(now: Long = android.os.SystemClock.uptimeMillis()): Float {
        if (count < 2) return 0f
        val last = (head + SIZE - 1) % SIZE
        val t0 = time[last]
        if (now - t0 > STILL_MS) return 0f
        var n = 0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (k in 0 until count) {
            val i = (last - k + SIZE) % SIZE
            val x = (time[i] - t0).toDouble()
            if (x < -WINDOW_MS) break
            val y = value[i].toDouble()
            n++; sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        if (n < 2) return 0f
        val den = n * sxx - sx * sx
        if (den <= 1e-9) return 0f
        return ((n * sxy - sx * sy) / den * 1000.0).toFloat()
    }

    private companion object {
        const val SIZE = 16
        const val WINDOW_MS = 50L
        const val STILL_MS = 80L
    }
}
