package com.tarjuman.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * "What is on now?" for satellite channels, the way the receiver itself shows it:
 * after every zap the receiver puts up its channel banner (channel, programme on now, times).
 * Through the shell (see [AdbLocal]) Tarjuman takes a picture of that banner, reads it once
 * (channel, title, season, episode, kind), finds the work on IMDb and shows its poster at once -
 * also for series that no subtitle site knows (Turkish series for example).
 * The recognised work is handed on ([onWork]) so ready subtitles can lock onto it faster.
 */
class NowPlaying(
    ctx: Context,
    private val sink: SubSink?,
    private val onZap: (() -> Unit)? = null,
    private val onWork: (imdb: String, title: String, season: Int, episode: Int) -> Unit,
) {
    private val app = ctx.applicationContext
    private val ai = AiClient(Prefs.apiKey(app))
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var lastKey = ""
    @Volatile private var lastLookAt = 0L

    /** the receiver announces playback changes (zap, new channel) with this broadcast */
    private val zap = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { onZap?.invoke(); schedule(1400) }
    }

    fun start() {
        val f = IntentFilter("com.dvb.video.state")
        try {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(zap, f, Context.RECEIVER_EXPORTED)
            else app.registerReceiver(zap, f)
        } catch (e: Exception) { Log.w(TAG, "zap receiver", e) }
        // translation just started: show the banner once (Info) and read what is on
        io.execute { AdbLocal.run(app, "input keyevent 165") }
        schedule(1600)
    }

    private val look = Runnable { io.execute { try { lookNow() } catch (e: Exception) { Log.w(TAG, "look", e) } } }

    private fun schedule(ms: Long) {
        if (closed) return
        ui.removeCallbacks(look); ui.postDelayed(look, ms)
    }

    private fun lookNow() {
        val now = SystemClock.elapsedRealtime()
        if (closed || now - lastLookAt < 4000) return
        lastLookAt = now
        val png = AdbLocal.run(app, "screencap -p") ?: run { Log.i(TAG, "no shell: banner not read"); return }
        val shot = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return
        val jpeg = bannerJpeg(shot) ?: return
        val b = ai.readBanner(jpeg, Config.CHAT_MODEL) ?: run { Log.i(TAG, "no banner on screen"); return }
        fun s(k: String) = b.optString(k).trim().takeUnless { it.equals("null", true) } ?: ""
        val channel = s("channel")
        var title = s("title")
        var season = b.optInt("season", 0); var episode = b.optInt("episode", 0)
        var kind = s("kind")
        Log.i(TAG, "banner: channel=\"$channel\" now=\"${s("now")}\" title=\"$title\" S$season E$episode kind=$kind")
        // no programme in the banner (IPTV channel, satellite channel without guide): free online guide
        if (title.length < 2 && channel.isNotBlank()) {
            EpgOnline.now(channel, s("country"))?.let { p ->
                title = p.title; kind = p.kind; season = p.season; episode = p.episode
            }
        }
        val key = "$channel|$title|$season|$episode"
        if (key == lastKey) return
        lastKey = key
        // news, sport, talk shows: no poster ("any" = the guide gives no category: let IMDb decide)
        if (title.length < 2 || kind !in setOf("film", "series", "kids", "any")) return
        val hit = imdb(title, kind, b.optInt("year", 0)) ?: run { Log.i(TAG, "\"$title\" not found on IMDb"); return }
        Log.i(TAG, "now playing: ${hit.title} (${hit.id})")
        val info = listOfNotNull(
            hit.year.takeIf { it > 0 }?.toString(),
            if (kind == "series" && (season > 0 || episode > 0))
                listOfNotNull(season.takeIf { it > 0 }?.let { "الموسم $it" }, episode.takeIf { it > 0 }?.let { "الحلقة $it" }).joinToString(" · ")
            else null,
            channel.takeIf { it.isNotBlank() },
        ).filter { it.isNotBlank() }.joinToString("   ")
        Poster.card(sink, hit.id + if (episode > 0) ":$season:$episode" else "", hit.title, info, hit.image)
        onWork(hit.id, hit.title, season, episode)
    }

    /** bottom 30 % of the screen as a JPEG (where the banner is), or null if it is black */
    private fun bannerJpeg(shot: Bitmap): ByteArray? {
        val top = (shot.height * 0.70).toInt()
        val crop = Bitmap.createBitmap(shot, 0, top, shot.width, shot.height - top)
        var sum = 0L; var n = 0
        for (y in 0 until crop.height step maxOf(1, crop.height / 16)) for (x in 0 until crop.width step maxOf(1, crop.width / 48)) {
            val p = crop.getPixel(x, y); sum += ((p shr 16) and 0xff) + ((p shr 8) and 0xff) + (p and 0xff); n++
        }
        if (n == 0 || sum / (3 * n) < 6) return null
        val w = 1280; val h = maxOf(1, crop.height * w / crop.width)
        val small = Bitmap.createScaledBitmap(crop, w, h, true)
        return java.io.ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    private class Hit(val id: String, val title: String, val year: Int, val image: String?)

    /** IMDb's own search box: finds Turkish / Arabic / any title, with its poster */
    private fun imdb(title: String, kind: String, year: Int): Hit? {
        val q = URLEncoder.encode(title.lowercase(), "UTF-8").replace("+", "%20")
        val text = get("https://v3.sg.media-imdb.com/suggestion/x/$q.json") ?: return null
        val list = JSONObject(text).optJSONArray("d") ?: return null
        val items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.filter { it.optString("id").startsWith("tt") }
        val want = when (kind) {
            "film" -> setOf("movie", "tvMovie")
            "any" -> setOf("movie", "tvMovie", "tvSeries", "tvMiniSeries")
            else -> setOf("tvSeries", "tvMiniSeries")
        }
        val best = items.firstOrNull { it.optString("qid") in want && (year == 0 || it.optInt("y") == year) }
            ?: items.firstOrNull { it.optString("qid") in want } ?: items.firstOrNull() ?: return null
        return Hit(best.optString("id"), best.optString("l"), best.optInt("y", 0),
            best.optJSONObject("i")?.optString("imageUrl")?.takeIf { it.startsWith("http") })
    }

    private fun get(u: String): String? = try {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 Tarjuman/1.0")
        if (c.responseCode == 200) c.inputStream.bufferedReader().use { it.readText() } else null
    } catch (_: Exception) { null }

    fun close() {
        closed = true
        ui.removeCallbacks(look)
        try { app.unregisterReceiver(zap) } catch (_: Exception) { }
        io.shutdownNow()
    }

    private companion object { const val TAG = "TJSYNC" }
}
