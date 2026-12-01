package com.tarjuman.tv

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

/**
 * Listens for ONE remote key (chosen by the user): a short press turns subtitles on/off,
 * a long press opens Tarjuman (its settings); back returns to the channel.
 * Also hosts the subtitle overlay, which needs no extra permission here.
 */
class RemoteKeyService : AccessibilityService() {
    companion object {
        @Volatile var instance: RemoteKeyService? = null
            private set
        @Volatile var learning = false

        fun isEnabled(c: Context): Boolean {
            val list = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.contains("${c.packageName}/") && list.contains("RemoteKeyService")
        }
    }

    var overlay: SubtitleOverlay? = null
        private set
    private val h = Handler(Looper.getMainLooper())
    private var longFired = false
    private val longPress = Runnable {
        longFired = true
        openSettings()
    }

    private fun openSettings() {
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } catch (_: Exception) { }
    }

    override fun onServiceConnected() {
        instance = this
        overlay = SubtitleOverlay(this, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        h.postDelayed(updateCheck, 20000)
    }

    /** Checks for a new version every 6 hours, only while subtitles are off. */
    private val updateCheck = object : Runnable {
        override fun run() {
            if (!CaptureService.running && !UpdateActivity.showing) Updater.checkAndPrompt(this@RemoteKeyService)
            h.postDelayed(this, 6 * 3600 * 1000L)
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (learning) return false
        val key = Prefs.toggleKey(this)
        val down = event.action == KeyEvent.ACTION_DOWN

        // holding the subtitle key auto-repeats: ignore repeats entirely
        if (event.keyCode == key && event.repeatCount > 0) return true

        // a system key (arrows, OK, back, volume...) is never taken, even if saved by an old version
        if (event.keyCode != key || key in Keys.SYSTEM) return false
        // the translation key is dedicated: the receiver never sees it, ONE press is the action
        if (down) {
            longFired = false
            h.postDelayed(longPress, 1200)
        } else {
            h.removeCallbacks(longPress)
            if (!longFired) {
                Toggle.toggle(this)
            }
            longFired = false
        }
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        h.removeCallbacksAndMessages(null)
        overlay?.detach()
        overlay = null
        super.onDestroy()
    }
}

object Toggle {
    fun toggle(c: Context) {
        // inside Tarjuman's own player the subtitles are already there: just show / hide them
        PlayerActivity.active?.let { it.toggleSubs(); return }
        if (CaptureService.running) CaptureService.stop(c) else start(c)
    }

    fun start(c: Context) {
        if (Prefs.apiKey(c).isBlank()) {
            // stay on the channel: just tell the viewer, never jump out of the TV picture
            val o = OverlayHost.get(c)
            if (o != null) o.flash("مفتاح الترجمة غير موجود — حدّث التطبيق", 4000)
            else Toast.makeText(c, "مفتاح الترجمة غير موجود — حدّث التطبيق", Toast.LENGTH_LONG).show()
            return
        }
        c.startActivity(
            Intent(c, ConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        )
    }
}
