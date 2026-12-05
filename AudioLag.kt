package com.tarjuman.tv

import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Measures, from the SOUND itself, how many milliseconds the screen player is behind the hidden
 * listening player with ~5-15 ms precision.
 *
 * Upgraded two-stage lock:
 *  - Stage 1 (Fast Bootstrap): locks within ~4.5 s of playback using a 4 s window so even the
 *    earliest lines are tightly synced without waiting 28 seconds.
 *  - Stage 2 (Steady Precision): refines on a 12 s window at 25 ms bin resolution + parabolic
 *    sub-bin interpolation for millisecond-grade accuracy.
 */
class AudioLag {
    private companion object {
        const val BIN = 25L           // 25 ms bins (2x finer temporal precision)
        const val N = 4800            // ring size: 120 s of bins
        const val FAST_WIN = 160      // 4.0 s fast bootstrap window
        const val STEADY_WIN = 480    // 12.0 s high-accuracy steady window
        const val MAX_LAG = 720       // largest lag searched: 18 s
        const val MIN_Q_FAST = 0.66
        const val MIN_Q_STEADY = 0.54
    }

    private class Env {
        val id = LongArray(N) { -1L }
        val sum = DoubleArray(N)
        val cnt = IntArray(N)
    }

    private val ahead = Env()
    private val screen = Env()

    /** measured lag in ms, or -1 while not locked yet */
    @Volatile var lagMs: Long = -1L
        private set
    @Volatile var quality: Double = 0.0
        private set
    @Volatile private var firstAheadAt: Long = 0L
    @Volatile private var firstScreenAt: Long = 0L
    private var pending: Long = -1L

    /** Instant startup lag estimate before correlation locks (replaces broken mediaNow fallback). */
    fun estimatedLagMs(fallbackDelayMs: Long): Long {
        val a = firstAheadAt; val s = firstScreenAt
        if (a > 0L && s > a) return (s - a).coerceIn(2500L, 15000L)
        return fallbackDelayMs.coerceIn(3000L, 12000L)
    }

    /** The screen was held or paused for [ms]: advance lag estimate and clear pending jump. */
    fun shiftBy(ms: Long) {
        if (lagMs >= 0) lagMs = (lagMs + ms).coerceAtMost(MAX_LAG * BIN)
        pending = -1L
    }

    fun ahead(frame: ShortArray, n: Int) {
        if (firstAheadAt == 0L) firstAheadAt = SystemClock.elapsedRealtime()
        add(ahead, frame, n)
    }

    fun screen(frame: ShortArray, n: Int) {
        if (firstScreenAt == 0L) firstScreenAt = SystemClock.elapsedRealtime()
        add(screen, frame, n)
    }

    private fun add(env: Env, f: ShortArray, n: Int) {
        var s = 0.0
        for (i in 0 until n) { val x = f[i].toDouble(); s += x * x }
        val bin = SystemClock.elapsedRealtime() / BIN
        val k = (bin % N).toInt()
        synchronized(env) {
            if (env.id[k] != bin) { env.id[k] = bin; env.sum[k] = 0.0; env.cnt[k] = 0 }
            env.sum[k] += s / max(1, n); env.cnt[k]++
        }
    }

    private fun window(env: Env, from: Long, len: Int): DoubleArray {
        val out = DoubleArray(len) { Double.NaN }
        synchronized(env) {
            for (i in 0 until len) {
                val bin = from + i
                val k = (bin % N).toInt()
                if (bin >= 0 && env.id[k] == bin && env.cnt[k] > 0) out[i] = ln(1.0 + env.sum[k] / env.cnt[k])
            }
        }
        return out
    }

    private fun corr(s: DoubleArray, a: DoubleArray, off: Int, minValid: Int): Double {
        var n = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in s.indices) {
            val x = s[i]; val y = a[i + off]
            if (x.isNaN() || y.isNaN()) continue
            n++; sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y
        }
        if (n < minValid) return -1.0
        val cov = sxy - sx * sy / n
        val vx = sxx - sx * sx / n; val vy = syy - sy * sy / n
        if (vx <= 1e-9 || vy <= 1e-9) return -1.0
        return cov / sqrt(vx * vy)
    }

    /** Re-measures the lag; call every ~1.5 s off the main thread. */
    fun update() {
        val last = SystemClock.elapsedRealtime() / BIN - 3
        val useSteady = firstScreenAt > 0L && (SystemClock.elapsedRealtime() - firstScreenAt) > 13000L
        val win = if (useSteady) STEADY_WIN else FAST_WIN
        val minQ = if (useSteady) MIN_Q_STEADY else MIN_Q_FAST
        val minMargin = if (useSteady) 0.06 else 0.09
        val minValid = (win * 0.55).toInt()

        val sFrom = last - win + 1
        val s = window(screen, sFrom, win)
        val a = window(ahead, sFrom - MAX_LAG, win + MAX_LAG)

        // Coarse search (step 2 = 50 ms) then fine refine (+/- 4 bins @ 25 ms) -> fast & accurate
        var coarseBest = 0; var coarseBestVal = -2.0
        var l = 0
        while (l <= MAX_LAG) {
            val c = corr(s, a, MAX_LAG - l, minValid)
            if (c > coarseBestVal) { coarseBestVal = c; coarseBest = l }
            l += 2
        }
        if (coarseBestVal < minQ - 0.05) { quality = coarseBestVal; return }

        val fineLo = max(0, coarseBest - 4)
        val fineHi = minOf(MAX_LAG, coarseBest + 4)
        val fine = DoubleArray(fineHi - fineLo + 1) { idx ->
            corr(s, a, MAX_LAG - (fineLo + idx), minValid)
        }
        var bestLocal = 0
        for (i in fine.indices) if (fine[i] > fine[bestLocal]) bestLocal = i
        val best = fineLo + bestLocal
        val q = fine[bestLocal]

        // Secondary peak check > 350 ms away (14 bins)
        var other = -1.0
        var k = 0
        while (k <= MAX_LAG) {
            if (abs(k - best) > 14) {
                val c = corr(s, a, MAX_LAG - k, minValid)
                if (c > other) other = c
            }
            k += 4
        }
        if (q < minQ || q - other < minMargin) { quality = q; return }

        // Parabolic sub-bin interpolation (~2-5 ms precision)
        var frac = 0.0
        if (bestLocal in 1 until fine.lastIndex) {
            val y0 = fine[bestLocal - 1]; val y1 = fine[bestLocal]; val y2 = fine[bestLocal + 1]
            val d = y0 - 2 * y1 + y2
            if (d < 0) frac = (0.5 * (y0 - y2) / d).coerceIn(-0.5, 0.5)
        }
        val m = ((best + frac) * BIN).toLong()
        quality = q
        val cur = lagMs
        when {
            cur < 0 && (q > 0.72 || (pending >= 0 && abs(pending - m) < 180)) -> { lagMs = m; pending = -1 }
            cur < 0 -> pending = m
            abs(m - cur) < 450 -> { lagMs = (cur * 0.60 + m * 0.40).toLong(); pending = -1 }
            q > 0.88 -> { lagMs = m; pending = -1 } // crystal-clear jump after a buffer stall: snap immediately
            pending >= 0 && abs(pending - m) < 200 -> { lagMs = m; pending = -1 }
            else -> pending = m
        }
        Log.i("TJLAG", "lag=${lagMs}ms measured=${m}ms q=${"%.2f".format(q)} next=${"%.2f".format(other)} win=${win * BIN}ms")
    }
}
