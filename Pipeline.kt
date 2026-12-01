package com.tarjuman.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** One subtitle ready to show: its text and when it was spoken (device clock). */
class Cue(val text: String, val spokenAt: Long, val spokenDur: Long)

/**
 * Speech chunk -> Whisper (timed sentences) -> one batched translation -> timed cues.
 *
 * Sync rules:
 *  - every sentence keeps the rhythm it was spoken with (its own start time inside the chunk),
 *    shifted by one constant delay, so lines change exactly as often as the actors speak;
 *  - the delay is measured continuously and kept as small as the network allows;
 *  - chunks are processed in parallel but cues always appear in spoken order;
 *  - anything that would appear too late to match the picture is dropped.
 */
class Pipeline(
    ctx: Context,
    private val overlay: SubSink?,
    /**
     * Built-in player mode: finished lines are handed over with the time they were spoken and the
     * player shows them exactly when the (delayed) picture reaches that moment. Null = overlay mode.
     */
    private val cueSink: ((Cue) -> Unit)? = null,
    /** Built-in player mode can afford the most accurate model: the picture waits for the text. */
    private val modeOverride: Mode? = null,
    /**
     * Built-in player mode: an advert was heard between these device times (start, end). The player
     * still has the delayed picture to come, so it drops every waiting line from that stretch.
     */
    private val adSink: ((Long, Long) -> Unit)? = null,
    /**
     * Built-in player mode: how many ms after the listener hears a sound the viewer hears it
     * (the measured picture delay). Ready subtitle files are shown that much later.
     */
    private val displayDelayMs: () -> Long = { 0L },
) {
    private val app = ctx.applicationContext
    private val ai = AiClient(Prefs.apiKey(app))
    private val target: Lang get() = Prefs.target(app)
    private val source = Prefs.source(app)
    private val mode = modeOverride ?: Prefs.mode(app)
    private val pool = Executors.newFixedThreadPool(3)
    private val ui = Handler(Looper.getMainLooper())

    private val results = HashMap<Int, List<Cue>>()
    private val dispatched = HashMap<Int, Long>()
    private var next = 0
    private val history = ArrayDeque<String>()
    private val recentLines = ArrayDeque<Pair<String, Long>>()

    private fun notRepeated(line: String): Boolean {
        val k = line.lowercase().filter { it.isLetterOrDigit() }
        if (k.isEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        synchronized(recentLines) {
            while (recentLines.isNotEmpty() && now - recentLines.first().second > 90000) recentLines.removeFirst()
            if (recentLines.any { it.first == k }) { Log.i("TJSYNC", "repeat dropped: \"${line.take(40)}\""); return false }
            recentLines.addLast(k to now)
        }
        return true
    }
    private val langs = ArrayDeque<String>()
    /** the language of the last clip that did not sound like the programme (a switch needs two in a row) */
    @Volatile private var oddLang = ""
    /** device time the current run of "ad" verdicts started (0 = not in an ad run) */
    @Volatile private var adSince = 0L
    private val recent = ArrayDeque<Double>()

    /** Smoothed processing delay (speech end -> text ready). */
    private var delayMs = 2500.0
    /** When the last scheduled cue starts, so cues never overlap or jump backwards. */
    private var lastCueAt = 0L

    @Volatile private var pausedUntil = 0L
    @Volatile private var lastErrorFlash = 0L
    @Volatile private var closed = false

    /** Ready-made subtitles in perfect sync, when the programme is recognised. */
    private val sync = SubtitleSync(app, overlay, ai, displayDelayMs) {
        // the subtitle file owns the screen now: drop every live line still waiting
        ui.removeCallbacksAndMessages(null)
        overlay?.hideSubtitle()
    }

    init {
        pool.execute { ai.warmUp() }
    }

    /** the receiver's banner says this film / episode is on: ready subtitles lock onto it at the first match */
    fun expectWork(imdb: String, title: String, season: Int, episode: Int) {
        sync.expectedTitle = title
        sync.expected = if (season > 0 && episode > 0) "$imdb:$season:$episode" else imdb
    }

    // ------------------------------------------------------------------ channel already subtitled

    /** the picture already carries subtitles in the viewer's language: show nothing, poster only */
    @Volatile var subtitled = false
        private set
    private var lastShowingCheck = 0L
    private val subVotes = ArrayDeque<Boolean>()
    @Volatile private var lastSubsCheck = 0L
    @Volatile private var checkingSubs = false

    /**
     * A frame from the screen: are subtitles in the viewer's language burned into it? Two "yes"
     * out of the last three looks = subtitled channel (checked every 20 s, every 60 s once settled).
     */
    fun checkBurnedSubs(frame: android.graphics.Bitmap) {
        val now = SystemClock.elapsedRealtime()
        val settled = synchronized(subVotes) { subVotes.size >= 3 && subVotes.all { it == subtitled } }
        if (closed || checkingSubs || now - lastSubsCheck < (if (settled) 60000L else 20000L)) return
        lastSubsCheck = now
        val jpeg = bottomJpeg(frame) ?: return       // black frame (protected satellite picture): nothing to judge
        checkingSubs = true
        pool.execute {
            try {
                val lang = ai.burnedSubs(jpeg, Config.CHAT_MODEL) ?: return@execute
                val yes = lang == target.code
                val decided = synchronized(subVotes) {
                    subVotes.addLast(yes); while (subVotes.size > 3) subVotes.removeFirst()
                    subVotes.count { it } >= 2
                }
                Log.i("TJSYNC", "burned-in subtitles: lang=\"$lang\" -> ${if (yes) "yes" else "no"}, subtitled=$decided")
                if (decided != subtitled) {
                    subtitled = decided
                    sync.silent = decided
                    if (decided) {
                        ui.post { ui.removeCallbacksAndMessages(null); overlay?.hideSubtitle() }
                        overlay?.flash("القناة مترجمة بالعربية — ترجمان يعرض البوستر فقط", 4000)
                    } else overlay?.flash("✓ الترجمة مفعّلة", 2500)
                }
            } catch (e: Exception) { Log.w("Tarjuman", "subs check", e) }
            finally { checkingSubs = false }
        }
    }

    /** bottom 38% of the frame as a small JPEG, or null if it is (nearly) black */
    private fun bottomJpeg(b: android.graphics.Bitmap): ByteArray? = try {
        val top = (b.height * 0.62).toInt()
        val crop = android.graphics.Bitmap.createBitmap(b, 0, top, b.width, b.height - top)
        var sum = 0L; var n = 0
        val stepX = maxOf(1, crop.width / 40); val stepY = maxOf(1, crop.height / 12)
        for (y in 0 until crop.height step stepY) for (x in 0 until crop.width step stepX) {
            val p = crop.getPixel(x, y)
            sum += ((p shr 16) and 0xff) + ((p shr 8) and 0xff) + (p and 0xff); n++
        }
        if (n == 0 || sum / (3 * n) < 10) null
        else {
            val w = 640; val h = maxOf(1, crop.height * w / crop.width)
            val small = android.graphics.Bitmap.createScaledBitmap(crop, w, h, true)
            java.io.ByteArrayOutputStream().also { small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
        }
    } catch (_: Exception) { null }

    fun submit(s: Segment) {
        if (closed) return
        synchronized(this) { dispatched[s.seq] = SystemClock.elapsedRealtime() }
        pool.execute {
            val cues = try {
                process(s)
            } catch (e: Exception) {
                onError(e); emptyList()
            }
            deliver(s, cues)
        }
    }

    private fun process(s: Segment): List<Cue> {
        val now = SystemClock.elapsedRealtime()
        if (closed || now < pausedUntil || now - s.endMs > 9000) return emptyList()
        // subtitled channel and the film is already known: nothing to listen for, save the quota
        if (subtitled && sync.state != SubtitleSync.State.SEARCHING) return emptyList()
        // a ready subtitle file is on screen: it needs no live translation, only a check now and
        // then that the film is still playing (ad break, channel change) - one clip per 12 s
        // instead of every clip saves most of the shared free quota
        if (sync.showing) {
            synchronized(this) {
                if (now - lastShowingCheck < 12000) return emptyList()
                lastShowingCheck = now
            }
        }

        val t = target
        // "auto": once the programme's language is known, tell the listener (short clips are often
        // mislabelled - Turkish heard as French / Spanish / Persian - and then wrongly skipped)
        val known = synchronized(this) { langs.groupingBy { it }.eachCount().maxByOrNull { it.value }?.takeIf { it.value >= 4 }?.key }
        val hint = source.takeIf { it.code != "auto" }?.english
            ?: known?.let { java.util.Locale(it).getDisplayLanguage(java.util.Locale.ENGLISH).takeIf { n -> n.isNotBlank() && n != it } }
        val ctxLines = synchronized(this) { history.toList().takeLast(3) }
        val raw = ai.listen(Wav.encode(s.pcm), mode.sttModel, t, hint, ctxLines)
        // the listener sometimes hands back a line it was given as context (or invents the same line
        // again from music): a translation already shown in the last 90 s is not shown again
        val stt = raw.copy(segs = raw.segs.filter { notRepeated(it.translated) })
        if (stt.segs.isEmpty()) return emptyList()

        // Already in the viewer's language (e.g. Arabic film + Arabic target): nothing to do.
        val spoken = stt.language.lowercase()
        // adverts / promos are never translated: flagged by the listener, or a sudden switch
        // away from the programme's own language (e.g. local-language ads on a foreign channel)
        val dominant = synchronized(this) {
            val d = langs.groupingBy { it }.eachCount().maxByOrNull { it.value }
            if (spoken.isNotEmpty() && !stt.ad) { langs.addLast(spoken); while (langs.size > 8) langs.removeFirst() }
            d?.takeIf { it.value >= 4 }?.key
        }
        // ads in the middle of a programme are never translated, from their first clip on.
        // But a programme is never one endless advert: after 4 minutes of non-stop "ad" verdicts
        // the verdicts are wrong (e.g. a nature narrator taken for an announcer) and are ignored.
        val tNow = SystemClock.elapsedRealtime()
        val adRun = synchronized(this) {
            if (stt.ad) { if (adSince == 0L) adSince = tNow } else adSince = 0L
            if (adSince == 0L) 0L else tNow - adSince
        }
        val isAd = stt.ad && adRun < 4 * 60000L
        if (isAd && adRun == 0L) ui.post { ui.removeCallbacksAndMessages(null); overlay?.hideSubtitle() } // ad starts: clear the screen
        // a clip "in another language" is only a switch (local ads) when it really is one: its text is
        // written in that language's script (not "Torarek skandalımı düşün" labelled Arabic) and it is
        // either a full sentence or the second such clip in a row. A short odd clip is most often the
        // programme's own language mislabelled, and is translated.
        val switched = if (dominant != null && spoken.isNotEmpty() && spoken != dominant && scriptFits(spoken, stt.text)) {
            val words = stt.text.split(Regex("""\s+""")).count { w -> w.any { it.isLetter() } }
            val sure = words >= 6 || oddLang == spoken
            oddLang = spoken
            sure
        } else { oddLang = ""; false }
        // text in neither the programme's script nor the claimed one (Korean "heard" on a Turkish
        // series): invented from noise or music, never shown
        val junk = !switched && dominant != null && spoken.isNotEmpty() && spoken != dominant &&
            !scriptFits(spoken, stt.text) && !scriptFits(dominant, stt.text)
        if (isAd || switched || junk) {
            Log.i("TJSYNC", "skip ad=${stt.ad} run=${adRun / 1000}s lang=$spoken main=$dominant heard=\"${stt.text.take(90)}\"")
            adSink?.invoke(s.startMs, s.endMs)
            return emptyList()
        }
        if (stt.ad) Log.i("TJSYNC", "ad verdicts for ${adRun / 1000}s: ignored, translating \"${stt.text.take(60)}\"")
        // a mislabelled clip of the programme counts as the programme's language
        val lang = if (dominant != null && spoken != dominant && !switched) dominant else spoken
        if (lang == t.code || lang == t.english.lowercase()) return emptyList()
        if (subtitled) {
            // the picture has its own subtitles: only recognise the film (for its poster), show nothing
            sync.observe(stt.segs.map { it.text to (s.startMs + it.startMs) }, stt.language,
                stt.segs.map { it.translated to (s.startMs + it.startMs) })
            return emptyList()
        }

        synchronized(this) {
            stt.segs.forEach { history.addLast(it.translated) }
            while (history.size > 4) history.removeFirst()
        }

        if (cueSink != null) {
            // ready subtitles + poster work in the player too: the file is shown with the picture delay
            sync.observe(
                stt.segs.map { it.text to (s.startMs + it.startMs) },
                stt.language,
                stt.segs.map { it.translated to (s.startMs + it.startMs) },
            )
            if (sync.showing || sync.inBreak) return emptyList()
            // player mode: no guessing, the player knows exactly when each sentence will be heard
            val out = ArrayList<Cue>()
            for (seg in stt.segs) out.add(Cue(seg.translated, s.startMs + seg.startMs.coerceAtMost(s.durMs), max(600L, seg.endMs - seg.startMs)))
            mergeDialogue(out).forEach { cueSink.invoke(it) }
            return emptyList()
        }

        // feed the ready-subtitle matcher with what was just heard (device time of each sentence)
        sync.observe(
            stt.segs.map { it.text to (s.startMs + it.startMs) },
            stt.language,
            stt.segs.map { it.translated to (s.startMs + it.startMs) },
        )
        // a subtitle file is following the programme: it is already on time, live lines would only lag
        if (sync.showing || sync.inBreak) return emptyList()
        if (SystemClock.elapsedRealtime() - s.endMs > 10000) return emptyList()

        val cues = ArrayList<Cue>()
        for (seg in stt.segs) {
            val start = s.startMs + seg.startMs.coerceAtMost(s.durMs)
            val dur = max(600L, seg.endMs - seg.startMs)
            cues.add(Cue(seg.translated, start, dur))
        }
        return mergeDialogue(cues)
    }

    /** Two short dialogue lines spoken back-to-back are shown together, like cinema subtitles. */
    /** Is [text] written in the script of [lang]? (unknown languages: yes) */
    private fun scriptFits(lang: String, text: String): Boolean {
        val want = when (lang) {
            "ar", "fa", "ur", "ps", "ku" -> Character.UnicodeScript.ARABIC
            "ko" -> Character.UnicodeScript.HANGUL
            "ja" -> null
            "zh" -> Character.UnicodeScript.HAN
            "ru", "uk", "bg", "sr", "kk" -> Character.UnicodeScript.CYRILLIC
            "el" -> Character.UnicodeScript.GREEK
            "he" -> Character.UnicodeScript.HEBREW
            "hi", "mr", "ne" -> Character.UnicodeScript.DEVANAGARI
            "th" -> Character.UnicodeScript.THAI
            else -> Character.UnicodeScript.LATIN
        } ?: return true
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return true
        return letters.count { Character.UnicodeScript.of(it.code) == want } * 2 >= letters.length
    }

    private fun mergeDialogue(cues: List<Cue>): List<Cue> {
        val out = ArrayList<Cue>()
        var i = 0
        while (i < cues.size) {
            val a = cues[i]
            val b = cues.getOrNull(i + 1)
            if (b != null && a.text.startsWith("-") && b.text.startsWith("-") &&
                a.text.length + b.text.length < 80 && a.spokenDur + b.spokenDur < 4500 &&
                b.spokenAt - (a.spokenAt + a.spokenDur) < 900
            ) {
                out.add(Cue(a.text + "\n" + b.text, a.spokenAt, (b.spokenAt + b.spokenDur) - a.spokenAt))
                i += 2
            } else {
                out.add(a); i++
            }
        }
        return out
    }

    private fun deliver(s: Segment, cues: List<Cue>) {
        val ready = ArrayList<Cue>()
        synchronized(this) {
            if (s.seq < next) return
            results[s.seq] = cues
            // learn the real delay from the first sentence's spoken time to "ready";
            // fast-rising (catch up at once), slow-falling (no jitter)
            if (cues.isNotEmpty()) {
                val measured = (SystemClock.elapsedRealtime() - cues.first().spokenAt).toDouble()
                // keep the shift near the FAST answers; a slow answer is simply shown at once
                recent.addLast(measured); while (recent.size > 8) recent.removeFirst()
                val sorted = recent.sorted()
                delayMs = sorted[(sorted.size * 0.3).toInt().coerceAtMost(sorted.size - 1)].coerceIn(600.0, 9000.0)
                Log.i("TJSYNC", "ready seq=${s.seq} measured=${measured.toLong()} delay=${delayMs.toLong()} n=${cues.size}")
            }
            while (true) {
                val r = results.remove(next)
                if (r != null) {
                    dispatched.remove(next); ready.addAll(r); next++
                } else {
                    // A stuck request must not block the following lines.
                    val d = dispatched[next]
                    if (d != null && SystemClock.elapsedRealtime() - d > 9000 && results.isNotEmpty()) {
                        dispatched.remove(next); next++
                    } else break
                }
            }
        }
        if (ready.isEmpty() || closed) return
        schedule(ready)
    }

    /**
     * Places each cue at (spoken time + constant delay). Because the delay is the same for
     * every line, the subtitles follow the actors' rhythm exactly, just shifted slightly.
     */
    private fun schedule(cues: List<Cue>) {
        val now = SystemClock.elapsedRealtime()
        val shift = synchronized(this) { delayMs.toLong() }
        for ((idx, c) in cues.withIndex()) {
            var at = c.spokenAt + shift
            if (at < now) at = now                        // late: show immediately
            if (now - (c.spokenAt + c.spokenDur) > 11000) continue // far too late: skip
            synchronized(this) {
                if (at < lastCueAt + 350) at = lastCueAt + 350 // keep order, never flicker
                lastCueAt = at
            }
            val nextAt = cues.getOrNull(idx + 1)?.let { it.spokenAt + shift }
            val minRead = 900L + c.text.length * 38L       // time needed to read the line
            var dur = max(c.spokenDur + 450, minRead)
            if (nextAt != null) dur = min(dur, max(nextAt - at - 60, 700L))
            dur = min(dur, 7000L)
            val lateBy = at - c.spokenAt
            ui.postDelayed({ if (!closed && !sync.showing && !sync.inBreak) { Log.i("TJSYNC", "live late=$lateBy dur=$dur ${c.text.take(40)}"); overlay?.show(c.text, dur) } }, max(0L, at - now))
        }
    }

    /** Called by ScreenTextWatcher when a letter / message is shown on purpose. */
    fun onScreenText(text: String) {
        if (closed || SystemClock.elapsedRealtime() < pausedUntil) return
        pool.execute {
            try {
                val tr = ai.translateScreen(text, target, Config.CHAT_MODEL)
                if (tr.isBlank() || tr == "-" || closed) return@execute
                val shown = "«" + tr + "»"
                val dur = min(9000L, max(3500L, 1200L + shown.length * 55L))
                if (!sync.showing && !sync.inBreak) overlay?.show(shown, dur)
            } catch (e: Exception) { onError(e) }
        }
    }

    private fun onError(e: Exception) {
        Log.w("Tarjuman", "request failed", e)
        val now = SystemClock.elapsedRealtime()
        // busy / limit: slow down silently, never bother the viewer with it
        if (e is HttpError && (e.code == 429 || e.code >= 500)) {
            pausedUntil = now + e.retryAfterSec * 1000L
            return
        }
        val msg = when {
            e is HttpError && (e.code == 401 || e.code == 403) -> "تعذّر تشغيل الترجمة — حدّث التطبيق"
            e is IOException && e !is HttpError -> "تحقق من اتصال الإنترنت"
            else -> null
        } ?: return
        if (now - lastErrorFlash > 120000) {
            lastErrorFlash = now
            overlay?.flash(msg, 3000)
        }
    }

    fun close() {
        closed = true
        sync.close()
        ui.removeCallbacksAndMessages(null)
        pool.shutdownNow()
        overlay?.hideSubtitle()
    }
}
