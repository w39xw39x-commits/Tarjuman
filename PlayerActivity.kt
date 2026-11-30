package com.tarjuman.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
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
 * IPTV player with translation in perfect sync:
 * the hidden "ahead" player listens to the live stream, the screen player shows the same stream a
 * few seconds later, and each translated line is shown exactly when the screen reaches its sentence.
 * The delay tunes itself (hidden): if a line ever arrives late, the screen waits a bit more.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    companion object {
        const val EXTRA_INDEX = "index"
        @Volatile var active: PlayerActivity? = null
            private set

        fun open(c: Context, index: Int) {
            c.startActivity(Intent(c, PlayerActivity::class.java).putExtra(EXTRA_INDEX, index)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }

        /** Most accurate settings: the picture waits for the text, so there is time for quality. */
        private val PLAYER_MODE = Mode("مشغّل", 1400, 6500, 420, AiClient.FALLBACK)
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var playerView: PlayerView
    private lateinit var texture: android.view.TextureView
    private var watcher: ScreenTextWatcher? = null
    private lateinit var subView: OutlineTextView
    private lateinit var banner: TextView
    private lateinit var status: TextView

    private var channels: List<Channel> = emptyList()
    private var index = 0

    private var tee: StreamTee? = null
    private var ahead: ExoPlayer? = null
    private var screen: ExoPlayer? = null
    private var pipeline: Pipeline? = null
    private var segmenter: Segmenter? = null
    private var hls = false

    /** how far the screen is behind the listener (ms) - tuned automatically, never shown */
    @Volatile private var delayMs = 5000L
    private var subsOn = true

    /** (device time, ahead-player media time) samples to place sentences on the film timeline */
    private val clock = ArrayDeque<Pair<Long, Long>>()
    /** translated lines waiting for their moment, ordered by the DEVICE time they must appear */
    private val queue = ArrayList<Pair<Long, Cue>>()
    /** real lag of the screen behind the listener, measured from the two players' sound */
    @Volatile private var lag = AudioLag()
    private var lagTimer: java.util.concurrent.ScheduledExecutorService? = null
    private var lastShownAt = 0L

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (CaptureService.running) CaptureService.stop(this) // no screen/sound capture needed here
        channels = Playlist.channels(this)
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, max(0, channels.size - 1))
        delayMs = getSharedPreferences("tarjuman", MODE_PRIVATE).getLong("player_delay", 5000L)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
        }
        // TextureView: lets us read the shown frame for place names / captions in the scene
        texture = android.view.TextureView(this)
        root.addView(texture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        subView = OutlineTextView(this).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setLineSpacing(0f, 1.1f)
            maxWidth = (resources.displayMetrics.widthPixels * 0.88).toInt()
            visibility = View.INVISIBLE
        }
        root.addView(subView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = (resources.displayMetrics.heightPixels * 0.07).toInt()
        })

        banner = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
            background = GradientDrawable().apply { cornerRadius = dp(14f); setColor(0x99000000.toInt()) }
            visibility = View.INVISIBLE
        }
        root.addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(28f).toInt(); marginStart = dp(28f).toInt()
        })

        status = TextView(this).apply {
            setTextColor(0xFFFFC94A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            text = "جارٍ تجهيز القناة والترجمة…"
        }
        root.addView(status, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        active = this
        if (channels.isEmpty()) { status.text = "لا توجد قنوات — أضف قائمة القنوات من الإعدادات"; return }
        // the old timing needed the manual +/- to compensate; the sound-measured timing does not
        val sp = getSharedPreferences("tarjuman", MODE_PRIVATE)
        if (!sp.getBoolean("sync_v2", false)) { Prefs.setSyncAdjustMs(this, 0L); sp.edit().putBoolean("sync_v2", true).apply() }
        play(index)
        ui.post(tick)
        lagTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ try { lag.update() } catch (e: Exception) { android.util.Log.w("TJLAG", "update", e) } },
                3, 2, java.util.concurrent.TimeUnit.SECONDS)
        }
        val readText = Prefs.screenText(this)
        val checkSubs = Prefs.readySubs(this)
        if (readText || checkSubs) {
            val m = resources.displayMetrics
            watcher = try {
                ScreenTextWatcher(null, m.widthPixels, m.heightPixels, m.densityDpi, frames = {
                    val l = java.util.concurrent.CountDownLatch(1); var b: android.graphics.Bitmap? = null
                    ui.post { b = try { if (texture.isAvailable) texture.getBitmap(640, 360) else null } catch (_: Exception) { null }; l.countDown() }
                    l.await(600, java.util.concurrent.TimeUnit.MILLISECONDS); b
                }, readText = readText,
                    onSubsFrame = if (checkSubs) { f -> pipeline?.checkBurnedSubs(f) } else null) { t -> pipeline?.onScreenText(t) }.also { it.start() }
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
        getSharedPreferences("tarjuman", MODE_PRIVATE).edit().putLong("player_delay", delayMs).apply()
    }

    // ------------------------------------------------------------------ playback

    private fun play(i: Int) {
        release()
        index = (i + channels.size) % channels.size
        val ch = channels[index]
        showBanner("${index + 1}  ${ch.name}")
        status.visibility = View.VISIBLE
        status.text = "جارٍ تجهيز القناة والترجمة…"
        queue.clear(); clock.clear(); subView.visibility = View.INVISIBLE
        hls = ch.url.contains(".m3u8", true)

        // listener side: speech -> segments -> translation, placed on the film timeline
        val seg = Segmenter(PLAYER_MODE) { pipeline?.submit(it) }
        segmenter = seg
        adMarks.clear(); shownSpokenAt = -1L; frozenSince = 0L; holding = false; catchingUp = false
        lastLateAt = SystemClock.elapsedRealtime(); lastShrinkAt = lastLateAt
        pipeline = Pipeline(this, sink, cueSink = { cue -> ui.post { place(cue) } }, modeOverride = PLAYER_MODE,
            adSink = { a, b -> ui.post { markAd(a, b) } },
            // ready subtitle files appear with the delayed picture (measured lag, or the set delay until then)
            displayDelayMs = { lag.lagMs.takeIf { it >= 0 } ?: delayMs })
        val meter = AudioLag().also { lag = it }      // a new channel: measure afresh
        val tap = PcmTap { f, n -> seg.push(f, n); meter.ahead(f, n) }

        val a = ExoPlayer.Builder(this, TapRenderersFactory(this, tap)).build()
        a.trackSelectionParameters = a.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        a.volume = 0f
        // the screen player's sound is tapped too: comparing it with the listener's gives the exact lag
        val s = ExoPlayer.Builder(this, TapRenderersFactory(this, PcmTap { f, n -> meter.screen(f, n) })).build()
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
                if (state == Player.STATE_READY) status.visibility = View.GONE
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                android.util.Log.w("TJPLAY", "screen error ${error.errorCodeName}: ${error.cause}")
                status.visibility = View.VISIBLE
                status.text = "تعذّر تشغيل القناة — جرّب قناة أخرى"
            }
        })
    }

    private fun release() {
        pipeline?.close(); pipeline = null
        segmenter = null
        try { ahead?.release() } catch (_: Exception) { }
        try { screen?.release() } catch (_: Exception) { }
        ahead = null; screen = null
        if (tee != null) TeeHub.idle(); tee = null
    }

    /** Film time of a player: stream clock when known, otherwise its position. */
    private fun mediaNow(p: ExoPlayer): Long {
        val tl = p.currentTimeline
        if (!tl.isEmpty) {
            val w = Timeline.Window()
            tl.getWindow(p.currentMediaItemIndex, w)
            if (w.windowStartTimeMs != C.TIME_UNSET) return w.windowStartTimeMs + p.currentPosition
        }
        return p.currentPosition
    }

    /** ahead-player film time at a past device time (from the recorded samples) */
    private fun aheadMediaAt(t: Long): Long? {
        var best: Pair<Long, Long>? = null
        for (s in clock) { if (s.first <= t) best = s else break }
        val b = best ?: clock.firstOrNull() ?: return null
        return b.second + (t - b.first)
    }

    /**
     * A translated sentence arrives: work out the device time its words are heard on screen,
     * or tune the delay if it is already late.
     */
    private fun place(cue: Cue) {
        if (inAd(cue.spokenAt)) return               // part of an advert: never shown
        val now = SystemClock.elapsedRealtime()
        val measured = lag.lagMs
        val at: Long = if (measured >= 0) {
            // exact: the listener heard it at spokenAt, the screen plays that sound `lag` ms later
            cue.spokenAt + measured + Prefs.syncAdjustMs(this)
        } else {
            // first seconds of a channel, before the sound comparison has locked: player positions
            val m = aheadMediaAt(cue.spokenAt) ?: return
            val s = screen ?: return
            now + (m - (mediaNow(s) - Prefs.syncAdjustMs(this)))
        }
        if (now > at + 250) {
            // arrived after its moment: the screen should wait a little longer next time (hidden
            // tuning) - at most one step per 10 s, so one bad moment cannot push the picture to 12 s
            lastLateAt = now
            if (now - lastGrowAt > 10000) {
                lastGrowAt = now
                delayMs = min(12000L, delayMs + 1500L)
                tee?.delayMs = delayMs
            }
            if (now - at > cue.spokenDur + 800) {      // far too late for this one
                android.util.Log.i("TJPLAY", "line dropped: ${now - at} ms late (lag=${lag.lagMs} delay=$delayMs) \"${cue.text.take(40)}\"")
                return
            }
        }
        val i = queue.indexOfFirst { it.first > at }
        if (i < 0) queue.add(at to cue) else queue.add(i, at to cue)
    }

    /** when the picture stopped (buffering on a slow connection, or held on purpose); 0 = moving */
    private var frozenSince = 0L
    val pictureMoving: Boolean get() = frozenSince == 0L

    /**
     * The subtitles follow the picture: while it is stopped nothing is shown, and when it moves
     * again every waiting line (and the lag) is moved by exactly the time it was stopped, so the
     * translation carries on in sync from where it was.
     */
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
            for (i in queue.indices) queue[i] = (queue[i].first + stopped) to queue[i].second
            lag.shiftBy(stopped)
            if (stopped > 300) android.util.Log.i("TJPLAY", "picture stopped $stopped ms: subtitles paused and moved")
        }
    }

    private var lastGrowAt = 0L
    private var lastHoldAt = 0L
    private var holding = false

    /**
     * When the connection drops, the listener stalls while the screen keeps playing from its
     * buffer, so the gap between them collapses (seen: 9 s -> 0.3 s) and every translated line
     * arrives after its moment. The moment the measured lag is clearly short, the picture is held
     * for exactly the missing time, so the gap is back at once instead of after a minute of losses.
     */
    private var lastLateAt = 0L
    private var lastShrinkAt = 0L
    private var catchingUp = false

    /**
     * The picture should be only as late as the translation needs. After a minute with no line
     * arriving late, the wanted delay steps down (0.5 s, never under 5 s); while the picture is
     * clearly later than wanted it plays 6 % faster (barely noticeable) until it is back.
     */
    private fun trimDelay(s: ExoPlayer, now: Long) {
        if (tee == null) return                       // HLS keeps its own live offset
        if (now - lastLateAt > 60000 && now - lastShrinkAt > 60000 && delayMs > 5000) {
            lastShrinkAt = now
            delayMs = maxOf(5000L, delayMs - 500L)
            tee?.delayMs = delayMs
        }
        val measured = lag.lagMs
        if (measured < 0 || holding) return
        if (!catchingUp && measured > delayMs + 2500) {
            catchingUp = true
            s.setPlaybackSpeed(1.06f)
            android.util.Log.i("TJPLAY", "picture later than needed (lag=$measured want $delayMs): catching up")
        } else if (catchingUp && measured <= delayMs + 500) {
            catchingUp = false
            s.setPlaybackSpeed(1f)
            android.util.Log.i("TJPLAY", "caught up (lag=$measured)")
        }
    }

    private fun keepDelay(s: ExoPlayer, now: Long) {
        val measured = lag.lagMs
        if (holding || measured < 0 || !s.isPlaying || now - lastHoldAt < 12000) return
        val missing = delayMs - measured
        if (missing < 2000) return
        val hold = missing.coerceAtMost(9000L)
        lastHoldAt = now; holding = true
        s.pause()   // followPicture() moves the waiting lines and the lag by the time it stays paused
        android.util.Log.i("TJPLAY", "gap collapsed (lag=${measured} ms, want $delayMs): holding the picture $hold ms")
        ui.postDelayed({ holding = false; if (screen === s) s.play() }, hold)
    }

    private val tick = object : Runnable {
        override fun run() {
            val a = ahead; val s = screen
            if (a != null) {
                val now = SystemClock.elapsedRealtime()
                clock.addLast(now to mediaNow(a))
                while (clock.size > 1200) clock.removeFirst()       // ~2 min at 100 ms
                if (s != null) { followPicture(s, now); keepDelay(s, now); trimDelay(s, now) }
            }
            if (s != null && subsOn && pictureMoving) {
                val m = SystemClock.elapsedRealtime()
                while (queue.isNotEmpty() && queue.first().first <= m) {
                    val (start, cue) = queue.removeAt(0)
                    if (inAd(cue.spokenAt)) continue
                    shownSpokenAt = cue.spokenAt
                    val late = m - start
                    if (late > cue.spokenDur + 1200) continue
                    val next = queue.firstOrNull()?.first
                    var dur = max(cue.spokenDur + 450, 900L + cue.text.length * 38L) - late
                    if (next != null) dur = min(dur, max(next - m - 60, 700L))
                    showSub(cue.text, dur.coerceIn(700L, 7000L))
                }
            }
            ui.postDelayed(this, 40)
        }
    }

    // ------------------------------------------------------------------ subtitle drawing

    private val hideSub = Runnable { subView.visibility = View.INVISIBLE }

    // ------------------------------------------------------------------ adverts

    /** stretches of sound (device time of the listener) judged to be adverts */
    private val adMarks = ArrayDeque<Pair<Long, Long>>()
    /** when the line now on screen was spoken (-1 = none) */
    private var shownSpokenAt = -1L

    /**
     * Lines spoken this long before an advert clip are dropped too: the clip that opens an
     * advert break is often not recognised yet, but the next one is, and the picture is still
     * seconds behind, so they are removed before anyone sees them.
     */
    private val AD_BEFORE_MS = 6000L
    private val AD_AFTER_MS = 1500L

    private fun inAd(spokenAt: Long): Boolean =
        adMarks.any { spokenAt >= it.first - AD_BEFORE_MS && spokenAt <= it.second + AD_AFTER_MS }

    private fun markAd(start: Long, end: Long) {
        adMarks.addLast(start to end)
        while (adMarks.size > 60) adMarks.removeFirst()
        val dropped = queue.count { inAd(it.second.spokenAt) }
        queue.removeAll { inAd(it.second.spokenAt) }
        if (shownSpokenAt >= 0 && inAd(shownSpokenAt)) { subView.visibility = View.INVISIBLE; shownSpokenAt = -1L }
        if (dropped > 0) android.util.Log.i("TJSYNC", "advert: dropped $dropped waiting line(s)")
    }

    private fun showSub(text: String, dur: Long) {
        SubStyle.apply(this, subView)
        subView.text = text
        subView.visibility = View.VISIBLE
        lastShownAt = SystemClock.elapsedRealtime()
        ui.removeCallbacks(hideSub); ui.postDelayed(hideSub, dur)
    }

    private val sink = object : SubSink {
        // ready subtitle files too: nothing is shown while the picture is stopped
        override fun show(text: String, durationMs: Long) { ui.post { if (pictureMoving) showSub(text, durationMs) } }
        override fun flash(text: String, durationMs: Long) { ui.post { showBanner(text, durationMs) } }
        override fun hideSubtitle() { ui.post { subView.visibility = View.INVISIBLE } }
        override fun restyle() { ui.post { SubStyle.apply(this@PlayerActivity, subView) } }
        override fun card(poster: android.graphics.Bitmap?, title: String, info: String, durationMs: Long) {
            ui.post { showCard(poster, title, info, durationMs) }
        }
    }

    private var cardView: View? = null

    /** Film / series recognised: poster, name and rating in the top corner for a few seconds. */
    private fun showCard(poster: android.graphics.Bitmap?, title: String, info: String, durationMs: Long) {
        val content = findViewById<FrameLayout>(android.R.id.content) ?: return
        cardView?.let { content.removeView(it) }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(18f).toInt(), dp(12f).toInt())
            background = GradientDrawable().apply { cornerRadius = dp(16f); setColor(0xD9101426.toInt()) }
        }
        if (poster != null) box.addView(android.widget.ImageView(this).apply {
            setImageBitmap(poster); scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }, android.widget.LinearLayout.LayoutParams(dp(78f).toInt(), dp(116f).toInt()))
        val texts = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(14f).toInt(), 0, 0, 0)
            addView(TextView(this@PlayerActivity).apply {
                text = title; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); maxLines = 2
            })
            if (info.isNotBlank()) addView(TextView(this@PlayerActivity).apply {
                text = info; setTextColor(0xFFFFC94A.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, dp(6f).toInt(), 0, 0)
            })
        }
        box.addView(texts, android.widget.LinearLayout.LayoutParams(dp(300f).toInt(), WRAP_CONTENT))
        content.addView(box, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(28f).toInt(); rightMargin = dp(28f).toInt(); leftMargin = dp(28f).toInt()
        })
        cardView = box
        ui.postDelayed({ if (cardView === box) { content.removeView(box); cardView = null } }, durationMs)
    }

    private val hideBanner = Runnable { banner.visibility = View.INVISIBLE }
    private fun showBanner(text: String, dur: Long = 3000) {
        banner.text = text
        banner.visibility = View.VISIBLE
        ui.removeCallbacks(hideBanner); ui.postDelayed(hideBanner, dur)
    }

    /** Subtitle key while watching here: subtitles on / off (no capture permission involved). */
    fun toggleSubs() {
        ui.post {
            subsOn = !subsOn
            if (!subsOn) subView.visibility = View.INVISIBLE
            showBanner(if (subsOn) "✓ الترجمة مفعّلة" else "⏸ الترجمة متوقفة", 1800)
        }
    }

    private val digits = StringBuilder()
    private val jump = Runnable {
        val n = digits.toString().toIntOrNull(); digits.setLength(0)
        if (n != null && n in 1..channels.size) play(n - 1)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && channels.isNotEmpty()) {
            digits.append(keyCode - KeyEvent.KEYCODE_0); showBanner("$digits")
            ui.removeCallbacks(jump)
            if (digits.length >= channels.size.toString().length) jump.run() else ui.postDelayed(jump, 650)
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (channels.isNotEmpty()) play(index + 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (channels.isNotEmpty()) play(index - 1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_INFO -> {
                if (channels.isNotEmpty()) showBanner("${index + 1}  ${channels[index].name}")
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
