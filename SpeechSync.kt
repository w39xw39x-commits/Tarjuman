package com.tarjuman.tv

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.abs

/** Every 20 ms frame of 16 kHz mono audio the segmenter sees, with its device time. */
object SpeechTap {
    @Volatile var sink: ((ShortArray, Int, Long) -> Unit)? = null
}

/**
 * Small offline speech models (Vosk, ~40 MB per language), downloaded once per language the
 * first time a subtitle file in that language has to be followed.
 */
object VoskModels {
    private const val TAG = "TJSYNC"
    private const val BASE = "https://alphacephei.com/vosk/models/"
    private val NAMES = mapOf(
        "en" to "vosk-model-small-en-us-0.15",
        "tr" to "vosk-model-small-tr-0.3",
        "de" to "vosk-model-small-de-0.15",
        "es" to "vosk-model-small-es-0.42",
        "fr" to "vosk-model-small-fr-0.22",
        "it" to "vosk-model-small-it-0.22",
        "nl" to "vosk-model-small-nl-0.22",
        "pt" to "vosk-model-small-pt-0.3",
        "pl" to "vosk-model-small-pl-0.22",
        "ru" to "vosk-model-small-ru-0.22",
        "hi" to "vosk-model-small-hi-0.22",
        "fa" to "vosk-model-small-fa-0.42",
        "ja" to "vosk-model-small-ja-0.22",
        "ko" to "vosk-model-small-ko-0.22",
    )
    private val busy = HashSet<String>()

    fun has(lang: String) = lang in NAMES

    /** The unpacked model folder, or null while it is not there yet (the download then starts). */
    fun get(ctx: Context, lang: String): File? {
        val name = NAMES[lang] ?: return null
        val root = File(ctx.filesDir, "vosk")
        val dir = File(root, name)
        if (File(dir, ".ok").exists()) return dir
        synchronized(busy) { if (!busy.add(name)) return null }
        Thread({
            try {
                Log.i(TAG, "speech model: downloading $name")
                download(root, name)
                File(dir, ".ok").writeText("1")
                Log.i(TAG, "speech model ready: $name")
            } catch (e: Exception) {
                Log.w(TAG, "speech model $name: ${e.message}")
                dir.deleteRecursively()
            } finally { synchronized(busy) { busy.remove(name) } }
        }, "tarjuman-vosk-dl").start()
        return null
    }

    private fun download(root: File, name: String) {
        root.mkdirs()
        val c = URL("$BASE$name.zip").openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 60000
        c.setRequestProperty("User-Agent", "Tarjuman/1.0")
        if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
        val base = root.canonicalPath + File.separator
        ZipInputStream(c.inputStream.buffered(256 * 1024)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val out = File(root, e.name)
                if (!out.canonicalPath.startsWith(base)) throw SecurityException("bad entry ${e.name}")
                if (e.isDirectory) out.mkdirs()
                else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) } }
                e = z.nextEntry
            }
        }
    }
}

/**
 * On-device speech sync (the receiver's built-in translator works the same way): an offline
 * recogniser listens to the programme and its words are found in the subtitle file of the same
 * language. Each run of matching words gives an exact (device time, film time) pair, so the file
 * - which knows every line before it is spoken - stays on the voices with no delay, without
 * asking the cloud anything.
 *
 * @param hint film time expected now (-1 = unknown: the whole file is searched)
 */
class SpeechSync(
    private val ctx: Context,
    private val lang: String,
    lines: List<FileCue>,
    private val hint: () -> Long,
    private val onAnchor: (device: Long, film: Long, votes: Int, heard: String) -> Unit,
) {
    private val q = LinkedBlockingQueue<Pair<ShortArray, Long>>(600)
    @Volatile private var closed = false
    private val loc = Locale(lang)
    private val tokFilm = ArrayList<Long>()
    private val index = HashMap<String, MutableList<Int>>()     // three words in a row -> positions
    private val tap: (ShortArray, Int, Long) -> Unit = { f, n, t -> if (!closed) q.offer(f.copyOf(n) to t) }

    init {
        val toks = ArrayList<String>()
        for (c in lines) {
            val w = words(c.text)
            for ((k, s) in w.withIndex()) {
                toks.add(s)
                // a line's words are spread over its time on screen
                tokFilm.add(c.startMs + (c.endMs - c.startMs) * k / maxOf(1, w.size))
            }
        }
        for (i in 0 until toks.size - 2) index.getOrPut("${toks[i]} ${toks[i + 1]} ${toks[i + 2]}") { ArrayList(1) }.add(i)
    }

    private fun words(s: String): List<String> = s.replace(Regex("""<[^>]*>|\{[^}]*\}"""), " ")
        .lowercase(loc).split(Regex("""[^\p{L}\p{N}']+""")).map { it.trim('\'') }.filter { it.isNotEmpty() }

    fun start() {
        SpeechTap.sink = tap
        Thread({ try { run() } catch (e: Throwable) { Log.w("TJSYNC", "speech sync stopped: ${e.message}") } }, "tarjuman-vosk").start()
    }

    fun close() {
        closed = true
        if (SpeechTap.sink === tap) SpeechTap.sink = null
    }

    private fun run() {
        var dir: File? = null
        while (!closed) {
            dir = VoskModels.get(ctx, lang)
            if (dir != null) break
            q.clear(); Thread.sleep(5000)
        }
        if (closed || dir == null) return
        val model = Model(dir.absolutePath)
        val rec = Recognizer(model, 16000f)
        rec.setWords(true)
        Log.i("TJSYNC", "speech sync on ($lang, ${tokFilm.size} words in the file)")
        val ring = LongArray(RING)                         // processed frame -> device time
        var frames = 0L
        q.clear()
        try {
            while (!closed) {
                val (f, t) = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                ring[(frames % RING).toInt()] = t
                frames++
                if (rec.acceptWaveForm(f, f.size)) handle(rec.result, frames, ring)
            }
        } finally {
            rec.close(); model.close()
        }
    }

    private fun handle(json: String, frames: Long, ring: LongArray) {
        val arr = JSONObject(json).optJSONArray("result") ?: return
        val heard = ArrayList<String>(); val at = ArrayList<Long>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val w = words(o.optString("word")).firstOrNull() ?: continue
            val sec = o.optDouble("start", -1.0)
            if (sec < 0) continue
            val fr = (sec * 50).toLong()                    // 50 frames per second
            if (fr >= frames || frames - fr >= RING) continue
            heard.add(w); at.add(ring[(fr % RING).toInt()] + ((sec * 1000).toLong() % 20))
        }
        if (heard.size < 3) return
        val h = hint()
        // every three words in a row found in the file vote for an offset
        val votes = ArrayList<Pair<Long, Long>>()               // (device, film)
        for (i in 0 until heard.size - 2) {
            val pos = index["${heard[i]} ${heard[i + 1]} ${heard[i + 2]}"] ?: continue
            if (pos.size > 6) continue                          // too common to tell anything
            for (p in pos) {
                if (h >= 0 && abs(tokFilm[p] - h) > 60000) continue
                votes.add(at[i] to tokFilm[p])
            }
        }
        if (votes.isEmpty()) return
        // the biggest group of votes agreeing within 1.2 s
        val sorted = votes.sortedBy { it.first - it.second }
        var bestFrom = 0; var bestN = 0; var j = 0
        for (i in sorted.indices) {
            while (sorted[i].first - sorted[i].second - (sorted[j].first - sorted[j].second) > 1200) j++
            if (i - j + 1 > bestN) { bestN = i - j + 1; bestFrom = j }
        }
        val need = if (h >= 0) 2 else 3
        if (bestN < need) return
        val mid = sorted[bestFrom + bestN / 2]
        onAnchor(mid.first, mid.second, bestN, heard.joinToString(" ").take(80))
    }

    private companion object { const val RING = 8192 }   // ~164 s of 20 ms frames
}
