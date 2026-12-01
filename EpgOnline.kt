package com.tarjuman.tv

import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Free online TV guides (epgshare01.online, XMLTV per country) for channels whose own guide is
 * empty (IPTV channels, satellite channels without EPG). A channel is only matched when its
 * name is EXACTLY the guide's name once quality/source words are removed ("ATV HD" = "ATV",
 * but "ATV AVRUPA" is not "ATV"): a wrong poster is worse than none.
 */
object EpgOnline {
    private const val TAG = "TJSYNC"
    private const val BASE = "https://epgshare01.online/epgshare01/"

    class Prog(val title: String, val kind: String, val season: Int, val episode: Int, val stopMs: Long)

    private val cache = HashMap<String, Pair<Long, Prog?>>()      // channel -> (valid until, programme)
    @Volatile private var files: List<String>? = null

    /** quality / source / country words that do not change which channel it is */
    private val noise = Regex("""(?i)\b(hd|fhd|uhd|sd|4k|8k|hevc|h265|sat|tv\s*hd|backup|raw|live|\d{3,4}p)\b""")
    private val prefix = Regex("""^\s*([A-Za-z]{2,3})\s*[:|\-]\s*""")

    fun norm(name: String): String = name.replace(prefix, "").lowercase(Locale.ROOT)
        .replace(Regex("""[|:._\-()\[\]]"""), " ").replace(noise, " ").replace(Regex("""\s+"""), " ").trim()

    /** "TR: ATV AVRUPA SAT" -> TR */
    fun countryOf(name: String): String = prefix.find(name)?.groupValues?.get(1)?.uppercase(Locale.ROOT) ?: ""

    /** What is on [channel] now, or null (unknown country, no exact channel, nothing airing). */
    fun now(channel: String, country: String): Prog? {
        val cc = country.uppercase(Locale.ROOT).ifBlank { countryOf(channel) }
        val want = norm(channel)
        if (cc.length != 2 || want.isBlank()) return null
        val t = System.currentTimeMillis()
        synchronized(cache) { cache[want]?.let { if (t < it.first) return it.second } }
        var found: Prog? = null
        for (f in countryFiles(cc)) {
            found = try { scan(BASE + f, want, t) } catch (e: Exception) { Log.w(TAG, "guide $f: ${e.message}"); null }
            if (found != null) break
        }
        Log.i(TAG, "online guide ($cc) for \"$channel\": ${found?.title ?: "no exact channel / nothing now"}")
        // remember until the programme ends (or 20 min when nothing was found)
        synchronized(cache) { cache[want] = (found?.stopMs?.coerceAtMost(t + 3 * 3600_000L) ?: (t + 20 * 60_000L)) to found }
        return found
    }

    /** epg_ripper_TR1.xml.gz, epg_ripper_TR3.xml.gz ... for a country */
    private fun countryFiles(cc: String): List<String> {
        val all = files ?: run {
            val html = text(BASE) ?: return emptyList()
            Regex("""epg_ripper_[A-Z0-9_]+\.xml\.gz""").findAll(html).map { it.value }.distinct().toList().also { files = it }
        }
        return all.filter { Regex("""^epg_ripper_${cc}\d*\.xml\.gz$""").matches(it) }
    }

    private val time = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun parseTime(s: String): Long = try { time.parse(s.trim())?.time ?: 0L } catch (_: Exception) {
        try { SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(s.take(14))?.time ?: 0L } catch (_: Exception) { 0L }
    }

    /** One streaming pass over a guide: find the channel id by exact name, then the programme airing at [t]. */
    private fun scan(url: String, want: String, t: Long): Prog? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "Tarjuman/1.0")
        if (c.responseCode != 200) return null
        GZIPInputStream(c.inputStream.buffered(64 * 1024)).use { input ->
            val p = Xml.newPullParser()
            p.setInput(input, "UTF-8")
            var id: String? = null
            var curChannel = ""
            var inProg = false; var progOk = false; var start = 0L; var stop = 0L
            var title = ""; val cats = ArrayList<String>(); var epNum = ""
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) when (p.name) {
                    "channel" -> curChannel = p.getAttributeValue(null, "id") ?: ""
                    "display-name" -> if (id == null && !inProg) {
                        val n = p.nextText()
                        if (norm(n) == want || norm(curChannel.substringBeforeLast('.')) == want) id = curChannel
                    }
                    "programme" -> {
                        if (id == null) return null                     // channels come first: not in this file
                        inProg = true
                        progOk = p.getAttributeValue(null, "channel") == id
                        start = parseTime(p.getAttributeValue(null, "start") ?: "")
                        stop = parseTime(p.getAttributeValue(null, "stop") ?: "")
                        progOk = progOk && start <= t && t < stop
                        title = ""; cats.clear(); epNum = ""
                    }
                    "title" -> if (inProg && progOk && title.isEmpty()) title = p.nextText().trim()
                    "category" -> if (inProg && progOk) cats.add(p.nextText().trim().lowercase(Locale.ROOT))
                    "episode-num" -> if (inProg && progOk) epNum = p.nextText().trim()
                } else if (ev == XmlPullParser.END_TAG && p.name == "programme") {
                    if (progOk && title.isNotEmpty()) return toProg(title, cats, epNum, stop)
                    inProg = false
                }
                ev = p.next()
            }
        }
        return null
    }

    private fun toProg(rawTitle: String, cats: List<String>, epNum: String, stop: Long): Prog {
        val c = cats.joinToString(" ")
        val kind = when {
            Regex("film|movie|sinema|cinema|فيلم").containsMatchIn(c) -> "film"
            Regex("dizi|series|serie|drama|soap|مسلسل").containsMatchIn(c) -> "series"
            Regex("haber|news|أخبار").containsMatchIn(c) -> "news"
            Regex("spor|sport|رياض").containsMatchIn(c) -> "sport"
            Regex("çocuk|kids|child|anim|cartoon|أطفال").containsMatchIn(c) -> "kids"
            c.isBlank() -> "any"
            else -> "other"
        }
        // xmltv_ns "0.11.0/1" = season 1, episode 12 (zero based); "S01E12" / "12. Bölüm" in the title
        var season = 0; var episode = 0
        Regex("""^\s*(\d+)\s*\.\s*(\d+)""").find(epNum)?.let { season = it.groupValues[1].toInt() + 1; episode = it.groupValues[2].toInt() + 1 }
        Regex("""(?i)s(\d{1,2})\s*e(\d{1,4})""").find(epNum + " " + rawTitle)?.let { season = it.groupValues[1].toInt(); episode = it.groupValues[2].toInt() }
        Regex("""(?i)(\d{1,4})\s*\.?\s*(bölüm|bolum|episode|ep\.?|الحلقة)""").find(rawTitle)?.let { if (episode == 0) episode = it.groupValues[1].toInt() }
        val title = rawTitle.replace(Regex("""(?i)\s*[-–(:]?\s*(\d{1,4}\s*\.?\s*(bölüm|bolum)|s\d{1,2}\s*e\d{1,4}|(episode|ep\.?|الحلقة)\s*\d{1,4}).*$"""), "").trim()
        return Prog(title.ifBlank { rawTitle }, kind, season, episode, stop)
    }

    private fun text(u: String): String? = try {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "Tarjuman/1.0")
        if (c.responseCode == 200) c.inputStream.bufferedReader().use { it.readText() } else null
    } catch (_: Exception) { null }
}
