package com.tarjuman.tv

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HttpError(val code: Int, val retryAfterSec: Int, msg: String) : IOException("HTTP $code: $msg")

/** One spoken sentence inside a chunk: original text, its translation and timing (ms from chunk start). */
data class SttSeg(val text: String, val translated: String, val startMs: Long, val endMs: Long)
data class Stt(val segs: List<SttSeg>, val language: String, val ad: Boolean = false) {
    val text: String get() = segs.joinToString(" ") { it.text }
}

/**
 * Google Gemini (free tier). It listens to the audio directly and returns the
 * translated, timed sentences in ONE request, so the delay is lower than STT + translation.
 */
class AiClient(private val key: String) {
    companion object {
        const val FALLBACK = "gemini-flash-lite-latest"
        /** Full 2026 Gemini model pool: each model has its own free quota & rotates seamlessly */
        private val CHAIN = listOf(
            "gemini-flash-lite-latest",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-2.5-flash-lite",
            "gemini-flash-latest",
            "gemini-3.8-flash",
            "gemini-3.5-flash",
            "gemini-2.5-flash",
        )
        private val coolUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val keyIdx = java.util.concurrent.atomic.AtomicInteger(0)
        private val LATEX = Regex("""\\?b?egin\{[^}]*\}|\\?end\{[^}]*\}|\{[a-z]+\}""")
        /** HTML entities the model sometimes leaks ("&nbsp;", or a cut "bsp;") */
        private val ENTITY = Regex("""&?(?:nbsp|amp|quot|lt|gt|#\d+);|(?<!\p{L})bsp;""")
        private val SPACES = Regex("""\s+""")
    }
    private val base = "https://generativelanguage.googleapis.com/v1beta/models/"
    @Volatile private var thinkingOff = true // cuts Gemini 2.5 latency in half (auto-falls back on 400)

    /** Audio chunk -> timed sentences, already translated into the target language. */
    fun listen(wav: ByteArray, model: String, target: Lang, sourceHint: String?, history: List<String>): Stt {
        val style = if (target.code == "ar")
            "clear, natural Modern Standard Arabic exactly like professional Arabic TV/cinema subtitles"
        else "natural, fluent ${target.english} subtitles"
        val prompt = buildString {
            append("You are a professional live subtitler for TV movies and series. ")
            append("Listen to this short audio clip from a TV channel.\n")
            if (sourceHint != null) append("The dialogue language is most likely: $sourceHint.\n")
            append("1) Transcribe ONLY the spoken dialogue accurately. Completely ignore music, song lyrics, singing, instrumental intros, sound effects, laughter and background noise.\n")
            append("2) Split into crisp subtitle sentences with ACCURATE start and end times in seconds (to 0.1s) matching the exact moment each sentence begins and ends in this clip.\n")
            append("3) Translate EVERY spoken sentence faithfully into $style. Keep proper names natural. Max ~42 characters per row, at most 2 rows. Never skip a sentence.\n")
            append("4) If consecutive sentences are spoken by DIFFERENT people (question/answer, reply), start each of those translations with \"- \".\n")
            append("5) Set \"ad\":true ONLY if you are 100% certain this clip is a commercial advert, channel promo, or sponsor spot (product/brand sale, price, discount offer, phone number, website URL, 'coming up next'). ")
            append("Drama/film dialogue (even short phrases mentioning years, numbers, places or names), nature/wildlife documentary narration (like Love Nature or Nat Geo), sports commentary, news anchors, reporters, interviews, and presenters MUST ALWAYS be \"ad\":false. When in any doubt, use \"ad\":false.\n")
            append("If there is no speech, return an empty list. Never invent words.\n")
            if (history.isNotEmpty()) {
                append("Previous subtitle lines for context only (do not repeat them):\n")
                history.forEach { append("- ").append(it).append('\n') }
            }
            append("Return JSON: {\"lang\":\"<ISO 639-1 of the speech>\",\"ad\":false,\"lines\":[{\"start\":0.0,\"end\":1.5,\"src\":\"original\",\"tr\":\"translation\"}]}")
        }
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "audio/wav")
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
            .put(JSONObject().put("text", prompt))
        val json = generate(model, parts, 0.2)
        val out = ArrayList<SttSeg>()
        val lines = json.optJSONArray("lines") ?: JSONArray()
        for (i in 0 until lines.length()) {
            val o = lines.optJSONObject(i) ?: continue
            val src = Filters.clean(o.optString("src")) ?: continue
            val tr = o.optString("tr").replace(LATEX, "").replace(ENTITY, " ").replace(SPACES, " ").trim().trim('"', '«', '»', '“', '”').trim()
            if (tr.isEmpty()) continue
            val s = (o.optDouble("start", 0.0) * 1000).toLong().coerceAtLeast(0)
            val e = (o.optDouble("end", 0.0) * 1000).toLong().coerceAtLeast(s + 300)
            out.add(SttSeg(src, tr, s, e))
        }
        val lang = json.optString("lang", "")
        // the model sometimes hands back the original sentence instead of a translation (seen on a
        // Turkish series): translate exactly those again in one batch; a line still untranslated is dropped
        val bad = out.indices.filter { notTranslated(out[it], target, lang) }
        if (bad.isNotEmpty()) {
            val again = try { translateLines(bad.map { out[it].text }, target, FALLBACK) } catch (_: Exception) { emptyList() }
            bad.forEachIndexed { k, i ->
                val t = again.getOrNull(k)?.trim().orEmpty()
                out[i] = out[i].copy(translated = t)
            }
            out.removeAll { notTranslated(it, target, lang) }
        }
        return Stt(out, lang, json.optBoolean("ad", false))
    }

    /**
     * Is this "translation" really untranslated?
     * Carefully allows news/tech proper nouns & acronyms (e.g. "مراسل BBC News في NATO")
     * so BBC News lines are NEVER falsely deleted!
     */
    private fun notTranslated(s: SttSeg, target: Lang, spoken: String): Boolean {
        if (s.translated.isBlank()) return true
        val arabicScript = target.code in setOf("ar", "fa", "ur")
        if (spoken == target.code && (!arabicScript || s.text.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.ARABIC } * 2 >= s.text.count { it.isLetter() })) return false
        if (s.translated.equals(s.text, ignoreCase = true)) return true
        if (arabicScript) {
            val letters = s.translated.count { it.isLetter() }
            val arabic = s.translated.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.ARABIC }
            // Keep if there are at least 3 Arabic letters (handles mixed lines with BBC/NATO/names)
            return letters > 0 && arabic < 3 && arabic * 2 < letters
        }
        return false
    }

    /** Several subtitle lines at once (for subtitle files in another language), kept 1:1. */
    fun translateLines(lines: List<String>, target: Lang, model: String): List<String> {
        val style = if (target.code == "ar")
            "clear, natural Modern Standard Arabic exactly like professional Arabic TV/cinema subtitles"
        else "natural, fluent ${target.english} subtitles"
        val prompt = buildString {
            append("Translate each numbered subtitle line of a movie/series into $style. ")
            append("Keep names as they sound, keep dialogue dashes, keep each line short. ")
            append("Return JSON {\"lines\":[...]} with exactly ${lines.size} strings, string i = translation of line i.\n\n")
            lines.forEachIndexed { i, l -> append(i + 1).append(". ").append(l.replace('\n', ' ')).append('\n') }
        }
        val json = generate(model, JSONArray().put(JSONObject().put("text", prompt)), 0.2)
        val arr = json.optJSONArray("lines") ?: return emptyList()
        val out = (0 until arr.length()).map { arr.optString(it).trim() }
        return if (out.size == lines.size) out else emptyList()
    }

    /**
     * Bottom part of a TV frame (JPEG): are dialogue subtitles burned into the picture, and in
     * which language? Returns the ISO 639-1 code, "" for none, or null when unsure / failed.
     */
    fun burnedSubs(jpeg: ByteArray, model: String): String? {
        val prompt = "This is the bottom part of one TV frame. Are there SUBTITLES burned into the picture " +
            "(one or two lines of spoken dialogue, usually white text near the bottom centre)? " +
            "Ignore channel logos, news tickers, scrolling bands, captions naming a place or a person, credits and adverts. " +
            "Return JSON: {\"subs\":true|false,\"lang\":\"<ISO 639-1 of the subtitle text, or empty>\"}"
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))))
            .put(JSONObject().put("text", prompt))
        val json = generate(model, parts, 0.0)
        if (!json.has("subs")) return null
        return if (json.optBoolean("subs", false)) json.optString("lang", "").lowercase().take(2) else ""
    }

    /**
     * The receiver's channel banner (JPEG of the bottom of the screen, shown after a zap):
     * which channel, and which film / series is on now. Null when no banner is visible.
     */
    fun readBanner(jpeg: ByteArray, model: String): JSONObject? {
        val prompt = "This image is the bottom of a TV screen. If it shows a satellite receiver's channel INFO BANNER " +
            "(channel number and name, the programme on now with its times, the next programme), read it. " +
            "Return JSON: {\"banner\":true|false,\"channel\":\"channel name\",\"now\":\"current programme exactly as written\"," +
            "\"title\":\"only the film or series name, without episode / season / part words, in its ORIGINAL language and spelling if you know it (e.g. a Turkish series in Turkish)\"," +
            "\"year\":0,\"season\":0,\"episode\":0,\"kind\":\"film|series|news|sport|kids|music|talk|other\"," +
            "\"country\":\"ISO 3166 code of the channel's country if you can tell (e.g. TR for a Turkish channel), else empty\"}. " +
            "Use empty strings (never null) for anything not shown. " +
            "Episode words: Bölüm, Episode, Ep., الحلقة, Folge, Capítulo... If there is no such banner, return {\"banner\":false}."
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))))
            .put(JSONObject().put("text", prompt))
        val json = generate(model, parts, 0.0)
        return if (json.optBoolean("banner", false)) json else null
    }

    /** Text the camera shows (letter, note, phone message). */
    fun translateScreen(text: String, target: Lang, model: String): String {
        val prompt = "This text appears ON SCREEN on a TV channel: a caption naming a place, town, landmark or person, " +
            "a letter, note or sign the camera focuses on, or a phone message received by a character. Never news tickers. Translate it into ${target.english}, faithful and concise, " +
            "keeping message line breaks, max 3 short lines. If it is not meaningful readable text " +
            "(UI garbage, credits, logos, advertising) return an empty translation.\n" +
            "Return JSON: {\"tr\":\"...\"}\n\nText:\n$text"
        val json = generate(model, JSONArray().put(JSONObject().put("text", prompt)), 0.1)
        return json.optString("tr", "").trim()
    }

    /** Opens the TLS connection early so the first subtitle is not slowed by the handshake. */
    fun warmUp() {
        try {
            val c = URL("${base}gemini-flash-lite-latest?key=$key").openConnection() as HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 6000
            c.inputStream.use { it.readBytes() }
        } catch (_: Exception) { }
    }

    private fun generate(model: String, parts: JSONArray, temperature: Double): JSONObject {
        val cfg = JSONObject()
            .put("temperature", temperature)
            .put("responseMimeType", "application/json")
            .put("maxOutputTokens", 4096)
        if (thinkingOff) cfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0)) // fastest answers
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", cfg)
        // Pick the first healthy model not currently in cooldown (avoids wasting 1-2 s hitting 429/503 again)
        val nowMs = System.currentTimeMillis()
        val ordered = ArrayList<String>(CHAIN.size + 1)
        if ((coolUntil[model] ?: 0L) <= nowMs) ordered.add(model)
        for (m in CHAIN) if (m != model && (coolUntil[m] ?: 0L) <= nowMs) ordered.add(m)
        if (ordered.isEmpty()) ordered.add(model)

        var text: String? = null
        var lastErr: Exception? = null
        for (m in ordered) {
            try {
                text = post(m, body)
                break
            } catch (e: HttpError) {
                if (e.code == 400 && thinkingOff) {
                    thinkingOff = false
                    cfg.remove("thinkingConfig")
                    try { text = post(m, body); break } catch (x: Exception) { lastErr = x; continue }
                }
                if (e.code == 503 || e.code == 404 || e.code == 429) {
                    coolUntil[m] = System.currentTimeMillis() + (if (e.code == 404) 3600_000L else e.retryAfterSec * 1000L + 15_000L)
                    lastErr = e
                    continue
                }
                throw e
            }
        }
        val resText = text ?: throw (lastErr ?: HttpError(429, 3, "all models busy"))
        val res = JSONObject(resText)
        val cand = res.optJSONArray("candidates")?.optJSONObject(0) ?: return JSONObject()
        val sb = StringBuilder()
        val ps = cand.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        for (i in 0 until ps.length()) sb.append(ps.optJSONObject(i)?.optString("text") ?: "")
        val raw = sb.toString().trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            val a = raw.indexOf('{'); val b = raw.lastIndexOf('}')
            if (a >= 0 && b > a) {
                try { JSONObject(raw.substring(a, b + 1)) } catch (ex: Exception) {
                    android.util.Log.w("TJSYNC", "bad json from $model: ${raw.take(120)}")
                    JSONObject()
                }
            } else {
                if (raw.isNotEmpty()) android.util.Log.w("TJSYNC", "empty/non-json from $model: ${raw.take(120)}")
                JSONObject()
            }
        }
    }

    /** several keys (comma separated), each with its own free quota: when one is used up the next one answers */
    private val keys = key.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(key) }

    private fun post(model: String, body: JSONObject): String {
        var last: Exception? = null
        for (n in keys.indices) {
            val i = (keyIdx.get() + n) % keys.size
            for (attempt in 0..1) {
                try {
                    val r = postWith(keys[i], model, body)
                    if (n > 0) keyIdx.set(i)
                    return r
                } catch (e: HttpError) {
                    if (e.code != 429 && e.code != 403 && e.code != 401) throw e
                    last = e
                    break // switch key on auth/quota error
                } catch (e: IOException) {
                    last = e
                    if (attempt == 0) try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                }
            }
        }
        throw last ?: HttpError(429, 4, "quota")
    }

    private fun postWith(apiKey: String, model: String, body: JSONObject): String {
        val c = URL("$base$model:generateContent").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 8000
        c.readTimeout = 30000 // the service is sometimes slow: the player waits for the text instead of losing it
        c.setRequestProperty("x-goog-api-key", apiKey)
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code !in 200..299) {
                val ra = c.getHeaderField("retry-after")?.toDoubleOrNull()?.toInt() ?: if (code == 429) 15 else 6
                val err = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw HttpError(code, ra.coerceIn(1, 60), err.take(300))
            }
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: IOException) {
            c.disconnect(); throw e
        }
    }
}

object Wav {
    fun encode(pcm: ShortArray, rate: Int = 16000): ByteArray {
        val dataLen = pcm.size * 2
        val b = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(dataLen)
        for (s in pcm) b.putShort(s)
        return b.array()
    }
}

object Filters {
    private val bad = listOf(
        "thank you for watching", "thanks for watching", "please subscribe", "subscribe to",
        "amara.org", "subtitles by", "translated by", "captions by", "transcribed by",
        "ترجمة نانسي", "اشتركوا", "اشترك في القناة", "شكرا للمشاهدة", "شكراً للمشاهدة",
        "시청해주셔서", "ご視聴", "продолжение следует", "sous-titres",
    )
    private val bracket = Regex("""\[[^\]]*]|\([^)]*\)|\*[^*]*\*""")
    private val notes = Regex("[♪♫🎵🎶]+")
    private val spaces = Regex("\\s+")

    fun clean(t: String): String? {
        val s = t.replace(bracket, " ").replace(notes, " ").replace(spaces, " ").trim()
        if (s.length < 2) return null
        if (s.none { it.isLetter() }) return null
        val low = s.lowercase()
        if (bad.any { low.contains(it) }) return null
        val words = low.split(' ')
        if (words.size >= 6 && words.toSet().size * 4 <= words.size) return null // looped output
        return s
    }
}
