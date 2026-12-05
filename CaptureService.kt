package com.tarjuman.tv

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import kotlin.math.max

/** Captures the sound the TV is playing (any channel / IPTV app) and feeds the pipeline. */
class CaptureService : Service() {
    companion object {
        @Volatile var running = false
            private set
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.tarjuman.tv.STOP"

        /** UNPROCESSED source on the ECHO_REFERENCE device = the receiver's output mix (tested on Tosmart) */
        private const val SAT_SOURCE = 9
        private const val SAT_DEVICE = 28
        /** the output mix is quiet: boost before speech detection */
        private const val SAT_GAIN = 4

        fun stop(c: Context) {
            c.stopService(Intent(c, CaptureService::class.java))
        }
    }

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private var pipeline: Pipeline? = null
    private var overlay: SubtitleOverlay? = null
    private var screenWatcher: ScreenTextWatcher? = null
    @Volatile private var nowPlaying: NowPlaying? = null
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf(); return START_NOT_STICKY
        }
        startInForeground()
        if (running) return START_NOT_STICKY

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(EXTRA_DATA)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try { data?.let { mpm.getMediaProjection(code, it) } } catch (e: Exception) { null }
        if (p == null) { stopSelf(); return START_NOT_STICKY }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        running = true
        overlay = OverlayHost.get(this)
        pipeline = Pipeline(this, overlay)
        // scene captions (option) and, with ready subtitles on, a look now and then for subtitles
        // already burned into the picture (then Tarjuman stays silent and only shows the poster)
        val readText = Prefs.screenText(this)
        val checkSubs = Prefs.readySubs(this)
        if (readText || checkSubs) {
            val m = resources.displayMetrics
            screenWatcher = try {
                ScreenTextWatcher(p, m.widthPixels, m.heightPixels, m.densityDpi, readText = readText,
                    onSubsFrame = if (checkSubs) { f -> pipeline?.checkBurnedSubs(f) } else null) { pipeline?.onScreenText(it) }
                    .also { it.start() }
            } catch (_: Throwable) { null }
        }
        // Sound: the receiver's whole output through the shell (satellite channels included);
        // if that route is not available, the sound of apps (IPTV players) as before.
        Thread({
            val viaShell = try { runShellAudio() } catch (e: Throwable) { android.util.Log.w("TJADB", "shell audio", e); false }
            if (!viaShell && !stopping) {
                android.util.Log.i("TJADB", "falling back to app sound capture")
                if (startCapture(p)) overlay?.flash("✓ الترجمة مفعّلة  ←  ${Prefs.target(this).label}")
            }
        }, "tarjuman-audio").start()
        return START_NOT_STICKY
    }

    @Volatile private var adb: AdbLocal.Conn? = null

    /**
     * Satellite + everything else: runs [ShellCapture] as the shell user through the receiver's own
     * adbd and feeds its 16 kHz PCM to the pipeline. Returns false when this route cannot start
     * (no adb port, key refused, no sound device); true once it ran (until translation stops).
     */
    private fun runShellAudio(): Boolean {
        if (AdbLocal.available() == null) return false
        val conn = AdbLocal.connect(this, onAskUser = {
            overlay?.flash("على الشاشة: «السماح بتصحيح الأخطاء؟» ← اختر «السماح دائماً» ثم «موافق»", 15000)
        }) ?: return false
        adb = conn
        val apk = applicationInfo.sourceDir
        val cmd = "CLASSPATH=$apk app_process / com.tarjuman.tv.ShellCapture stream $SAT_SOURCE $SAT_DEVICE"
        val seg = Segmenter(Prefs.mode(this)) { pipeline?.submit(it) }
        val frame = ShortArray(320)
        var fill = 0
        var odd = -1                      // a byte left over from the previous chunk (-1 = none)
        var got = 0L
        var lastSound = SystemClock.elapsedRealtime()
        var warned = false
        // one 16-bit sample: boosted (the output mix is quiet), and a full 20 ms frame goes to the segmenter
        fun put(sample: Int) {
            frame[fill++] = (sample * SAT_GAIN).coerceIn(-32768, 32767).toShort()
            if (fill < frame.size) return
            seg.push(frame, fill); fill = 0
            val now = SystemClock.elapsedRealtime()
            if (seg.lastRms > 20) { lastSound = now; warned = false }
            else if (!warned && now - lastSound > 15000) {
                warned = true
                overlay?.flash("لا يصل أي صوت من الرسيفر… ارفع صوت التلفزيون قليلاً", 5000)
            }
        }
        overlay?.flash("✓ الترجمة مفعّلة (صوت الرسيفر)  ←  ${Prefs.target(this).label}")
        // the shell is there: read the receiver's banner after every zap (poster + what to expect).
        // Always on: knowing what is playing does not depend on the "ready subtitles" option.
        nowPlaying = NowPlaying(this, overlay, onZap = { pipeline?.onChannelChanged() }) { imdb, title, season, episode ->
            pipeline?.expectWork(imdb, title, season, episode)
        }.also { it.start() }
        // Auto-reconnect loop: if the local shell audio pipe ever drops on a satellite channel,
        // reconnect smoothly within 1 s so satellite subtitles never permanently die!
        var activeConn: AdbLocal.Conn? = conn
        while (!stopping) {
            val c = activeConn ?: AdbLocal.connect(this, onAskUser = {}, approveMs = 5000)
            if (c == null) {
                if (got == 0L) break
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                continue
            }
            adb = c
            activeConn = null
            try {
                c.exec(cmd, keepGoing = { !stopping }) { data, n ->
                    var i = 0
                    if (odd >= 0 && n > 0) { put((odd and 0xff) or (data[0].toInt() shl 8)); odd = -1; i = 1 }
                    while (i + 1 < n) { put((data[i].toInt() and 0xff) or (data[i + 1].toInt() shl 8)); i += 2 }
                    if (i < n) odd = data[i].toInt() and 0xff
                    got += n
                }
            } catch (e: Exception) {
                if (!stopping) android.util.Log.w("TJADB", "stream ended (reconnecting): ${e.message}")
            } finally {
                c.close(); adb = null
            }
            if (got == 0L || stopping) break
            odd = -1; fill = 0
            try { Thread.sleep(800) } catch (_: InterruptedException) { break }
        }
        android.util.Log.i("TJADB", "shell audio ended after ${got / 32000} s")
        return got > 0 || stopping
    }


    @SuppressLint("MissingPermission")
    private fun startCapture(p: MediaProjection): Boolean {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(16000)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(max(minBuf, 32000))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
        } catch (e: Exception) { null }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            overlay?.flash("تعذّر التقاط صوت الجهاز", 4000)
            stopSelf(); return false
        }
        record = rec
        rec.startRecording()

        val mode = Prefs.mode(this)
        worker = Thread({
            val frame = ShortArray(320)
            val seg = Segmenter(mode) { pipeline?.submit(it) }
            var lastSound = SystemClock.elapsedRealtime()
            var warned = false
            while (!stopping) {
                val n = try { rec.read(frame, 0, frame.size) } catch (e: Exception) { -1 }
                if (n < 0) break
                if (n == 0) continue
                seg.push(frame, n)
                val now = SystemClock.elapsedRealtime()
                if (seg.lastRms > 20) { lastSound = now; warned = false }
                else if (!warned && now - lastSound > 15000) {
                    warned = true
                    overlay?.flash("لا يصل أي صوت… قد يكون مشغّل القنوات يمنع التقاط الصوت", 5000)
                }
            }
        }, "tarjuman-capture").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("run", "ترجمان", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, "run")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("ترجمان يعمل")
            .setContentText("اضغط زر الريموت (${Prefs.keyName(Prefs.toggleKey(this))}) للإيقاف")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat), "إيقاف", stopPi).build())
            .build()
        startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    override fun onDestroy() {
        stopping = true
        adb?.close()   // closing the stream ends the shell capture process on the receiver
        try { record?.stop() } catch (_: Exception) { }
        try { worker?.join(400) } catch (_: Exception) { }
        try { record?.release() } catch (_: Exception) { }
        screenWatcher?.stop()
        nowPlaying?.close(); nowPlaying = null
        pipeline?.close()
        val wasRunning = running
        running = false
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
        if (wasRunning) overlay?.flash("⏸ الترجمة متوقفة")
        super.onDestroy()
    }
}
