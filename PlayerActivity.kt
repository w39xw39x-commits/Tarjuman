package com.tarjuman.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlin.math.max
import kotlin.math.min

/** Renderers whose audio also flows into our speech tap (used by the hidden "ahead" player). */
@OptIn(UnstableApi::class)
class TapRenderersFactory(ctx: Context, private val tap: PcmTap) : DefaultRenderersFactory(ctx) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? =
        DefaultAudioSink.Builder(context)
            .setAudioProcessors(arrayOf<androidx.media3.common.audio.AudioProcessor>(TeeAudioProcessor(tap)))
            .build()
}

/**
 * IPTV player with millisecond-grade dynamic subtitle synchronization:
 * - Hidden "ahead" player decodes audio live while "screen" player displays the stream a few seconds behind.
 * - AudioLag measures the exact acoustic lag at 25 ms bin resolution (fast 4 s bootstrap + 12 s steady lock).
 * - Queued cues store their exact spoken timestamp and are evaluated LIVE every 20 ms against
 *   (spokenAt + liveLag + manualSyncOffset), so every lag refinement instantly aligns all pending subtitles.
 * - Theme-matched OSD banner, animated poster card, live ◀/▶ sync fine-tuning, and OK/Menu quick channel drawer.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    companion object {
        const val EXTRA_INDEX = "index"
        @Volatile var active: PlayerActivity? = null
            private set

        fun open(c: Context, index: Int) {
            c.startActivity(
                Intent(c, PlayerActivity::class.java)
                    .putExtra(EXTRA_INDEX, index)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }

        /** Snappy, continuous chunking so live dialogue flows uninterrupted with minimal latency. */
        private val PLAYER_MODE = Mode("مشغّل", 900, 3600, 260, AiClient.FALLBACK)
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var kit: UiKit
    private val th get() = kit.t

    private lateinit var root: FrameLayout
    private lateinit var texture: android.view.TextureView
    private var watcher: ScreenTextWatcher? = null
    private lateinit var subView: OutlineTextView
    private lateinit var bannerBox: LinearLayout
    private lateinit var bannerTitle: TextView
    private lateinit var bannerMeta: TextView
    private lateinit var statusBox: LinearLayout
    private lateinit var statusText: TextView

    // Quick in-player channel drawer
    private var drawer: FrameLayout? = null

    private var channels: List<Channel> = emptyList()
    private var index = 0

    private var tee: StreamTee? = null
    private var ahead: ExoPlayer? = null
    private var screen: ExoPlayer? = null
    private var pipeline: Pipeline? = null
    private var segmenter: Segmenter? = null
    private var hls = false

    /** Target buffer delay behind live listener (ms); bounded cleanly to avoid bloated startup lag. */
    @Volatile private var delayMs = 5500L
    private var subsOn = true

    /** Pending translated cues ordered by spokenAt; evaluated LIVE against AudioLag on every 20 ms tick! */
    private val queue = ArrayList<Cue>()

    /** Real acoustic lag of screen behind ahead player */
    @Volatile private var lag = AudioLag()
    private var lagTimer: java.util.concurrent.ScheduledExecutorService? = null
    private var lastShownAt = 0L

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (CaptureService.running) CaptureService.stop(this)
        kit = UiKit(this, UiThemes.current(this))
        window.decorView.layoutDirection = if (kit.isArabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR

        channels = Playlist.channels(this)
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, max(0, channels.size - 1))
        val savedDelay = getSharedPreferences("tarjuman", MODE_PRIVATE).getLong("player_delay", 5500L)
        delayMs = savedDelay.coerceIn(5000L, 7500L)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        texture = android.view.TextureView(this)
        root.addView(texture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        subView = OutlineTextView(this).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setLineSpacing(0f, 1.12f)
            maxWidth = (resources.displayMetrics.widthPixels * 0.88).toInt()
            visibility = View.INVISIBLE
        }
        root.addView(subView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = (resources.displayMetrics.heightPixels * 0.065).toInt()
        })

        // Sleek Theme-Matched OSD Banner
        bannerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(20f), kit.dpi(12f), kit.dpi(20f), kit.dpi(12f))
            background = GradientDrawable().apply {
                cornerRadius = kit.dp(th.cardRadius)
                setColor(0xDE0C0E14.toInt())
                setStroke(kit.dpi(1.5f), th.primary)
            }
            visibility = View.INVISIBLE
        }
        bannerTitle = kit.txt("", 20f, Color.WHITE, weight = 2)
        bannerMeta = kit.txt("", 13.5f, 0xFFB8C0D6.toInt(), weight = 1).apply {
            setPadding(0, kit.dpi(4f), 0, 0)
        }
        bannerBox.addView(bannerTitle)
        bannerBox.addView(bannerMeta)
        root.addView(bannerBox, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            topMargin = kit.dpi(26f); marginStart = kit.dpi(28f)
        })

        // Themed Loading / Buffering Pill
        statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(22f), kit.dpi(14f), kit.dpi(22f), kit.dpi(14f))
            background = GradientDrawable().apply {
                cornerRadius = kit.dp(999f)
                setColor(0xD90E1118.toInt())
                setStroke(kit.dpi(1.5f), th.primary)
            }
        }
        statusBox.addView(ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(th.primary)
        }, LinearLayout.LayoutParams(kit.dpi(24f), kit.dpi(24f)).apply { marginEnd = kit.dpi(12f) })
        statusText = kit.txt(kit.str("جارٍ تجهيز القناة والترجمة…", "Preparing channel & live subtitles…"), 16.5f, Color.WHITE, weight = 2)
        statusBox.addView(statusText)
        root.addView(statusBox, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        active = this
        if (channels.isEmpty()) {
            statusText.text = kit.str("لا توجد قنوات — أضف قائمة القنوات من المصادر", "No channels — add an IPTV playlist in Sources")
            return
        }
        val sp = getSharedPreferences("tarjuman", MODE_PRIVATE)
        if (!sp.getBoolean("sync_v2", false)) {
            Prefs.setSyncAdjustMs(this, 0L)
            sp.edit().putBoolean("sync_v2", true).apply()
        }
        play(index)
        ui.post(tick)
        lagTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay(
                { try { lag.update() } catch (e: Exception) { android.util.Log.w("TJLAG", "update", e) } },
                2000, 1500, java.util.concurrent.TimeUnit.MILLISECONDS
            )
        }
        val readText = Prefs.screenText(this)
        val checkSubs = Prefs.readySubs(this)
        if (readText || checkSubs) {
            val m = resources.displayMetrics
            watcher = try {
                ScreenTextWatcher(
                    null, m.widthPixels, m.heightPixels, m.densityDpi,
                    frames = {
                        val l = java.util.concurrent.CountDownLatch(1); var b: android.graphics.Bitmap? = null
                        ui.post { b = try { if (texture.isAvailable) texture.getBitmap(640, 360) else null } catch (_: Exception) { null }; l.countDown() }
                        l.await(600, java.util.concurrent.TimeUnit.MILLISECONDS); b
                    },
                    readText = readText,
                    onSubsFrame = if (checkSubs) { f -> pipeline?.checkBurnedSubs(f) } else null
                ) { t -> pipeline?.onScreenText(t) }.also { it.start() }
            } catch (_: Throwable) { null }
        }
    }

    override fun onStop() {
        super.onStop()
        active = null
        ui.removeCallbacksAndMessages(null)
        lagTimer?.shutdownNow(); lagTimer = null
        watcher?.stop(); watcher = null
        release()
        getSharedPreferences("tarjuman", MODE_PRIVATE).edit().putLong("player_delay", delayMs.coerceIn(5000L, 7500L)).apply()
    }

    // ========================================================================= Playback

    private fun buildLoadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                2500,  // minBufferMs
                15000, // maxBufferMs
                1000,  // bufferForPlaybackMs (fast start = tight lag!)
                1500   // bufferForPlaybackAfterRebufferMs
            )
            .build()

    private fun play(i: Int) {
        closeDrawer()
        release()
        index = (i + channels.size) % channels.size
        val ch = channels[index]
        delayMs = delayMs.coerceIn(5000L, 7500L)
        showBanner("${index + 1}  ·  ${ch.name}", defaultBannerHint())
        statusBox.visibility = View.VISIBLE
        statusText.text = kit.str("جارٍ تجهيز القناة والترجمة…", "Preparing channel & subtitles…")
        queue.clear(); subView.visibility = View.INVISIBLE
        hls = ch.url.contains(".m3u8", true)

        val seg = Segmenter(PLAYER_MODE) { pipeline?.submit(it) }
        segmenter = seg
        adMarks.clear(); shownSpokenAt = -1L; frozenSince = 0L; holding = false; catchingUp = false
        lastLateAt = SystemClock.elapsedRealtime(); lastShrinkAt = lastLateAt

        val meter = AudioLag().also { lag = it }
        pipeline = Pipeline(
            this, sink,
            cueSink = { cue -> ui.post { place(cue) } },
            modeOverride = PLAYER_MODE,
            adSink = { a, b -> ui.post { markAd(a, b) } },
            displayDelayMs = { meter.lagMs.takeIf { it >= 0 } ?: meter.estimatedLagMs(delayMs) }
        )
        val tap = PcmTap { f, n -> seg.push(f, n); meter.ahead(f, n) }

        val a = ExoPlayer.Builder(this, TapRenderersFactory(this, tap))
            .setLoadControl(buildLoadControl())
            .build()
        a.trackSelectionParameters = a.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        a.volume = 0f

        val s = ExoPlayer.Builder(this, TapRenderersFactory(this, PcmTap { f, n -> meter.screen(f, n) }))
            .setLoadControl(buildLoadControl())
            .build()
        s.setVideoTextureView(texture)
        ahead = a; screen = s

        if (hls) {
            val http = DefaultHttpDataSource.Factory().setUserAgent("Mozilla/5.0 (Linux; Android 14) Tarjuman/1.0")
            val f = HlsMediaSource.Factory(http)
            a.setMediaSource(f.createMediaSource(MediaItem.fromUri(ch.url)))
            a.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY && s.mediaItemCount == 0) {
                        val live = a.currentLiveOffset
                        val target = (if (live != C.TIME_UNSET) live else 0L) + delayMs
                        val item = MediaItem.Builder().setUri(ch.url).setLiveConfiguration(
                            MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(target)
                                .setMinOffsetMs(target).setMaxOffsetMs(target + 2000).build()
                        ).build()
                        s.setMediaSource(f.createMediaSource(item)); s.prepare(); s.playWhenReady = true
                    }
                }
            })
        } else {
            val t = TeeHub.get(ch.url).also { it.delayMs = delayMs }
            tee = t
            a.setMediaSource(ProgressiveMediaSource.Factory(TeeDataSource.Factory(t) { 0L }).createMediaSource(MediaItem.fromUri(ch.url)))
            s.setMediaSource(ProgressiveMediaSource.Factory(TeeDataSource.Factory(t) { delayMs }).createMediaSource(MediaItem.fromUri(ch.url)))
            s.prepare(); s.playWhenReady = true
        }
        a.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { android.util.Log.i("TJPLAY", "ahead state=$state") }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { android.util.Log.w("TJPLAY", "ahead error ${error.errorCodeName}: ${error.cause}") }
        })
        a.prepare(); a.playWhenReady = true

        s.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) statusBox.visibility = View.GONE
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                android.util.Log.w("TJPLAY", "screen error ${error.errorCodeName}: ${error.cause}")
                statusBox.visibility = View.VISIBLE
                statusText.text = kit.str("تعذّر تشغيل القناة — جرّب قناة أخرى (▲▼)", "Playback error — try another channel (▲▼)")
            }
        })

        // Auto-identify what is airing on this IPTV channel via EpgOnline -> show Poster + hint Vosk!
        val playGen = ++epgGen
        val chName = ch.name
        val curPipe = pipeline
        Thread({
            try {
                val prog = EpgOnline.now(chName, "") ?: return@Thread
                if (playGen != epgGen || prog.title.length < 2 || prog.kind !in setOf("film", "series", "kids", "any")) return@Thread
                val (imdb, meta) = Poster.searchImdb(prog.title, prog.kind) ?: return@Thread
                if (playGen != epgGen) return@Thread
                val (title, year, img) = meta
                val info = listOfNotNull(
                    year.takeIf { it > 0 }?.toString(),
                    if (prog.kind == "series" && (prog.season > 0 || prog.episode > 0))
                        listOfNotNull(prog.season.takeIf { it > 0 }?.let { "الموسم $it" }, prog.episode.takeIf { it > 0 }?.let { "الحلقة $it" }).joinToString(" · ")
                    else null,
                    chName
                ).joinToString("   ")
                Poster.card(sink, imdb + if (prog.episode > 0) ":${prog.season}:${prog.episode}" else "", title, info, img)
                curPipe?.expectWork(imdb, title, prog.season, prog.episode)
            } catch (e: Exception) {
                android.util.Log.w("TJSYNC", "iptv poster lookup: ${e.message}")
            }
        }, "tarjuman-epg").start()
    }

    @Volatile private var epgGen = 0

    private fun release() {
        pipeline?.close(); pipeline = null
        segmenter = null
        try { ahead?.release() } catch (_: Exception) { }
        try { screen?.release() } catch (_: Exception) { }
        ahead = null; screen = null
        if (tee != null) TeeHub.idle(); tee = null
    }

    // ========================================================================= Dynamic Millisecond Sync

    private fun effectiveLagMs(): Long =
        lag.lagMs.takeIf { it >= 0 } ?: lag.estimatedLagMs(delayMs)

    /**
     * Inserts a cue ordered by spokenAt (NOT frozen display time!).
     * Every 20 ms tick recomputes the exact display time against live AudioLag.
     */
    private fun place(cue: Cue) {
        if (inAd(cue.spokenAt)) return
        val now = SystemClock.elapsedRealtime()
        val liveLag = effectiveLagMs()
        val targetAt = cue.spokenAt + liveLag + Prefs.syncAdjustMs(this)

        if (now > targetAt + 350) {
            lastLateAt = now
            if (lag.lagMs >= 0 && now - lastGrowAt > 12000) {
                lastGrowAt = now
                delayMs = min(10000L, delayMs + 1000L)
                tee?.delayMs = delayMs
            }
            if (now - targetAt > cue.spokenDur + 1200) {
                android.util.Log.i("TJPLAY", "line dropped: ${now - targetAt} ms late (lag=${lag.lagMs} est=$liveLag) \"${cue.text.take(40)}\"")
                return
            }
        }
        val idx = queue.indexOfFirst { it.spokenAt > cue.spokenAt }
        if (idx < 0) queue.add(cue) else queue.add(idx, cue)
    }

    private var frozenSince = 0L
    val pictureMoving: Boolean get() = frozenSince == 0L

    private fun followPicture(s: ExoPlayer, now: Long) {
        val moving = s.isPlaying && s.playbackState == Player.STATE_READY
        if (!moving) {
            if (frozenSince == 0L) {
                frozenSince = now
                subView.visibility = View.INVISIBLE
                ui.removeCallbacks(hideSub)
            }
            return
        }
        if (frozenSince != 0L) {
            val stopped = now - frozenSince
            frozenSince = 0L
            // Only nudge AudioLag when screen genuinely paused; AudioLag's 1.5 s re-lock verifies exact truth
            if (stopped in 400L..6000L) lag.shiftBy(stopped)
            if (stopped > 300) android.util.Log.i("TJPLAY", "picture resumed after $stopped ms")
        }
    }

    private var lastGrowAt = 0L
    private var lastHoldAt = 0L
    private var holding = false
    private var lastLateAt = 0L
    private var lastShrinkAt = 0L
    private var catchingUp = false

    /**
     * Keeps picture delay tight without distorting AudioLag correlation:
     * uses gentle 1.025x catch-up only when lag exceeds target by > 3.5 s.
     */
    private fun trimDelay(s: ExoPlayer, now: Long) {
        if (tee == null) return
        if (now - lastLateAt > 60000 && now - lastShrinkAt > 60000 && delayMs > 5000) {
            lastShrinkAt = now
            delayMs = maxOf(5000L, delayMs - 500L)
            tee?.delayMs = delayMs
        }
        val measured = lag.lagMs
        if (measured < 0 || holding) return
        if (!catchingUp && measured > delayMs + 3500) {
            catchingUp = true
            s.setPlaybackSpeed(1.025f)
            android.util.Log.i("TJPLAY", "gentle catch-up (lag=$measured want $delayMs)")
        } else if (catchingUp && measured <= delayMs + 800) {
            catchingUp = false
            s.setPlaybackSpeed(1f)
            android.util.Log.i("TJPLAY", "caught up (lag=$measured)")
        }
    }

    private fun keepDelay(s: ExoPlayer, now: Long) {
        val measured = lag.lagMs
        if (holding || measured < 0 || !s.isPlaying || now - lastHoldAt < 14000) return
        val missing = delayMs - measured
        if (missing < 2000) return
        val hold = missing.coerceAtMost(7000L)
        lastHoldAt = now; holding = true
        s.pause()
        android.util.Log.i("TJPLAY", "gap tight (lag=${measured}ms want $delayMs): brief hold ${hold}ms")
        ui.postDelayed({ holding = false; if (screen === s) s.play() }, hold)
    }

    private val tick = object : Runnable {
        override fun run() {
            val s = screen
            val now = SystemClock.elapsedRealtime()
            if (s != null) {
                followPicture(s, now)
                keepDelay(s, now)
                trimDelay(s, now)
            }
            if (s != null && subsOn && pictureMoving && queue.isNotEmpty()) {
                val liveLag = effectiveLagMs()
                val adj = Prefs.syncAdjustMs(this@PlayerActivity)
                while (queue.isNotEmpty()) {
                    val cue = queue.first()
                    val showAt = cue.spokenAt + liveLag + adj
                    if (showAt > now) break
                    queue.removeAt(0)
                    if (inAd(cue.spokenAt)) continue
                    shownSpokenAt = cue.spokenAt
                    val late = now - showAt
                    if (late > cue.spokenDur + 1400) continue
                    val nextShowAt = queue.firstOrNull()?.let { it.spokenAt + liveLag + adj }
                    var dur = max(cue.spokenDur + 450, 950L + cue.text.length * 38L) - late
                    if (nextShowAt != null) dur = min(dur, max(nextShowAt - now - 50, 650L))
                    showSub(cue.text, dur.coerceIn(650L, 7000L))
                }
            }
            ui.postDelayed(this, 20) // 20 ms precision tick!
        }
    }

    // ========================================================================= Subtitles & Adverts

    private val hideSub = Runnable { subView.visibility = View.INVISIBLE }
    private val adMarks = ArrayDeque<Pair<Long, Long>>()
    private var shownSpokenAt = -1L
    private val AD_BEFORE_MS = 2000L
    private val AD_AFTER_MS = 500L

    private fun inAd(spokenAt: Long): Boolean =
        adMarks.any { spokenAt >= it.first - AD_BEFORE_MS && spokenAt <= it.second + AD_AFTER_MS }

    private fun markAd(start: Long, end: Long) {
        adMarks.addLast(start to end)
        while (adMarks.size > 60) adMarks.removeFirst()
        val dropped = queue.count { inAd(it.spokenAt) }
        queue.removeAll { inAd(it.spokenAt) }
        if (shownSpokenAt >= 0 && inAd(shownSpokenAt)) { subView.visibility = View.INVISIBLE; shownSpokenAt = -1L }
        if (dropped > 0) android.util.Log.i("TJSYNC", "advert: dropped $dropped waiting line(s)")
    }

    private fun showSub(text: String, dur: Long) {
        SubStyle.apply(this, subView)
        subView.text = text
        subView.visibility = View.VISIBLE
        lastShownAt = SystemClock.elapsedRealtime()
        android.util.Log.i("TJSYNC", "player sub lag=${lag.lagMs}ms dur=${dur}ms ${text.replace('\n', ' ').take(48)}")
        ui.removeCallbacks(hideSub); ui.postDelayed(hideSub, dur)
    }

    private val sink = object : SubSink {
        override fun show(text: String, durationMs: Long) { ui.post { if (pictureMoving) showSub(text, durationMs) } }
        override fun flash(text: String, durationMs: Long) { ui.post { showBanner(text, defaultBannerHint(), durationMs) } }
        override fun hideSubtitle() { ui.post { subView.visibility = View.INVISIBLE } }
        override fun restyle() { ui.post { SubStyle.apply(this@PlayerActivity, subView) } }
        override fun card(poster: android.graphics.Bitmap?, title: String, info: String, durationMs: Long) {
            ui.post { showCard(poster, title, info, durationMs) }
        }
    }

    // ========================================================================= OSD Banner, Poster Card & Channel Drawer

    private var cardView: View? = null

    private fun showCard(poster: android.graphics.Bitmap?, title: String, info: String, durationMs: Long) {
        cardView?.let { root.removeView(it) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(14f), kit.dpi(12f), kit.dpi(18f), kit.dpi(12f))
            background = GradientDrawable().apply {
                cornerRadius = kit.dp(th.cardRadius)
                setColor(0xE00C0E16.toInt())
                setStroke(kit.dpi(1.5f), th.primary)
            }
            elevation = kit.dp(14f)
        }
        if (poster != null) {
            box.addView(ImageView(this).apply {
                setImageBitmap(poster)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, kit.dp(10f)) }
                }
            }, LinearLayout.LayoutParams(kit.dpi(78f), kit.dpi(116f)))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(14f), 0, kit.dpi(4f), 0)
            addView(kit.txt(title, 19f, Color.WHITE, weight = 2).apply { maxLines = 2 })
            if (info.isNotBlank()) addView(kit.txt(info, 14.5f, th.primary, weight = 1).apply {
                setPadding(0, kit.dpi(6f), 0, 0)
            })
        }
        box.addView(texts, LinearLayout.LayoutParams(kit.dpi(290f), WRAP_CONTENT))
        box.alpha = 0f; box.translationY = -kit.dp(16f)
        root.addView(box, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = kit.dpi(26f); marginEnd = kit.dpi(28f)
        })
        box.animate().alpha(1f).translationY(0f).setDuration(300).setInterpolator(DecelerateInterpolator()).start()
        cardView = box
        ui.postDelayed({
            if (cardView === box) {
                box.animate().alpha(0f).setDuration(350).withEndAction {
                    root.removeView(box); if (cardView === box) cardView = null
                }.start()
            }
        }, durationMs)
    }

    private fun defaultBannerHint(): String {
        val adj = Prefs.syncAdjustMs(this)
        val syncTxt = if (lag.lagMs >= 0) kit.str("تزامن صوتي دقيق ✓", "Acoustic Sync ✓") else kit.str("جارٍ المزامنة…", "Syncing…")
        val adjTxt = if (adj != 0L) " (${if (adj > 0) "+" else ""}${adj}ms)" else ""
        return "$syncTxt$adjTxt  ·  " + kit.str("▲▼ قناة · ◀▶ تزامن · OK القنوات", "▲▼ Ch · ◀▶ Sync · OK List")
    }

    private val hideBanner = Runnable {
        bannerBox.animate().alpha(0f).setDuration(260).withEndAction { bannerBox.visibility = View.INVISIBLE }.start()
    }

    private fun showBanner(title: String, meta: String = defaultBannerHint(), dur: Long = 3400) {
        bannerTitle.text = title
        bannerMeta.text = meta
        bannerBox.visibility = View.VISIBLE
        bannerBox.animate().cancel()
        bannerBox.alpha = 1f
        ui.removeCallbacks(hideBanner)
        ui.postDelayed(hideBanner, dur)
    }

    /** Translucent in-player Quick Channel Drawer (OK / MENU). */
    private fun openDrawer() {
        if (drawer != null || channels.isEmpty()) return
        val dim = FrameLayout(this).apply {
            setBackgroundColor(0x9905070B.toInt())
            isClickable = true
            setOnClickListener { closeDrawer() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(18f), kit.dpi(18f), kit.dpi(18f), kit.dpi(18f))
            background = GradientDrawable().apply {
                cornerRadius = kit.dp(th.modalRadius)
                setColor(0xEB10131C.toInt())
                setStroke(kit.dpi(1.5f), th.border)
            }
            isClickable = true
        }
        panel.addView(kit.txt(kit.str("القنوات السريعة", "Quick Channels"), 19f, Color.WHITE, weight = 2).apply {
            setPadding(kit.dpi(6f), 0, kit.dpi(6f), kit.dpi(10f))
        })

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        val from = max(0, index - 15)
        val to = min(channels.size, from + 45)
        var currentRow: View? = null
        for (i in from until to) {
            val ch = channels[i]
            val active = i == index
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dpi(14f), kit.dpi(11f), kit.dpi(14f), kit.dpi(11f))
                background = kit.cardStateBg(radius = th.buttonRadius, baseFill = 0xFF1A1E2A.toInt(), focusedFill = 0xFF282E3E.toInt(), selected = active)
                kit.makeFocusable(this, 1.03f)
                setOnClickListener { play(i) }
            }
            row.addView(kit.txt("${i + 1}", 14f, th.primary, weight = 2, mono = true).apply {
                minWidth = kit.dpi(36f)
            })
            row.addView(kit.txt(ch.name, 15f, Color.WHITE, weight = if (active) 2 else 1).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (active) row.addView(kit.txt("●", 14f, th.success, weight = 2))
            list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(6f) })
            if (active) currentRow = row
        }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(list) }
        panel.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        dim.addView(panel, FrameLayout.LayoutParams(kit.dpi(380f), MATCH_PARENT, Gravity.START).apply {
            setMargins(kit.dpi(22f), kit.dpi(22f), kit.dpi(22f), kit.dpi(22f))
        })
        root.addView(dim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        drawer = dim
        currentRow?.post { currentRow.requestFocus() } ?: list.getChildAt(0)?.post { list.getChildAt(0)?.requestFocus() }
    }

    private fun closeDrawer(): Boolean {
        val d = drawer ?: return false
        (d.parent as? ViewGroup)?.removeView(d)
        drawer = null
        return true
    }

    /** Subtitle key while watching here: subtitles on / off. */
    fun toggleSubs() {
        ui.post {
            subsOn = !subsOn
            if (!subsOn) subView.visibility = View.INVISIBLE
            showBanner(if (subsOn) kit.str("✓ الترجمة مفعّلة", "✓ Subtitles On") else kit.str("⏸ الترجمة متوقفة", "⏸ Subtitles Paused"), defaultBannerHint(), 2000)
        }
    }

    private val digits = StringBuilder()
    private val jump = Runnable {
        val n = digits.toString().toIntOrNull(); digits.setLength(0)
        if (n != null && n in 1..channels.size) play(n - 1)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (drawer != null) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) { closeDrawer(); return true }
            return super.onKeyDown(keyCode, event)
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && channels.isNotEmpty()) {
            digits.append(keyCode - KeyEvent.KEYCODE_0)
            showBanner("●  $digits", kit.str("الانتقال للقناة…", "Jumping to channel…"), 2000)
            ui.removeCallbacks(jump)
            if (digits.length >= channels.size.toString().length) jump.run() else ui.postDelayed(jump, 650)
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (channels.isNotEmpty()) play(index + 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (channels.isNotEmpty()) play(index - 1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val delta = if ((keyCode == KeyEvent.KEYCODE_DPAD_LEFT) == kit.isArabic) 100L else -100L
                val next = Prefs.syncAdjustMs(this) + delta
                Prefs.setSyncAdjustMs(this, next)
                val sign = if (next > 0) "+" else ""
                showBanner(kit.str("التزامن: ${sign}${next} ms", "Sync: ${sign}${next} ms"), defaultBannerHint(), 2200)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                openDrawer(); return true
            }
            KeyEvent.KEYCODE_INFO -> {
                if (channels.isNotEmpty()) showBanner("${index + 1}  ·  ${channels[index].name}", defaultBannerHint())
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
