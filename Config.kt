package com.tarjuman.tv

import android.content.Context
import android.view.KeyEvent

data class Lang(val code: String, val label: String, val english: String)

/** Speed/accuracy presets. Shorter segments = less delay, longer = more context and accuracy. */
data class Mode(
    val label: String,
    val minMs: Int,
    val maxMs: Int,
    val silenceMs: Int,
    val sttModel: String,
)

object Config {
    val TARGETS = listOf(
        Lang("ar", "العربية", "Arabic"),
        Lang("en", "English", "English"),
        Lang("fr", "Français", "French"),
        Lang("tr", "Türkçe", "Turkish"),
        Lang("es", "Español", "Spanish"),
        Lang("de", "Deutsch", "German"),
        Lang("ur", "اردو", "Urdu"),
        Lang("fa", "فارسی", "Persian"),
        Lang("hi", "हिन्दी", "Hindi"),
        Lang("id", "Indonesia", "Indonesian"),
        Lang("ru", "Русский", "Russian"),
    )

    val SOURCES = listOf(
        Lang("auto", "تلقائي (أي لغة)", "auto"),
        Lang("en", "إنجليزي", "English"),
        Lang("tr", "تركي", "Turkish"),
        Lang("sv", "سويدي", "Swedish"),
        Lang("it", "إيطالي", "Italian"),
        Lang("es", "إسباني", "Spanish"),
        Lang("fr", "فرنسي", "French"),
        Lang("de", "ألماني", "German"),
        Lang("hi", "هندي", "Hindi"),
        Lang("ko", "كوري", "Korean"),
        Lang("ja", "ياباني", "Japanese"),
        Lang("zh", "صيني", "Chinese"),
        Lang("ru", "روسي", "Russian"),
        Lang("pt", "برتغالي", "Portuguese"),
        Lang("fa", "فارسي", "Persian"),
        Lang("ur", "أوردو", "Urdu"),
    )

    val MODES = listOf(
        Mode("سريع (تأخير أقل)", 450, 1500, 170, "gemini-flash-lite-latest"),
        Mode("متوازن (موصى به)", 600, 2000, 200, "gemini-flash-lite-latest"),
        Mode("دقيق جداً", 1000, 3200, 280, "gemini-flash-latest"),
    )

    val FONT_SIZES = listOf(20, 24, 28, 32, 36, 42, 48)

    data class Face(val label: String, val res: Int)
    val FACES = listOf(
        Face("خط ١", R.font.khat1),
        Face("خط ٢", R.font.khat2),
        Face("خط ٣", R.font.khat3),
    )

    val COLORS = listOf(
        "أبيض" to 0xFFFFFFFF.toInt(),
        "أصفر" to 0xFFFFE14A.toInt(),
        "سماوي" to 0xFF6EE7FF.toInt(),
        "أخضر" to 0xFF8CFF9E.toInt(),
        "ذهبي" to 0xFFFFC94A.toInt(),
    )


    const val CHAT_MODEL = "gemini-flash-lite-latest"
}

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("tarjuman", Context.MODE_PRIVATE)

    fun apiKey(c: Context): String =
        listOfNotNull(sp(c).getString("key", null)?.trim()?.takeIf { it.isNotEmpty() }, unscramble(BuildConfig.DEFAULT_KEY)).joinToString(",")

    private fun unscramble(s: String): String = try {
        String(android.util.Base64.decode(s, android.util.Base64.DEFAULT)).reversed()
    } catch (_: Exception) { s }

    fun setApiKey(c: Context, v: String) = sp(c).edit().putString("key", v.trim()).apply()

    fun targetIdx(c: Context) = sp(c).getInt("target", 0).coerceIn(0, Config.TARGETS.size - 1)
    fun setTargetIdx(c: Context, v: Int) = sp(c).edit().putInt("target", v).apply()
    fun target(c: Context) = Config.TARGETS[targetIdx(c)]

    fun sourceIdx(c: Context) = sp(c).getInt("source", 0).coerceIn(0, Config.SOURCES.size - 1)
    fun setSourceIdx(c: Context, v: Int) = sp(c).edit().putInt("source", v).apply()
    fun source(c: Context) = Config.SOURCES[sourceIdx(c)]

    fun modeIdx(c: Context) = sp(c).getInt("mode", 1).coerceIn(0, Config.MODES.size - 1)
    fun setModeIdx(c: Context, v: Int) = sp(c).edit().putInt("mode", v).apply()
    fun mode(c: Context) = Config.MODES[modeIdx(c)]

    fun fontIdx(c: Context) = sp(c).getInt("font", 3).coerceIn(0, Config.FONT_SIZES.size - 1)
    fun setFontIdx(c: Context, v: Int) = sp(c).edit().putInt("font", v).apply()
    fun fontSp(c: Context) = Config.FONT_SIZES[fontIdx(c)]

    fun faceIdx(c: Context) = sp(c).getInt("face", 0).coerceIn(0, Config.FACES.size - 1)
    fun setFaceIdx(c: Context, v: Int) = sp(c).edit().putInt("face", v).apply()
    fun colorIdx(c: Context) = sp(c).getInt("color", 0).coerceIn(0, Config.COLORS.size - 1)
    fun setColorIdx(c: Context, v: Int) = sp(c).edit().putInt("color", v).apply()

    fun screenText(c: Context) = sp(c).getBoolean("stext3", true) // place names / captions in the scene
    fun setScreenText(c: Context, v: Boolean) = sp(c).edit().putBoolean("stext3", v).apply()

    /** Use ready-made subtitle files (perfect sync) when the programme is recognised. */
    /** Ready (human) subtitles are always searched: when none is found live translation simply goes on. */
    @Suppress("UNUSED_PARAMETER") fun readySubs(c: Context) = true

    /** Fine sync from the remote (+/-), in ms. Positive = subtitles later. */
    fun syncAdjustMs(c: Context) = sp(c).getLong("adj", 0L)
    fun setSyncAdjustMs(c: Context, v: Long) = sp(c).edit().putLong("adj", v.coerceIn(-10000L, 10000L)).apply()

    fun toggleKey(c: Context) = sp(c).getInt("tkey", KeyEvent.KEYCODE_PROG_RED)
    fun setToggleKey(c: Context, v: Int) = sp(c).edit().putInt("tkey", v).apply()

    /** Active UI theme: 0 = Cinematic, 1 = Aurora Glass, 2 = Control Room. */
    fun themeIdx(c: Context) = sp(c).getInt("ui_theme", 0).coerceIn(0, 2)
    fun setThemeIdx(c: Context, v: Int) = sp(c).edit().putInt("ui_theme", v.coerceIn(0, 2)).apply()

    /** Interface language: "ar" (RTL) or "en" (LTR). */
    fun uiLang(c: Context) = sp(c).getString("ui_lang", "ar") ?: "ar"
    fun setUiLang(c: Context, v: String) = sp(c).edit().putString("ui_lang", v).apply()
    fun isRtl(c: Context) = uiLang(c) != "en"

    /** Favorite channel names (user-starred in the channel browser). */
    fun favorites(c: Context): Set<String> = sp(c).getStringSet("fav_channels", emptySet()) ?: emptySet()
    fun toggleFavorite(c: Context, name: String): Boolean {
        val next = LinkedHashSet(favorites(c))
        val added = if (next.contains(name)) { next.remove(name); false } else { next.add(name); true }
        sp(c).edit().putStringSet("fav_channels", next).apply()
        return added
    }

    fun keyName(code: Int): String = Keys.NAMES[code] ?: KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
}

/** Remote keys: which ones belong to the system and must never become the translation key. */
object Keys {
    /** navigation, volume, power, home, menu, channels, digits, inputs, assistant: the receiver needs them */
    val SYSTEM: Set<Int> = setOf(
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_TV_POWER,
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_MUTE,
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_APP_SWITCH,
        KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_TV, KeyEvent.KEYCODE_TV_SATELLITE, KeyEvent.KEYCODE_TV_ANTENNA_CABLE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP,
    ) + (KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9)

    val NAMES: Map<Int, String> = mapOf(
        KeyEvent.KEYCODE_PROG_RED to "الأحمر 🔴",
        KeyEvent.KEYCODE_PROG_GREEN to "الأخضر 🟢",
        KeyEvent.KEYCODE_PROG_YELLOW to "الأصفر 🟡",
        KeyEvent.KEYCODE_PROG_BLUE to "الأزرق 🔵",
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to "التقديم ⏩",
        KeyEvent.KEYCODE_MEDIA_REWIND to "الترجيع ⏪",
        KeyEvent.KEYCODE_INFO to "Info",
        KeyEvent.KEYCODE_CAPTIONS to "الترجمة CC",
        KeyEvent.KEYCODE_BOOKMARK to "المفضلة",
        KeyEvent.KEYCODE_GUIDE to "الدليل EPG",
    )
}
