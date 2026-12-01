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
            val meta = JSONObject(text("https://v3-cinemeta.strem.io/meta/$type/$imdb.json") ?: return)
                .optJSONObject("meta") ?: return
            val name = meta.optString("name").ifBlank { fallbackName.substringBefore(" S") }
            val rating = meta.optString("imdbRating").takeIf { it.isNotBlank() && it != "0" }
            val year = meta.optString("releaseInfo").ifBlank { meta.optString("year") }.takeIf { it.isNotBlank() }
            val genres = meta.optJSONArray("genres")?.let { a ->
                (0 until minOf(2, a.length())).joinToString(" · ") { a.optString(it) }
            }?.takeIf { it.isNotBlank() }
            val line = listOfNotNull(rating?.let { "★ $it IMDb" }, year, genres).joinToString("   ")
            val bmp = meta.optString("poster").takeIf { it.startsWith("http") }?.let { image(it) }
            sink.card(bmp, name, line, 8000)
            android.util.Log.i("TJSYNC", "poster shown: $name ${if (bmp == null) "(no image)" else ""}")
        } catch (e: Exception) { android.util.Log.w("TJSYNC", "poster failed for $id: ${e.message}") }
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
