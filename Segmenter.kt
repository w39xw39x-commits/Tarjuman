package com.tarjuman.tv

import android.os.SystemClock
import kotlin.math.max
import kotlin.math.sqrt

class Segment(val seq: Int, val pcm: ShortArray, val startMs: Long, val endMs: Long) {
    val durMs: Long get() = endMs - startMs
}

/**
 * Splits the continuous audio stream into speech-sized chunks.
 * - Minimum-tracking noise floor (capped at 850 RMS) so dramatic background music on series
 *   or newsroom studio beds never push the threshold above spoken voices.
 * - Cuts at natural pauses; when continuous speech hits maxMs, cuts at the quietest point of
 *   the last 800 ms AND keeps a 160 ms overlap tail so words at boundaries are never clipped.
 * Works on 20 ms frames of 16 kHz mono PCM (320 samples).
 */
class Segmenter(private val mode: Mode, private val emit: (Segment) -> Unit) {
    private val frameMs = 20
    private val frames = ArrayList<ShortArray>()
    private val rmsList = ArrayList<Double>()
    private val speechList = ArrayList<Boolean>()
    private val pre = ArrayDeque<Triple<ShortArray, Double, Boolean>>()

    private var active = false
    private var speechRun = 0
    private var silenceRun = 0
    private var noise = 110.0
    private var hpIn = 0.0
    private var hpOut = 0.0
    private var segStart = 0L
    private var seq = 0

    @Volatile var lastRms = 0.0
        private set

    fun push(buf: ShortArray, n: Int) {
        val frame = buf.copyOf(n)
        var sum = 0.0
        for (s in frame) { // high-pass (~120 Hz) to suppress bass / rumble / studio hum
            val x = s.toDouble()
            val y = 0.95 * (hpOut + x - hpIn)
            hpIn = x; hpOut = y
            sum += y * y
        }
        val rms = sqrt(sum / max(1, n))
        lastRms = rms

        // Minimum-tracking floor: drops quickly in quiet moments, climbs very slowly during music.
        // Floor of 55.0 ensures even quiet satellite channels (BBC News, etc.) are never missed!
        val speech = rms > max(noise * 1.90, 55.0)
        noise = when {
            rms < noise -> noise * 0.90 + rms * 0.10
            speech -> noise * 0.9992 + rms * 0.0008
            else -> noise * 0.985 + rms * 0.015
        }.coerceIn(18.0, 800.0)

        val now = SystemClock.elapsedRealtime()
        SpeechActivity.add(now, speech)
        SpeechTap.sink?.invoke(frame, n, now)

        if (!active) {
            pre.addLast(Triple(frame, rms, speech))
            if (pre.size > 10) pre.removeFirst() // 200 ms pre-roll catches first consonant
            speechRun = if (speech) speechRun + 1 else 0
            if (speechRun >= 3) {
                active = true
                segStart = now - pre.size * frameMs
                for ((f, r, sp) in pre) add(f, r, sp)
                pre.clear()
                silenceRun = 0
            }
            return
        }

        add(frame, rms, speech)
        silenceRun = if (speech) 0 else silenceRun + 1
        val dur = frames.size * frameMs
        val silentMs = silenceRun * frameMs

        when {
            silentMs >= mode.silenceMs && dur >= mode.minMs -> cut(frames.size, overlapFrames = 0)
            silentMs >= 640 -> cut(frames.size, overlapFrames = 0)
            dur >= mode.maxMs -> cut(quietestCutPoint(), overlapFrames = 8) // 160 ms overlap prevents cut words
        }
    }

    private fun add(f: ShortArray, r: Double, sp: Boolean) {
        frames.add(f); rmsList.add(r); speechList.add(sp)
    }

    private fun quietestCutPoint(): Int {
        val from = max(1, frames.size - 800 / frameMs)
        var best = frames.size
        var bestR = Double.MAX_VALUE
        for (i in from until frames.size) {
            if (rmsList[i] < bestR) { bestR = rmsList[i]; best = i + 1 }
        }
        return best
    }

    private fun cut(count: Int, overlapFrames: Int) {
        var trailing = 0
        while (trailing < count && !speechList[count - 1 - trailing]) trailing++
        val end = count - max(0, trailing - 8) // keep 160 ms tail
        val speechFrames = (0 until end).count { speechList[it] }

        if (speechFrames >= 12) { // at least ~240 ms of real speech
            val total = (0 until end).sumOf { frames[it].size }
            val pcm = ShortArray(total)
            var p = 0
            for (i in 0 until end) {
                val f = frames[i]
                System.arraycopy(f, 0, pcm, p, f.size); p += f.size
            }
            emit(Segment(seq++, pcm, segStart, segStart + end * frameMs))
        }

        val drop = (count - overlapFrames).coerceIn(1, count)
        repeat(drop) { frames.removeAt(0); rmsList.removeAt(0); speechList.removeAt(0) }
        segStart += drop * frameMs
        silenceRun = 0
        if (frames.isEmpty() || (overlapFrames == 0 && speechList.none { it })) {
            frames.clear(); rmsList.clear(); speechList.clear()
            active = false
            speechRun = 0
        }
    }
}

/**
 * When speech is happening, in 100 ms steps, for the last 2 minutes (device clock).
 * Used to line subtitle files up with the actors' voices precisely, on the device.
 */
object SpeechActivity {
    const val BIN = 100L
    private const val MAX = 1200
    private val bins = ArrayDeque<Float>()
    private var lastBin = -1L
    private var curBin = -1L
    private var curCount = 0
    private var curSpeech = 0

    @Synchronized fun add(t: Long, speech: Boolean) {
        val b = t / BIN
        if (curBin < 0) curBin = b
        if (b < curBin) return
        while (b > curBin) {
            bins.addLast(if (curCount > 0) curSpeech.toFloat() / curCount else 0f)
            if (bins.size > MAX) bins.removeFirst()
            lastBin = curBin
            curBin++; curCount = 0; curSpeech = 0
            if (b - curBin > MAX) { bins.clear(); curBin = b }
        }
        curCount++
        if (speech) curSpeech++
    }

    @Synchronized fun snapshot(): Pair<Long, FloatArray> {
        val arr = bins.toFloatArray()
        return Pair(lastBin - arr.size + 1, arr)
    }

    @Synchronized fun reset() { bins.clear(); lastBin = -1; curBin = -1; curCount = 0; curSpeech = 0 }
}
