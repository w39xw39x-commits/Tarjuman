package com.tarjuman.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** When a film / series is recognised, shows its poster, name and rating for a few seconds. */
object Poster {
    @Volatile private var lastId = ""
    @Volatile private var lastAt = 0L

    /**
     * Shown every time a film / series is recognised - also when zapping back to it later.
     * Only the same title again within a minute is skipped (it is still on screen / just seen).
     */
    fun show(sink: SubSink?, id: String, fallbackName: String) {
        val imdb = id.substringBefore(':')
        val now = android.os.SystemClock.elapsedRealtime()
        if (sink == null || !imdb.startsWith("tt")) return
        if (id == lastId && now - lastAt < 60000) return
        lastId = id; lastAt = now
        val type = if (id.contains(':')) "series" else "movie"
        try {
            val meta = text("https://v3-cinemeta.strem.io/meta/$type/$imdb.json")
                ?.let { runCatching { JSONObject(it).optJSONObject("meta") }.getOrNull() }
            if (meta != null) {
                val name = meta.optString("name").ifBlank { fallbackName.substringBefore(" S") }
                val rating = meta.optString("imdbRating").takeIf { it.isNotBlank() && it != "0" }
                val year = meta.optString("releaseInfo").ifBlank { meta.optString("year") }.takeIf { it.isNotBlank() }
                val genres = meta.optJSONArray("genres")?.let { a ->
                    (0 until minOf(2, a.length())).joinToString(" · ") { a.optString(it) }
                }?.takeIf { it.isNotBlank() }
                val line = listOfNotNull(rating?.let { "★ $it IMDb" }, year, genres).joinToString("   ")
                val posterUrl = meta.optString("poster").takeIf { it.startsWith("http") } ?: imdbPosterUrl(imdb)
                val bmp = posterUrl?.let { image(it) }
                sink.card(bmp, name, line, 8000)
                android.util.Log.i("TJSYNC", "poster shown (cinemeta): $name ${if (bmp == null) "(no image)" else ""}")
                return
            }
            // Fallback: IMDb suggestion API (essential for Turkish / Italian / Swedish series not on Cinemeta)
            val fallback = imdbMeta(imdb)
            if (fallback != null) {
                val bmp = fallback.third?.let { image(it) }
                sink.card(bmp, fallback.first.ifBlank { fallbackName }, fallback.second, 8000)
                android.util.Log.i("TJSYNC", "poster shown (imdb fallback): ${fallback.first} ${if (bmp == null) "(no image)" else ""}")
            }
        } catch (e: Exception) { android.util.Log.w("TJSYNC", "poster failed for $id: ${e.message}") }
    }

    /** Looks up a title/year/poster from IMDb suggestion API by IMDb ID (tt...) */
    private fun imdbMeta(imdb: String): Triple<String, String, String?>? {
        return try {
            val j = JSONObject(text("https://v3.sg.media-imdb.com/suggestion/x/$imdb.json") ?: "{}")
            val d = j.optJSONArray("d")?.optJSONObject(0) ?: return null
            val name = d.optString("l")
            val year = d.optInt("y", 0).takeIf { it > 0 }?.toString().orEmpty()
            val img = d.optJSONObject("i")?.optString("imageUrl")
                ?.takeIf { it.startsWith("http") }
                ?.replace(Regex("""\._V1_.*\.jpg$"""), "._V1_QL75_UX300_.jpg")
            Triple(name, year, img)
        } catch (_: Exception) { null }
    }

    private fun imdbPosterUrl(imdb: String): String? = imdbMeta(imdb)?.third

    /** Direct IMDb title search -> (imdbId, title, year, posterUrl), shared by NowPlaying & PlayerActivity. */
    fun searchImdb(title: String, kind: String, year: Int = 0): Pair<String, Triple<String, Int, String?>>? {
        return try {
            val q = java.net.URLEncoder.encode(title.lowercase(), "UTF-8").replace("+", "%20")
            val raw = text("https://v3.sg.media-imdb.com/suggestion/x/$q.json") ?: return null
            val list = JSONObject(raw).optJSONArray("d") ?: return null
            val items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                .filter { it.optString("id").startsWith("tt") }
            val want = when (kind) {
                "film" -> setOf("movie", "tvMovie")
                "any" -> setOf("movie", "tvMovie", "tvSeries", "tvMiniSeries")
                else -> setOf("tvSeries", "tvMiniSeries")
            }
            val best = items.firstOrNull { it.optString("qid") in want && (year == 0 || it.optInt("y") == year) }
                ?: items.firstOrNull { it.optString("qid") in want } ?: items.firstOrNull() ?: return null
            val img = best.optJSONObject("i")?.optString("imageUrl")?.takeIf { it.startsWith("http") }
            best.optString("id") to Triple(best.optString("l"), best.optInt("y", 0), img)
        } catch (_: Exception) { null }
    }

    /**
     * Card from details already known (receiver banner + IMDb search): no extra lookup.
     * Shares the "not the same title twice within a minute" rule with [show].
     */
    fun card(sink: SubSink?, id: String, title: String, info: String, imageUrl: String?) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (sink == null) return
        if (id == lastId && now - lastAt < 60000) return
        lastId = id; lastAt = now
        // IMDb serves posters at full size; ask for a small one
        val small = imageUrl?.replace(Regex("""\._V1_.*\.jpg$"""), "._V1_QL75_UX300_.jpg")
        val bmp = small?.let { image(it) }
        sink.card(bmp, title, info, 8000)
        android.util.Log.i("TJSYNC", "poster shown: $title ${if (bmp == null) "(no image)" else ""}")
    }

    private fun open(u: String): HttpURLConnection = (URL(u).openConnection() as HttpURLConnection).apply {
        connectTimeout = 6000; readTimeout = 8000; instanceFollowRedirects = true
        setRequestProperty("User-Agent", "Tarjuman/1.0")
    }

    private fun text(u: String): String? = try {
        val c = open(u); if (c.responseCode != 200) null else c.inputStream.bufferedReader().use { it.readText() }
    } catch (_: Exception) { null }

    private fun image(u: String): Bitmap? = try {
        val c = open(u)
        if (c.responseCode != 200) null else c.inputStream.use { s ->
            val o = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            BitmapFactory.decodeStream(s, null, o)
        }
    } catch (_: Exception) { null }
}
