package com.tarjuman.tv

import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Measures, from the SOUND itself, how many milliseconds the screen player is behind the hidden
 * listening player.
 *
 * Both players feed their decoded audio here (20 ms frames, stamped with the device clock at the
 * same point of their audio pipeline). The loudness envelope of the screen's last 20 s is slid
 * over the listener's envelope; the shift where they match best is the real lag. A sentence the
 * listener heard at device time T is therefore on screen at T + [lagMs], whatever the stream did
 * (reconnects, bursts, a longer picture delay, where each player started reading).
 */
class AudioLag {
    private companion object {
        const val BIN = 50L          // ms per envelope bin
        const val N = 2400           // ring size: 120 s of bins
        const val WIN = 400          // compared window: 20 s of screen sound
        const val MAX_LAG = 360      // largest lag searched: 18 s
        const val MIN_Q = 0.55       // minimum correlation to trust a measurement
    }

    private class Env {
        val id = LongArray(N) { -1L }
        val sum = DoubleArray(N)
        val cnt = IntArray(N)
    }

    private val ahead = Env()
    private val screen = Env()

    /** measured lag in ms, or -1 while not known yet */
    @Volatile var lagMs: Long = -1L
        private set
    @Volatile var quality: Double = 0.0
        private set
    private var pending: Long = -1L

    /** The screen was held on purpose for [ms]: the lag is that much longer from now on. */
    fun shiftBy(ms: Long) {
        if (lagMs >= 0) lagMs += ms
        pending = -1L
    }

    fun ahead(frame: ShortArray, n: Int) = add(ahead, frame, n)
    fun screen(frame: ShortArray, n: Int) = add(screen, frame, n)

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

    /** log loudness per bin from [from], NaN where no sound was recorded */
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

    /** Pearson correlation of screen[i] with ahead[i + off], over bins both have. */
    private fun corr(s: DoubleArray, a: DoubleArray, off: Int): Double {
        var n = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in s.indices) {
            val x = s[i]; val y = a[i + off]
            if (x.isNaN() || y.isNaN()) continue
            n++; sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y
        }
        if (n < WIN * 0.5) return -1.0
        val cov = sxy - sx * sy / n
        val vx = sxx - sx * sx / n; val vy = syy - sy * sy / n
        if (vx <= 1e-9 || vy <= 1e-9) return -1.0
        return cov / sqrt(vx * vy)
    }

    /** Re-measures the lag; call every ~2 s off the main thread. */
    fun update() {
        val last = SystemClock.elapsedRealtime() / BIN - 3   // only complete bins
        val sFrom = last - WIN + 1
        val s = window(screen, sFrom, WIN)
        val a = window(ahead, sFrom - MAX_LAG, WIN + MAX_LAG)
        // screen bin (sFrom + i) holds the sound the listener had at bin (sFrom + i - L)
        val score = DoubleArray(MAX_LAG + 1) { l -> corr(s, a, MAX_LAG - l) }
        var best = 0
        for (l in score.indices) if (score[l] > score[best]) best = l
        val q = score[best]
        // the peak must stand out from everything further than 0.3 s away (no repeating music)
        var other = -1.0
        for (l in score.indices) if (abs(l - best) > 6 && score[l] > other) other = score[l]
        if (q < MIN_Q || q - other < 0.06) { quality = q; return }
        // sub-bin precision from the shape of the peak
        var frac = 0.0
        if (best in 1 until MAX_LAG) {
            val y0 = score[best - 1]; val y1 = score[best]; val y2 = score[best + 1]
            val d = y0 - 2 * y1 + y2
            if (d < 0) frac = (0.5 * (y0 - y2) / d).coerceIn(-0.5, 0.5)
        }
        val m = ((best + frac) * BIN).toLong()
        quality = q
        val cur = lagMs
        when {
            cur < 0 && (q > 0.75 || (pending >= 0 && abs(pending - m) < 150)) -> { lagMs = m; pending = -1 }
            cur < 0 -> pending = m
            abs(m - cur) < 400 -> { lagMs = (cur * 0.6 + m * 0.4).toLong(); pending = -1 }
            pending >= 0 && abs(pending - m) < 150 -> { lagMs = m; pending = -1 }   // a real jump, seen twice
            else -> pending = m
        }
        Log.i("TJLAG", "lag=${lagMs}ms measured=${m}ms q=${"%.2f".format(q)} next=${"%.2f".format(other)}")
    }
}
