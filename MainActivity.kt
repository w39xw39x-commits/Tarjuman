package com.tarjuman.tv

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.tv.TvView
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tarjuman Flagship TV / Tablet / Phone Experience.
 * - Preserves the original Tarjuman logo (R.drawable.logo) untouched.
 * - 3 complete switchable themes: Cinematic, Aurora Glass, Control Room.
 * - Automatic RTL (Arabic) / LTR (English) mirroring.
 * - Smooth, trap-free TV remote (D-pad) navigation with 3dp high-contrast focus rings.
 * - 5 clear sections: Home (Live Preview + Quick Controls), Channels (Categories + Favorites),
 *   Subtitle Studio (Live Preview + Fine Controls), Sources & Wi-Fi IPTV, Settings & Themes.
 */
@OptIn(UnstableApi::class)
class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var kit: UiKit
    private val t get() = kit.t

    // Root & navigation
    private lateinit var rootFrame: FrameLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var statusPill: TextView
    private var clockView: TextView? = null
    private val navButtons = ArrayList<View>()
    private var activeTab = 0

    // Home tab views
    private var masterSub: TextView? = null
    private var masterKnob: View? = null
    private var masterTrack: FrameLayout? = null
    private val tileValues = HashMap<String, TextView>()
    private val tileViews = HashMap<String, View>()
    private var colorDots: LinearLayout? = null
    private var liveSubPreview: OutlineTextView? = null
    private var adjusting: String? = null

    // Video preview stage (Home)
    private var screenFrame: FrameLayout? = null
    private var segBtn: LinearLayout? = null
    private var segA: TextView? = null
    private var segB: TextView? = null
    private var infoBar: TextView? = null
    private var strip: LinearLayout? = null
    private var stripScroll: HorizontalScrollView? = null
    private var placeholder: LinearLayout? = null
    private var tvView: TvView? = null
    private var iptv: ExoPlayer? = null
    private var playerView: PlayerView? = null

    // Studio live preview
    private var studioPreviewSub: OutlineTextView? = null

    // Sources & channel state
    private var sources: List<Source> = emptyList()
    private var srcIdx = 0
    private var chanIdx = 0
    private val iptvKey = "iptv"
    private var selectedCategory = "ALL"
    private var channelPage = 0

    // Custom modal & Wi-Fi upload server
    private var modalOverlay: FrameLayout? = null
    private var modalReturnFocus: View? = null
    private var linkServer: LinkServer? = null

    private val clockFmt = SimpleDateFormat("HH:mm", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rebuildUi(focusTarget = "master")
        val sp = getSharedPreferences("tarjuman", MODE_PRIVATE)
        if (sp.getBoolean("just_updated", false)) {
            sp.edit().putBoolean("just_updated", false).apply()
            Toast.makeText(this, "✓ تم التحديث إلى ${BuildConfig.VERSION_NAME}", Toast.LENGTH_LONG).show()
        }
        if (TvSource.inputs(this).isNotEmpty() && !TvSource.canReadChannels(this)) {
            try { requestPermissions(arrayOf(TvSource.PERM_EPG), 21) } catch (_: Exception) { }
        }
        Updater.checkAndPrompt(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        loadSources()
    }

    override fun onStart() {
        super.onStart()
        loadSources()
        ui.post(refresher)
    }

    override fun onResume() {
        super.onResume()
        if (sources.none { it.key == iptvKey }) {
            Playlist.reset()
            if (Playlist.channels(this).isNotEmpty()) loadSources()
        }
        refreshDynamic()
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacksAndMessages(null)
        stopPreview()
        RemoteKeyService.learning = false
    }

    override fun onDestroy() {
        linkServer?.stop()
        super.onDestroy()
    }

    private val refresher = object : Runnable {
        override fun run() {
            refreshDynamic()
            ui.postDelayed(this, 1000)
        }
    }

    // ========================================================================= Shell & Navigation

    private fun rebuildUi(focusTarget: String? = null) {
        stopPreview()
        closeModal(restoreFocus = false)
        kit = UiKit(this, UiThemes.current(this))
        window.decorView.layoutDirection = if (kit.isArabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        window.statusBarColor = t.bg
        window.navigationBarColor = t.bg

        rootFrame = FrameLayout(this).apply {
            background = kit.rootBg()
            layoutDirection = if (kit.isArabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padH = if (kit.isTv) kit.dpi(28f) else kit.dpi(14f)
            val padV = if (kit.isTv) kit.dpi(16f) else kit.dpi(12f)
            setPadding(padH, padV, padH, padV)
        }

        shell.addView(buildTopBar(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        contentHost = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        shell.addView(contentHost, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
            topMargin = kit.dpi(14f)
        })

        // Bottom colored remote bar (always visible on Control Room, subtle remote hints on others for TV)
        if (kit.isTv) {
            shell.addView(buildRemoteFooterBar(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = kit.dpi(10f)
            })
        }

        rootFrame.addView(shell, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(rootFrame)

        renderTab(activeTab, focusFirst = focusTarget == null)
        when (focusTarget) {
            "master" -> tileViews["master"]?.post { tileViews["master"]?.requestFocus() }
            "nav" -> navButtons.getOrNull(activeTab)?.post { navButtons[activeTab].requestFocus() }
        }
        refreshDynamic()
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = if (t.id == 2) kit.dpi(14f) else kit.dpi(6f)
            val padV = if (t.id == 2) kit.dpi(8f) else kit.dpi(4f)
            setPadding(padH, padV, padH, padV)
            if (t.id == 2) {
                background = kit.shape(t.surface, t.cardRadius, t.border, t.borderWidthDp)
            }
        }

        // Brand logo (UNCHANGED original R.drawable.logo!)
        val logoWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logoWrap.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_START
            contentDescription = kit.str("شعار ترجمان", "Tarjuman Logo")
        }, LinearLayout.LayoutParams(WRAP_CONTENT, kit.dpi(if (kit.isTv) 36f else 30f)))
        bar.addView(logoWrap, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = kit.dpi(18f)
        })

        // Navigation capsule (5 sections)
        navButtons.clear()
        val navContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val navPad = kit.dpi(4f)
            setPadding(navPad, navPad, navPad, navPad)
            background = when (t.id) {
                1 -> kit.shape(t.surfaceElevated, 999f, t.border, 1f)
                2 -> kit.shape(t.bg, t.buttonRadius, t.border, 1f)
                else -> kit.shape(t.surface, 999f, t.border, 1f)
            }
        }

        val tabs = listOf(
            Triple(0, R.drawable.ic_live, kit.str("الرئيسية", "Home")),
            Triple(1, R.drawable.ic_list, kit.str("القنوات", "Channels")),
            Triple(2, R.drawable.ic_translate, kit.str("الترجمة", "Subtitles")),
            Triple(3, R.drawable.ic_screen, kit.str("المصادر", "Sources")),
            Triple(4, R.drawable.ic_palette, kit.str("الإعدادات", "Settings")),
        )

        tabs.forEach { (idx, iconRes, label) ->
            val active = idx == activeTab
            val btn = LinearLayout(this).apply {
                id = 5000 + idx
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dpi(14f), kit.dpi(8f), kit.dpi(14f), kit.dpi(8f))
                background = kit.navBg(active)
                contentDescription = label
                kit.makeFocusable(this, 1.05f)
                setOnClickListener {
                    if (activeTab != idx) {
                        activeTab = idx
                        updateNavStyles()
                        renderTab(idx, focusFirst = false)
                    } else {
                        focusActiveContent()
                    }
                }
            }
            btn.addView(kit.icon(iconRes, if (active) t.primary else t.textSecondary, 18f))
            if (!kit.isPhone || active) {
                btn.addView(kit.txt(label, 14f, if (active) t.text else t.textSecondary, weight = if (active) 2 else 1).apply {
                    setPadding(kit.dpi(7f), 0, kit.dpi(2f), 0)
                })
            }
            navButtons.add(btn)
            navContainer.addView(btn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = kit.dpi(4f)
            })
        }

        val navScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(navContainer)
        }
        bar.addView(navScroll, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        // Right/End status pill + Control Room clock
        val rightCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (t.id == 2 && kit.isTv) {
            clockView = kit.txt(clockFmt.format(Date()), 15f, t.secondary, weight = 2, mono = true).apply {
                setPadding(kit.dpi(10f), kit.dpi(5f), kit.dpi(10f), kit.dpi(5f))
                background = kit.shape(t.surfaceElevated, t.buttonRadius, t.border, 1f)
            }
            rightCluster.addView(clockView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = kit.dpi(8f)
            })
        } else {
            clockView = null
        }

        statusPill = kit.pill("", t.textSecondary, t.surfaceElevated, t.border)
        rightCluster.addView(statusPill)
        bar.addView(rightCluster, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginStart = kit.dpi(12f)
        })

        return bar
    }

    private fun updateNavStyles() {
        navButtons.forEachIndexed { idx, v ->
            val active = idx == activeTab
            v.background = kit.navBg(active)
            val row = v as? LinearLayout ?: return@forEachIndexed
            (row.getChildAt(0) as? ImageView)?.imageTintList =
                ColorStateList.valueOf(if (active) t.primary else t.textSecondary)
            (row.getChildAt(1) as? TextView)?.apply {
                setTextColor(if (active) t.text else t.textSecondary)
                typeface = Typeface.create("sans-serif", if (active) Typeface.BOLD else Typeface.NORMAL)
            }
        }
    }

    private fun buildRemoteFooterBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(14f), kit.dpi(7f), kit.dpi(14f), kit.dpi(7f))
            background = kit.shape(
                fill = if (t.id == 2) t.surface else kit.alpha(t.surface, 0.72f),
                radius = if (t.id == 2) t.buttonRadius else 999f,
                stroke = t.border,
                strokeW = 1f,
            )
        }

        fun legend(dotColor: Int, text: String) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            item.addView(View(this).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dotColor) }
            }, LinearLayout.LayoutParams(kit.dpi(10f), kit.dpi(10f)).apply { marginEnd = kit.dpi(6f) })
            item.addView(kit.txt(text, 13f, t.textSecondary, weight = 1))
            bar.addView(item, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = kit.dpi(18f) })
        }

        legend(t.remoteRed, kit.str("الترجمة", "Translate"))
        legend(t.remoteGreen, kit.str("تبديل المصدر (SAT)", "Switch Source"))
        legend(t.remoteYellow, kit.str("مفضلة", "Favorite"))
        legend(t.remoteBlue, kit.str("ملء الشاشة", "Fullscreen"))

        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(
            kit.txt(
                kit.str(
                    "زر الريموت: ${Prefs.keyName(Prefs.toggleKey(this))}  ·  v${BuildConfig.VERSION_NAME}",
                    "Key: ${Prefs.keyName(Prefs.toggleKey(this))}  ·  v${BuildConfig.VERSION_NAME}"
                ),
                13f,
                t.textSecondary,
                mono = (t.id == 2)
            )
        )
        return bar
    }

    private fun renderTab(tab: Int, focusFirst: Boolean) {
        if (tab != 0) stopPreview()
        adjusting = null
        tileViews.clear()
        tileValues.clear()
        colorDots = null
        masterSub = null; masterKnob = null; masterTrack = null
        liveSubPreview = null; studioPreviewSub = null
        screenFrame = null; segBtn = null; segA = null; segB = null
        infoBar = null; strip = null; stripScroll = null; placeholder = null

        val view = when (tab) {
            0 -> buildHomeTab()
            1 -> buildChannelsTab()
            2 -> buildSubtitleStudioTab()
            3 -> buildSourcesTab()
            else -> buildSettingsTab()
        }

        view.alpha = 0f
        contentHost.removeAllViews()
        contentHost.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        view.animate().alpha(1f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()

        if (tab == 0) showSource()
        refreshDynamic()
        if (focusFirst) focusActiveContent()
    }

    private fun focusActiveContent() {
        contentHost.post {
            when (activeTab) {
                0 -> tileViews["master"]?.requestFocus()
                else -> contentHost.requestFocus()
            }
        }
    }

    // ========================================================================= TAB 0: HOME

    private fun buildHomeTab(): View {
        val container = LinearLayout(this).apply {
            orientation = if (kit.isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }

        val controls = buildHomeControlsPanel()
        val stage = buildHomeVideoStage()

        if (kit.isPhone) {
            val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, kit.dpi(310f)))
            col.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = kit.dpi(12f) })
            scroll.addView(col)
            return scroll
        }

        // TV / Tablet: Controls panel (start) + Live Video Stage (end, fills remaining space)
        container.addView(controls, LinearLayout.LayoutParams(kit.dpi(340f), MATCH_PARENT).apply {
            marginEnd = kit.dpi(18f)
        })
        container.addView(stage, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        return container
    }

    private fun buildHomeControlsPanel(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Master Hero Switch Card
        val master = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(16f), kit.dpi(14f), kit.dpi(16f), kit.dpi(14f))
            background = kit.cardStateBg(
                radius = t.cardRadius,
                baseFill = kit.alpha(t.primary, if (t.isLight) 0.14f else 0.16f),
                focusedFill = kit.alpha(t.primary, if (t.isLight) 0.24f else 0.28f),
                baseStroke = kit.alpha(t.primary, 0.55f),
            )
            kit.makeFocusable(this, 1.04f)
            setOnClickListener {
                if (!CaptureService.running && sources.getOrNull(srcIdx)?.key == iptvKey && Playlist.channels(this@MainActivity).isNotEmpty()) {
                    openFull()
                } else {
                    Toggle.toggle(this@MainActivity)
                    ui.postDelayed({ refreshDynamic() }, 600)
                }
            }
        }

        val iconBox = FrameLayout(this).apply {
            background = kit.primaryGrad(t.buttonRadius)
        }
        iconBox.addView(kit.icon(R.drawable.ic_translate, t.onPrimary, 22f).apply {
            layoutParams = FrameLayout.LayoutParams(kit.dpi(22f), kit.dpi(22f), Gravity.CENTER)
        })
        master.addView(iconBox, LinearLayout.LayoutParams(kit.dpi(44f), kit.dpi(44f)))

        val mt = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(12f), 0, kit.dpi(12f), 0)
        }
        mt.addView(kit.txt(kit.str("الترجمة الفورية", "Live Translation"), 17f, t.text, weight = 2))
        masterSub = kit.txt("", 13.5f, t.textSecondary).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, kit.dpi(3f), 0, 0)
        }
        mt.addView(masterSub)
        master.addView(mt, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        masterTrack = FrameLayout(this)
        masterKnob = View(this)
        masterTrack!!.addView(
            masterKnob,
            FrameLayout.LayoutParams(kit.dpi(22f), kit.dpi(22f), Gravity.CENTER_VERTICAL or Gravity.START).apply {
                marginStart = kit.dpi(3f); marginEnd = kit.dpi(3f)
            }
        )
        master.addView(masterTrack, LinearLayout.LayoutParams(kit.dpi(50f), kit.dpi(28f)))
        tileViews["master"] = master
        col.addView(master, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2x3 Quick Control Bento Grid
        val defs = listOf(
            Triple("lang", R.drawable.ic_globe, kit.str("لغة الترجمة", "Target Lang")),
            Triple("sync", R.drawable.ic_sync, kit.str("التزامن", "Sync Offset")),
            Triple("font", R.drawable.ic_text, kit.str("الخط والحجم", "Font & Size")),
            Triple("color", R.drawable.ic_palette, kit.str("لون الترجمة", "Sub Color")),
            Triple("scene", R.drawable.ic_screen, kit.str("عناوين المشهد", "Scene Text")),
            Triple("theme", R.drawable.ic_more, kit.str("الثيم والمظهر", "App Theme")),
        )

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        for (r in 0 until 3) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            for (c in 0 until 2) {
                val (key, res, label) = defs[r * 2 + c]
                row.addView(
                    buildQuickTile(key, res, label),
                    LinearLayout.LayoutParams(0, kit.dpi(if (kit.isTv) 92f else 84f), 1f).apply {
                        if (c == 0) marginEnd = kit.dpi(10f)
                    }
                )
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = kit.dpi(10f)
            })
        }
        col.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Direct CTA button to open Channels browser quickly
        val browseBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(kit.dpi(14f), kit.dpi(11f), kit.dpi(14f), kit.dpi(11f))
            background = kit.cardStateBg(radius = t.buttonRadius, baseFill = t.surfaceElevated)
            kit.makeFocusable(this, 1.04f)
            setOnClickListener {
                activeTab = 1
                updateNavStyles()
                renderTab(1, focusFirst = true)
            }
        }
        browseBtn.addView(kit.icon(R.drawable.ic_list, t.primary, 18f))
        browseBtn.addView(kit.txt(kit.str("تصفح كل القنوات والباقات", "Browse All Channels"), 14.5f, t.text, weight = 1).apply {
            setPadding(kit.dpi(8f), 0, 0, 0)
        })
        col.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        col.addView(browseBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = kit.dpi(10f)
        })

        return col
    }

    private fun buildQuickTile(key: String, iconRes: Int, label: String): View {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(14f), kit.dpi(10f), kit.dpi(14f), kit.dpi(10f))
            background = kit.cardStateBg()
            contentDescription = label
            kit.makeFocusable(this, 1.05f) { has ->
                if (!has && adjusting == key) {
                    adjusting = null
                    hideLiveSubPreview()
                    refreshDynamic()
                }
            }
            setOnClickListener { onQuickTile(key) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(kit.icon(iconRes, t.primary, 18f))
        topRow.addView(kit.txt(label, 13.5f, t.textSecondary, weight = 1).apply {
            setPadding(kit.dpi(8f), 0, 0, 0)
            maxLines = 1
        })
        tile.addView(topRow)

        if (key == "color") {
            colorDots = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, kit.dpi(10f), 0, 0)
            }
            tile.addView(colorDots)
        } else {
            val v = kit.txt("", 15f, t.text, weight = 2, mono = (t.id == 2 && key == "sync")).apply {
                setPadding(0, kit.dpi(8f), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            tileValues[key] = v
            tile.addView(v)
        }
        tileViews[key] = tile
        return tile
    }

    private fun buildHomeVideoStage(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        val sf = FrameLayout(this).apply {
            background = kit.shape(0xFF07080D.toInt(), t.cardRadius, t.border, t.borderWidthDp)
            clipToOutline = true
            elevation = kit.dp(6f)
        }
        screenFrame = sf

        // Empty / No-source placeholder
        val ph = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(kit.dpi(32f), kit.dpi(20f), kit.dpi(32f), kit.dpi(20f))
        }
        ph.addView(kit.icon(R.drawable.ic_live, t.primary, 46f))
        ph.addView(kit.txt(kit.str("شاشة البث المباشر", "Live Broadcast Stage"), 20f, Color.WHITE, weight = 2).apply {
            setPadding(0, kit.dpi(12f), 0, kit.dpi(6f)); gravity = Gravity.CENTER
        })
        ph.addView(kit.txt("", 14.5f, 0xFFC8CEDF.toInt()).apply {
            tag = "ph"; gravity = Gravity.CENTER
        })
        placeholder = ph
        sf.addView(ph, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Top overlay row: Interactive Source Switcher (Start) + Watch Fullscreen CTA (End)
        val topOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(14f), kit.dpi(12f), kit.dpi(14f), kit.dpi(12f))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xB3000000.toInt(), 0x00000000))
        }

        // Clickable Source Switcher Pill!
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(4f), kit.dpi(4f), kit.dpi(4f), kit.dpi(4f))
            background = kit.cardStateBg(radius = 999f, baseFill = 0xAA0C0E14.toInt(), focusedFill = 0xDD1A1F2C.toInt(), baseStroke = 0x44FFFFFF)
            kit.makeFocusable(this, 1.05f)
            setOnClickListener { nextSource() }
        }
        segA = kit.txt("", 13.5f, t.onPrimary, weight = 2).apply {
            setPadding(kit.dpi(14f), kit.dpi(6f), kit.dpi(14f), kit.dpi(6f))
            background = kit.primaryGrad(999f)
        }
        segB = kit.txt("", 13.5f, Color.WHITE, weight = 1).apply {
            setPadding(kit.dpi(12f), kit.dpi(6f), kit.dpi(12f), kit.dpi(6f))
        }
        seg.addView(segA)
        seg.addView(segB)
        segBtn = seg
        topOverlay.addView(seg)

        topOverlay.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        // Watch Fullscreen Primary Gradient Button
        val fullBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(16f), kit.dpi(8f), kit.dpi(16f), kit.dpi(8f))
            background = kit.primaryButtonBg(if (t.id == 2) t.buttonRadius else 999f)
            kit.makeFocusable(this, 1.06f)
            setOnClickListener { openFull() }
        }
        fullBtn.addView(kit.txt(kit.str("▶  ملء الشاشة", "▶  Watch Full"), 14f, t.onPrimary, weight = 2))
        topOverlay.addView(fullBtn)

        sf.addView(topOverlay, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        // Live Subtitle Preview right on top of the video!
        liveSubPreview = OutlineTextView(this).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
            setPadding(kit.dpi(16f), kit.dpi(6f), kit.dpi(16f), kit.dpi(6f))
        }
        sf.addView(liveSubPreview, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = kit.dpi(54f)
        })

        // Bottom Channel Info Bar Scrim
        infoBar = kit.txt("", 15.5f, Color.WHITE, weight = 2, mono = (t.id == 2)).apply {
            setPadding(kit.dpi(18f), kit.dpi(16f), kit.dpi(18f), kit.dpi(12f))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xE006070B.toInt(), 0x0006070B))
        }
        sf.addView(infoBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        col.addView(sf, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Quick Horizontal Channel Strip
        strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(6f), kit.dpi(8f), kit.dpi(6f), kit.dpi(8f))
            clipChildren = false
            clipToPadding = false
        }
        stripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = true
            clipChildren = true
            addView(strip)
        }
        col.addView(stripScroll, LinearLayout.LayoutParams(MATCH_PARENT, kit.dpi(96f)).apply {
            topMargin = kit.dpi(10f)
        })

        return col
    }

    // ========================================================================= TAB 1: CHANNELS

    private fun buildChannelsTab(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Top filter row: Source switcher + Smart Category Chips
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, kit.dpi(4f), 0, kit.dpi(8f))
            clipChildren = false
            clipToPadding = false
        }

        val src = sources.getOrNull(srcIdx)
        val srcChip = kit.txt(
            "⇄  " + (src?.label ?: kit.str("لا يوجد مصدر", "No Source")),
            14f,
            t.onPrimary,
            weight = 2
        ).apply {
            setPadding(kit.dpi(16f), kit.dpi(9f), kit.dpi(16f), kit.dpi(9f))
            background = kit.primaryButtonBg(if (t.id == 2) t.buttonRadius else 999f)
            kit.makeFocusable(this, 1.05f)
            setOnClickListener {
                nextSource()
                selectedCategory = "ALL"
                channelPage = 0
                renderTab(1, focusFirst = true)
            }
        }
        filterRow.addView(srcChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = kit.dpi(12f)
        })

        val allItems = currentChannelItems()
        val favs = Prefs.favorites(this)
        val categories = buildSmartCategories(allItems, favs)

        val chipBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        categories.forEach { (catKey, catLabel, count) ->
            val sel = selectedCategory == catKey
            val chip = kit.txt("$catLabel ($count)", 13.5f, if (sel) t.primary else t.text, weight = if (sel) 2 else 1).apply {
                setPadding(kit.dpi(14f), kit.dpi(8f), kit.dpi(14f), kit.dpi(8f))
                background = kit.cardStateBg(
                    radius = if (t.id == 2) t.buttonRadius else 999f,
                    selected = sel
                )
                kit.makeFocusable(this, 1.05f)
                setOnClickListener {
                    selectedCategory = catKey
                    channelPage = 0
                    renderTab(1, focusFirst = false)
                }
            }
            chipBar.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = kit.dpi(8f)
            })
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(chipBar)
        }
        filterRow.addView(chipScroll, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(filterRow)

        val filtered = filterChannelItems(allItems, favs, selectedCategory)
        if (filtered.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(kit.dpi(32f), kit.dpi(48f), kit.dpi(32f), kit.dpi(48f))
                background = kit.shape(t.surface, t.cardRadius, t.border, t.borderWidthDp)
            }
            empty.addView(kit.icon(R.drawable.ic_list, t.textSecondary, 44f))
            empty.addView(kit.txt(kit.str("لا توجد قنوات في هذا التصنيف", "No channels in this category"), 18f, t.text, weight = 2).apply {
                setPadding(0, kit.dpi(12f), 0, kit.dpi(6f))
            })
            empty.addView(kit.txt(kit.str("اضغط على زر المصادر لإضافة قائمة IPTV أو منح الإذن", "Open Sources to add an IPTV playlist"), 14f, t.textSecondary))
            root.addView(empty, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            return root
        }

        // Fast pagination (45 channels per page keeps TV D-pad 60fps even on 5,000-channel M3U lists!)
        val pageSize = 45
        val totalPages = ((filtered.size - 1) / pageSize) + 1
        channelPage = channelPage.coerceIn(0, totalPages - 1)
        val pageItems = filtered.subList(channelPage * pageSize, minOf(filtered.size, (channelPage + 1) * pageSize))

        val cols = when {
            kit.isTv -> 3
            kit.isPhone -> 1
            else -> 2
        }

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(4f), kit.dpi(6f), kit.dpi(4f), kit.dpi(12f))
            clipChildren = false
            clipToPadding = false
        }

        var idx = 0
        while (idx < pageItems.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            for (c in 0 until cols) {
                val item = pageItems.getOrNull(idx + c)
                if (item != null) {
                    val isCurrent = item.originalIndex == chanIdx
                    val isFav = favs.contains(item.name)
                    row.addView(
                        buildChannelGridCard(item, isCurrent, isFav),
                        LinearLayout.LayoutParams(0, kit.dpi(78f), 1f).apply {
                            if (c < cols - 1) marginEnd = kit.dpi(10f)
                        }
                    )
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, kit.dpi(78f), 1f).apply {
                        if (c < cols - 1) marginEnd = kit.dpi(10f)
                    })
                }
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = kit.dpi(10f)
            })
            idx += cols
        }

        if (totalPages > 1) {
            val pager = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, kit.dpi(8f), 0, kit.dpi(8f))
            }
            if (channelPage > 0) {
                val prev = kit.txt(kit.str("◀  السابق", "◀  Prev"), 14f, t.text, weight = 2).apply {
                    setPadding(kit.dpi(18f), kit.dpi(10f), kit.dpi(18f), kit.dpi(10f))
                    background = kit.cardStateBg(radius = t.buttonRadius)
                    kit.makeFocusable(this, 1.05f)
                    setOnClickListener { channelPage--; renderTab(1, focusFirst = true) }
                }
                pager.addView(prev, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = kit.dpi(12f) })
            }
            pager.addView(kit.txt("${channelPage + 1} / $totalPages", 14.5f, t.textSecondary, weight = 2, mono = true))
            if (channelPage < totalPages - 1) {
                val next = kit.txt(kit.str("التالي  ▶", "Next  ▶"), 14f, t.onPrimary, weight = 2).apply {
                    setPadding(kit.dpi(18f), kit.dpi(10f), kit.dpi(18f), kit.dpi(10f))
                    background = kit.primaryButtonBg(t.buttonRadius)
                    kit.makeFocusable(this, 1.05f)
                    setOnClickListener { channelPage++; renderTab(1, focusFirst = true) }
                }
                pager.addView(next, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = kit.dpi(12f) })
            }
            grid.addView(pager)
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(grid)
        }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return root
    }

    private data class ChanItem(
        val originalIndex: Int,
        val number: String,
        val name: String,
        val group: String,
        val isIptv: Boolean,
    )

    private fun currentChannelItems(): List<ChanItem> {
        val src = sources.getOrNull(srcIdx) ?: return emptyList()
        return if (src.key == iptvKey) {
            Playlist.channels(this).mapIndexed { i, c -> ChanItem(i, "${i + 1}", c.name, c.group, true) }
        } else {
            src.channels.mapIndexed { i, c -> ChanItem(i, c.number.ifBlank { "${i + 1}" }, c.name, src.label, false) }
        }
    }

    private fun buildSmartCategories(items: List<ChanItem>, favs: Set<String>): List<Triple<String, String, Int>> {
        val out = ArrayList<Triple<String, String, Int>>()
        out.add(Triple("ALL", kit.str("الكل", "All"), items.size))
        val favCount = items.count { favs.contains(it.name) }
        out.add(Triple("FAV", kit.str("⭐ المفضلة", "⭐ Favorites"), favCount))

        // Smart language / genre buckets for instant access (Turkish, Swedish, Italian, Sports, Movies)
        val smartBuckets = listOf(
            Triple("LANG_TR", kit.str("تركي TR", "Turkish TR"), { c: ChanItem -> c.name.startsWith("TR:", true) || c.name.contains("TURK", true) }),
            Triple("LANG_SE", kit.str("سويدي SE", "Swedish SE"), { c: ChanItem -> c.name.startsWith("SE:", true) || c.name.contains("SWED", true) }),
            Triple("LANG_IT", kit.str("إيطالي IT", "Italian IT"), { c: ChanItem -> c.name.startsWith("IT:", true) || c.name.contains("RAI", true) }),
            Triple("CAT_MOVIES", kit.str("أفلام ومسلسلات", "Movies & Series"), { c: ChanItem ->
                val n = c.name.uppercase()
                n.contains("MOVIE") || n.contains("SERIES") || n.contains("DRAMA") || n.contains("SHOW TV") || n.contains("STAR TV") || n.contains("ATV") || n.contains("WARNER") || n.contains("FOX")
            }),
            Triple("CAT_SPORT", kit.str("رياضة", "Sports"), { c: ChanItem ->
                val n = c.name.uppercase()
                n.contains("SPORT") || n.contains("DAZN") || n.contains("UFC") || n.contains("WWE") || n.contains("BUNDESLIGA")
            }),
            Triple("CAT_NEWS", kit.str("أخبار ووثائقي", "News & Doc"), { c: ChanItem ->
                val n = c.name.uppercase()
                n.contains("NEWS") || n.contains("BBC") || n.contains("NAT GEO") || n.contains("NATURE") || n.contains("DOC")
            }),
        )
        smartBuckets.forEach { (key, label, pred) ->
            val cnt = items.count(pred)
            if (cnt > 0) out.add(Triple(key, label, cnt))
        }
        return out
    }

    private fun filterChannelItems(items: List<ChanItem>, favs: Set<String>, cat: String): List<ChanItem> = when (cat) {
        "ALL" -> items
        "FAV" -> items.filter { favs.contains(it.name) }
        "LANG_TR" -> items.filter { it.name.startsWith("TR:", true) || it.name.contains("TURK", true) }
        "LANG_SE" -> items.filter { it.name.startsWith("SE:", true) || it.name.contains("SWED", true) }
        "LANG_IT" -> items.filter { it.name.startsWith("IT:", true) || it.name.contains("RAI", true) }
        "CAT_MOVIES" -> items.filter {
            val n = it.name.uppercase()
            n.contains("MOVIE") || n.contains("SERIES") || n.contains("DRAMA") || n.contains("SHOW TV") || n.contains("STAR TV") || n.contains("ATV") || n.contains("WARNER") || n.contains("FOX")
        }
        "CAT_SPORT" -> items.filter {
            val n = it.name.uppercase()
            n.contains("SPORT") || n.contains("DAZN") || n.contains("UFC") || n.contains("WWE") || n.contains("BUNDESLIGA")
        }
        "CAT_NEWS" -> items.filter {
            val n = it.name.uppercase()
            n.contains("NEWS") || n.contains("BBC") || n.contains("NAT GEO") || n.contains("NATURE") || n.contains("DOC")
        }
        else -> items
    }

    private fun buildChannelGridCard(item: ChanItem, isCurrent: Boolean, isFav: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(14f), kit.dpi(10f), kit.dpi(14f), kit.dpi(10f))
            background = kit.cardStateBg(selected = isCurrent)
            tag = item
            kit.makeFocusable(this, 1.04f)
            setOnClickListener {
                chanIdx = item.originalIndex
                openFull()
            }
            setOnLongClickListener {
                toggleFavWithToast(item.name)
                renderTab(1, focusFirst = false)
                true
            }
        }

        // Number badge
        val numBadge = kit.txt(item.number, 14f, if (isCurrent) t.onPrimary else t.primary, weight = 2, mono = true).apply {
            gravity = Gravity.CENTER
            background = if (isCurrent) kit.primaryGrad(t.buttonRadius) else kit.shape(t.surfaceElevated, t.buttonRadius, t.border, 1f)
        }
        card.addView(numBadge, LinearLayout.LayoutParams(kit.dpi(44f), kit.dpi(44f)).apply {
            marginEnd = kit.dpi(12f)
        })

        // Name + quality / source tags
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(kit.txt(item.name, 14.5f, t.text, weight = 2).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, kit.dpi(5f), 0, 0)
        }
        val srcTag = if (item.isIptv) "IPTV" else "SAT"
        badgeRow.addView(kit.txt(srcTag, 11.5f, t.secondary, weight = 2, mono = true).apply {
            setPadding(kit.dpi(7f), kit.dpi(2f), kit.dpi(7f), kit.dpi(2f))
            background = kit.shape(kit.alpha(t.secondary, 0.16f), 6f)
        })
        val qual = when {
            item.name.contains("4K", true) -> "4K"
            item.name.contains("FHD", true) -> "FHD"
            item.name.contains("HD", true) -> "HD"
            else -> null
        }
        if (qual != null) {
            badgeRow.addView(kit.txt(qual, 11.5f, t.primary, weight = 2, mono = true).apply {
                setPadding(kit.dpi(7f), kit.dpi(2f), kit.dpi(7f), kit.dpi(2f))
                background = kit.shape(kit.alpha(t.primary, 0.16f), 6f)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = kit.dpi(6f) })
        }
        if (isCurrent) {
            badgeRow.addView(kit.txt("● LIVE", 11.5f, t.success, weight = 2, mono = true).apply {
                setPadding(kit.dpi(8f), 0, 0, 0)
            })
        }
        info.addView(badgeRow)
        card.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (isFav) {
            card.addView(kit.txt("★", 18f, t.warning, weight = 2).apply {
                setPadding(kit.dpi(6f), 0, 0, 0)
            })
        }

        return card
    }

    // ========================================================================= TAB 2: SUBTITLE STUDIO

    private fun buildSubtitleStudioTab(): View {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(4f), kit.dpi(4f), kit.dpi(4f), kit.dpi(16f))
            clipChildren = false
            clipToPadding = false
        }

        // Live Subtitle Preview Cinema Stage
        val previewBox = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF101320.toInt(), 0xFF1A1526.toInt(), 0xFF0A0D14.toInt())
            ).apply {
                cornerRadius = kit.dp(t.cardRadius)
                setStroke(kit.dpi(t.borderWidthDp), t.border)
            }
            setPadding(kit.dpi(20f), kit.dpi(18f), kit.dpi(20f), kit.dpi(18f))
        }
        previewBox.addView(
            kit.pill(kit.str("معاينة مباشرة للترجمة", "Live Subtitle Preview"), Color.WHITE, 0x55000000, 0x33FFFFFF),
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START)
        )
        studioPreviewSub = OutlineTextView(this).apply {
            gravity = Gravity.CENTER
            text = kit.str("هكذا تظهر الترجمة الفورية المتزامنة على شاشتك", "This is how live synced subtitles appear on screen")
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            SubStyle.apply(this@MainActivity, this)
        }
        previewBox.addView(
            studioPreviewSub,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = kit.dpi(36f)
            }
        )
        root.addView(previewBox, LinearLayout.LayoutParams(MATCH_PARENT, kit.dpi(132f)).apply {
            bottomMargin = kit.dpi(14f)
        })

        // Two-column studio settings
        val cols = LinearLayout(this).apply {
            orientation = if (kit.isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }

        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }

        // Left: Target Language, Source Language, Speed/Accuracy Mode, Scene Captions
        leftCol.addView(buildSettingActionCard(
            R.drawable.ic_globe,
            kit.str("لغة الترجمة", "Target Language"),
            Prefs.target(this).label
        ) {
            showPickerModal(kit.str("اختر لغة الترجمة", "Target Language"), Config.TARGETS.map { it.label }, Prefs.targetIdx(this)) {
                Prefs.setTargetIdx(this, it); OverlayHost.get(this)?.restyle(); renderTab(2, focusFirst = false)
            }
        })

        leftCol.addView(buildSettingActionCard(
            R.drawable.ic_live,
            kit.str("لغة القناة / الفيلم", "Channel / Audio Language"),
            Prefs.source(this).label
        ) {
            showPickerModal(kit.str("اختر لغة القناة", "Source Language"), Config.SOURCES.map { it.label }, Prefs.sourceIdx(this)) {
                Prefs.setSourceIdx(this, it); renderTab(2, focusFirst = false)
            }
        })

        // Speed/Accuracy Mode chips
        val modeCard = buildGroupCard(kit.str("سرعة ودقة الترجمة", "Speed & Accuracy"))
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
        Config.MODES.forEachIndexed { idx, m ->
            val sel = idx == Prefs.modeIdx(this)
            val chip = kit.txt(m.label.substringBefore(" ("), 14f, if (sel) t.onPrimary else t.text, weight = if (sel) 2 else 1).apply {
                gravity = Gravity.CENTER
                setPadding(kit.dpi(10f), kit.dpi(10f), kit.dpi(10f), kit.dpi(10f))
                background = if (sel) kit.primaryButtonBg(t.buttonRadius) else kit.cardStateBg(radius = t.buttonRadius, baseFill = t.surfaceElevated)
                kit.makeFocusable(this, 1.04f)
                setOnClickListener { Prefs.setModeIdx(this@MainActivity, idx); renderTab(2, focusFirst = false) }
            }
            modeRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < Config.MODES.lastIndex) marginEnd = kit.dpi(8f)
            })
        }
        modeCard.addView(modeRow)
        leftCol.addView(modeCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) })

        leftCol.addView(buildSettingActionCard(
            R.drawable.ic_screen,
            kit.str("ترجمة عناوين المشهد", "Scene Captions (OCR)"),
            if (Prefs.screenText(this)) kit.str("مفعّلة ✓", "Enabled ✓") else kit.str("متوقفة", "Off")
        ) {
            Prefs.setScreenText(this, !Prefs.screenText(this))
            renderTab(2, focusFirst = false)
        })

        // Right: Font Family, Font Size stepper, Color swatches, Sync stepper
        val faceCard = buildGroupCard(kit.str("نوع الخط", "Subtitle Font"))
        val faceRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
        Config.FACES.forEachIndexed { idx, f ->
            val sel = idx == Prefs.faceIdx(this)
            val chip = kit.txt(f.label, 15f, if (sel) t.onPrimary else t.text, weight = 2).apply {
                gravity = Gravity.CENTER
                typeface = Fonts.get(this@MainActivity, idx)
                setPadding(kit.dpi(10f), kit.dpi(10f), kit.dpi(10f), kit.dpi(10f))
                background = if (sel) kit.primaryButtonBg(t.buttonRadius) else kit.cardStateBg(radius = t.buttonRadius, baseFill = t.surfaceElevated)
                kit.makeFocusable(this, 1.04f)
                setOnClickListener {
                    Prefs.setFaceIdx(this@MainActivity, idx)
                    OverlayHost.get(this@MainActivity)?.restyle()
                    renderTab(2, focusFirst = false)
                }
            }
            faceRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (idx < Config.FACES.lastIndex) marginEnd = kit.dpi(8f)
            })
        }
        faceCard.addView(faceRow)
        rightCol.addView(faceCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) })

        // Font Size stepper
        val sizeCard = buildGroupCard(kit.str("حجم الخط", "Font Size"))
        val sizeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        sizeRow.addView(buildStepButton("−") {
            Prefs.setFontIdx(this, (Prefs.fontIdx(this) - 1).coerceAtLeast(0))
            OverlayHost.get(this)?.restyle(); renderTab(2, focusFirst = false)
        })
        sizeRow.addView(kit.txt("${Prefs.fontSp(this)} sp", 18f, t.primary, weight = 2, mono = true).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        sizeRow.addView(buildStepButton("+") {
            Prefs.setFontIdx(this, (Prefs.fontIdx(this) + 1).coerceAtMost(Config.FONT_SIZES.lastIndex))
            OverlayHost.get(this)?.restyle(); renderTab(2, focusFirst = false)
        })
        sizeCard.addView(sizeRow)
        rightCol.addView(sizeCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) })

        // Subtitle Color swatches
        val colorCard = buildGroupCard(kit.str("لون الترجمة", "Subtitle Color"))
        val swatchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        Config.COLORS.forEachIndexed { idx, (label, c) ->
            val sel = idx == Prefs.colorIdx(this)
            val btn = FrameLayout(this).apply {
                val normal = kit.shape(c, 999f, if (sel) t.primary else 0x55FFFFFF, if (sel) 3f else 1.5f)
                val focused = kit.shape(c, 999f, t.focusRing, 3.5f)
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), focused)
                    addState(intArrayOf(), normal)
                }
                contentDescription = label
                kit.makeFocusable(this, 1.12f)
                setOnClickListener {
                    Prefs.setColorIdx(this@MainActivity, idx)
                    OverlayHost.get(this@MainActivity)?.restyle()
                    renderTab(2, focusFirst = false)
                }
            }
            if (sel) {
                btn.addView(kit.txt("✓", 16f, Color.BLACK, weight = 2), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            }
            swatchRow.addView(btn, LinearLayout.LayoutParams(kit.dpi(40f), kit.dpi(40f)).apply { marginEnd = kit.dpi(12f) })
        }
        colorCard.addView(swatchRow)
        rightCol.addView(colorCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) })

        // Sync Offset stepper
        val syncCard = buildGroupCard(kit.str("ضبط التزامن اليدوي", "Manual Sync Fine-Tune"))
        val syncRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        syncRow.addView(buildStepButton("−0.25") {
            Prefs.setSyncAdjustMs(this, Prefs.syncAdjustMs(this) - 250); renderTab(2, focusFirst = false)
        })
        syncRow.addView(kit.txt(fmtAdj(Prefs.syncAdjustMs(this)), 16f, t.secondary, weight = 2, mono = true).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        syncRow.addView(buildStepButton("+0.25") {
            Prefs.setSyncAdjustMs(this, Prefs.syncAdjustMs(this) + 250); renderTab(2, focusFirst = false)
        })
        syncRow.addView(buildStepButton(kit.str("تصفير", "0")) {
            Prefs.setSyncAdjustMs(this, 0L); renderTab(2, focusFirst = false)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = kit.dpi(8f)
        })
        syncCard.addView(syncRow)
        rightCol.addView(syncCard)

        if (kit.isPhone) {
            cols.addView(leftCol, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            cols.addView(rightCol, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = kit.dpi(10f) })
        } else {
            cols.addView(leftCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = kit.dpi(14f) })
            cols.addView(rightCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(cols)
        scroll.addView(root)
        return scroll
    }

    // ========================================================================= TAB 3: SOURCES & WIFI IPTV

    private fun buildSourcesTab(): View {
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; clipChildren = false }
        val root = LinearLayout(this).apply {
            orientation = if (kit.isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPadding(kit.dpi(4f), kit.dpi(6f), kit.dpi(4f), kit.dpi(16f))
            clipChildren = false
        }

        // Card 1: IPTV Playlist & Wi-Fi Upload
        val iptvCard = buildGroupCard(kit.str("قنوات IPTV والربط بالهاتف", "IPTV Playlist & Wi-Fi Sync"))
        val ipChans = Playlist.channels(this)
        val recFile = Playlist.receiverFile()
        iptvCard.addView(kit.txt(
            kit.str(
                if (ipChans.isNotEmpty()) "محمّل حالياً: ${ipChans.size} قناة" + (if (recFile != null) " (${recFile.name})" else "")
                else "لا توجد قائمة IPTV محمّلة بعد",
                if (ipChans.isNotEmpty()) "Loaded: ${ipChans.size} channels" else "No IPTV playlist loaded yet"
            ),
            15f,
            if (ipChans.isNotEmpty()) t.success else t.textSecondary,
            weight = 2
        ).apply { setPadding(0, 0, 0, kit.dpi(12f)) })

        iptvCard.addView(buildPrimaryActionBtn(kit.str("إرسال قائمة IPTV من الجوال (Wi-Fi)", "Send IPTV Playlist via Wi-Fi")) {
            startLink()
        })
        iptvCard.addView(buildSecondaryActionBtn(kit.str("إعادة قراءة القنوات الآن", "Reload Channels Now")) {
            Playlist.reset()
            loadSources()
            Toast.makeText(this, kit.str("✓ تم تحديث القنوات (${Playlist.channels(this).size})", "✓ Reloaded (${Playlist.channels(this).size})"), Toast.LENGTH_SHORT).show()
            renderTab(3, focusFirst = false)
        })
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            iptvCard.addView(buildSecondaryActionBtn(kit.str("منح إذن قراءة ملفات الرسيفر", "Grant Receiver Storage Access")) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
            })
        }

        // Card 2: Satellite / Receiver Tuner
        val satCard = buildGroupCard(kit.str("القنوات الفضائية (الدش / الرسيفر)", "Satellite / Receiver Tuner"))
        satCard.addView(kit.txt(TvSource.summary(this), 15f, t.text, weight = 1).apply {
            setPadding(0, 0, 0, kit.dpi(8f))
        })
        satCard.addView(kit.txt(
            kit.str(
                "للترجمة فوق قنوات الدش (مثل BBC News): افتح القناة من الرسيفر واضغط زر الترجمة (${Prefs.keyName(Prefs.toggleKey(this))}) في الريموت، أو شغّل الترجمة من الرئيسية.",
                "To translate satellite channels (like BBC News): watch on the receiver and press the translation key (${Prefs.keyName(Prefs.toggleKey(this))}) on your remote."
            ),
            14f,
            t.textSecondary
        ).apply { setPadding(0, 0, 0, kit.dpi(14f)) })

        satCard.addView(buildPrimaryActionBtn(
            if (CaptureService.running) kit.str("إيقاف ترجمة الدش والتطبيقات", "Stop Overlay Translation")
            else kit.str("تشغيل الترجمة فوق الدش والتطبيقات", "Start Satellite / Overlay Translation")
        ) {
            Toggle.toggle(this)
            ui.postDelayed({ renderTab(3, focusFirst = false) }, 600)
        })

        if (TvSource.inputs(this).isNotEmpty() && !TvSource.canReadChannels(this)) {
            satCard.addView(buildSecondaryActionBtn(kit.str("منح إذن قراءة قنوات الرسيفر", "Grant EPG Permission")) {
                try { requestPermissions(arrayOf(TvSource.PERM_EPG), 21) } catch (_: Exception) { }
            })
        }

        if (kit.isPhone) {
            root.addView(iptvCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(12f) })
            root.addView(satCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        } else {
            root.addView(iptvCard, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = kit.dpi(14f) })
            root.addView(satCard, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        scroll.addView(root)
        return scroll
    }

    // ========================================================================= TAB 4: SETTINGS & THEMES

    private fun buildSettingsTab(): View {
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; clipChildren = false }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(4f), kit.dpi(4f), kit.dpi(4f), kit.dpi(18f))
            clipChildren = false
        }

        // Theme Gallery Header
        root.addView(kit.txt(kit.str("اختر مظهر التطبيق (الثيم)", "Choose App Theme"), 18f, t.text, weight = 2).apply {
            setPadding(kit.dpi(4f), 0, kit.dpi(4f), kit.dpi(10f))
        })

        // 3 Interactive Theme Cards (Cinematic, Aurora Glass, Control Room)
        val themeRow = LinearLayout(this).apply {
            orientation = if (kit.isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
        }
        val activeThemeId = Prefs.themeIdx(this)
        UiThemes.ALL.forEachIndexed { idx, palette ->
            val selected = idx == activeThemeId
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(kit.dpi(16f), kit.dpi(14f), kit.dpi(16f), kit.dpi(14f))
                background = kit.cardStateBg(radius = palette.cardRadius, selected = selected)
                kit.makeFocusable(this, 1.04f)
                setOnClickListener {
                    if (Prefs.themeIdx(this@MainActivity) != idx) {
                        Prefs.setThemeIdx(this@MainActivity, idx)
                        rebuildUi(focusTarget = "nav")
                    }
                }
            }

            // Palette preview strip
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            listOf(palette.bg, palette.surface, palette.primary, palette.secondary, palette.focusRing).forEach { c ->
                top.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        setStroke(kit.dpi(1.5f), if (palette.isLight) 0x33000000 else 0x44FFFFFF)
                    }
                }, LinearLayout.LayoutParams(kit.dpi(20f), kit.dpi(20f)).apply { marginEnd = kit.dpi(6f) })
            }
            top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            if (selected) {
                top.addView(kit.pill(kit.str("✓ مُفعّل", "✓ Active"), t.onPrimary, t.primary))
            }
            card.addView(top)

            card.addView(kit.txt(kit.str(palette.nameAr, palette.nameEn), 17f, t.text, weight = 2).apply {
                setPadding(0, kit.dpi(10f), 0, kit.dpi(4f))
            })
            card.addView(kit.txt(kit.str(palette.descAr, palette.descEn), 13.5f, t.textSecondary))

            if (kit.isPhone) {
                themeRow.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) })
            } else {
                themeRow.addView(card, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (idx < UiThemes.ALL.lastIndex) marginEnd = kit.dpi(12f)
                })
            }
        }
        root.addView(themeRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(16f) })

        // System, Language & Remote Controls Grid
        root.addView(kit.txt(kit.str("الريموت واللغة والنظام", "Remote, Language & System"), 18f, t.text, weight = 2).apply {
            setPadding(kit.dpi(4f), 0, kit.dpi(4f), kit.dpi(10f))
        })

        val settingsCols = LinearLayout(this).apply {
            orientation = if (kit.isPhone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
        }
        val colA = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        val colB = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }

        colA.addView(buildSettingActionCard(
            R.drawable.ic_globe,
            kit.str("لغة الواجهة", "Interface Language"),
            if (kit.isArabic) "العربية (RTL)" else "English (LTR)"
        ) {
            Prefs.setUiLang(this, if (kit.isArabic) "en" else "ar")
            rebuildUi(focusTarget = "nav")
        })

        colA.addView(buildSettingActionCard(
            R.drawable.ic_remote,
            kit.str("خدمة زر الريموت", "Remote Key Service"),
            if (RemoteKeyService.isEnabled(this)) kit.str("مفعّلة ✓", "Enabled ✓") else kit.str("فعّلها", "Enable")
        ) { openA11y() })

        colA.addView(buildSettingActionCard(
            R.drawable.ic_remote,
            kit.str("زر الترجمة في الريموت", "Translation Remote Key"),
            Prefs.keyName(Prefs.toggleKey(this))
        ) { showKeyLearnModal() })

        colB.addView(buildSettingActionCard(
            R.drawable.ic_screen,
            kit.str("العرض فوق التطبيقات", "Draw Over Apps"),
            if (Settings.canDrawOverlays(this)) kit.str("مسموح ✓", "Allowed ✓") else kit.str("اختياري", "Optional")
        ) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
        })

        colB.addView(buildSettingActionCard(
            R.drawable.ic_sync,
            kit.str("التحقق من التحديثات", "Check for Updates"),
            "v${BuildConfig.VERSION_NAME}"
        ) {
            Updater.checkAndPrompt(this) {
                Toast.makeText(this, kit.str("لديك أحدث إصدار ✓", "You have the latest version ✓"), Toast.LENGTH_SHORT).show()
            }
        })

        // Creative Animated QAYVEX Developer Signature placed prominently at bottom-end of Settings
        val devBadgeWrap = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        val devBadge = DevSignatureView(this, t).apply {
            contentDescription = "QAYVEX — تخيل ما يتجاوز الغد"
            kit.makeFocusable(this, 1.04f) { has -> pulse(has) }
            setOnClickListener {
                pulse(true)
                Toast.makeText(this@MainActivity, "QAYVEX · تخيل ما يتجاوز الغد", Toast.LENGTH_SHORT).show()
            }
        }
        val badgeW = if (kit.isPhone) MATCH_PARENT else kit.dpi(260f)
        val badgeH = kit.dpi(if (kit.isPhone) 142f else 150f)
        devBadgeWrap.addView(
            devBadge,
            FrameLayout.LayoutParams(badgeW, badgeH, if (kit.isPhone) Gravity.CENTER_HORIZONTAL else (Gravity.BOTTOM or Gravity.END))
        )

        if (kit.isPhone) {
            settingsCols.addView(colA, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            settingsCols.addView(colB, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            root.addView(settingsCols)
            root.addView(devBadgeWrap, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = kit.dpi(12f)
            })
        } else {
            colB.addView(devBadgeWrap, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = kit.dpi(8f)
            })
            settingsCols.addView(colA, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = kit.dpi(14f) })
            settingsCols.addView(colB, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            root.addView(settingsCols)
        }
        scroll.addView(root)
        return scroll
    }

    // ========================================================================= Shared Component Builders

    private fun buildGroupCard(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(kit.dpi(16f), kit.dpi(14f), kit.dpi(16f), kit.dpi(14f))
        background = kit.shape(t.surface, t.cardRadius, t.border, t.borderWidthDp)
        clipChildren = false
        clipToPadding = false
        addView(kit.txt(title, 15f, t.textSecondary, weight = 2).apply {
            setPadding(0, 0, 0, kit.dpi(10f))
        })
    }

    private fun buildSettingActionCard(iconRes: Int, label: String, value: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(16f), kit.dpi(14f), kit.dpi(16f), kit.dpi(14f))
            background = kit.cardStateBg()
            kit.makeFocusable(this, 1.03f)
            setOnClickListener { onClick() }
        }
        row.addView(kit.icon(iconRes, t.primary, 22f))
        row.addView(kit.txt(label, 15f, t.text, weight = 1).apply {
            setPadding(kit.dpi(12f), 0, kit.dpi(12f), 0)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(kit.txt(value, 14.5f, t.primary, weight = 2))
        row.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = kit.dpi(10f)
        }
        return row
    }

    private fun buildStepButton(label: String, onClick: () -> Unit): View =
        kit.txt(label, 15f, t.text, weight = 2, mono = true).apply {
            gravity = Gravity.CENTER
            setPadding(kit.dpi(16f), kit.dpi(10f), kit.dpi(16f), kit.dpi(10f))
            background = kit.cardStateBg(radius = t.buttonRadius, baseFill = t.surfaceElevated)
            kit.makeFocusable(this, 1.06f)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        }

    private fun buildPrimaryActionBtn(label: String, onClick: () -> Unit): View =
        kit.txt(label, 15f, t.onPrimary, weight = 2).apply {
            gravity = Gravity.CENTER
            setPadding(kit.dpi(18f), kit.dpi(13f), kit.dpi(18f), kit.dpi(13f))
            background = kit.primaryButtonBg()
            kit.makeFocusable(this, 1.03f)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) }
        }

    private fun buildSecondaryActionBtn(label: String, onClick: () -> Unit): View =
        kit.txt(label, 14.5f, t.text, weight = 1).apply {
            gravity = Gravity.CENTER
            setPadding(kit.dpi(16f), kit.dpi(12f), kit.dpi(16f), kit.dpi(12f))
            background = kit.cardStateBg(radius = t.buttonRadius, baseFill = t.surfaceElevated)
            kit.makeFocusable(this, 1.03f)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(10f) }
        }

    // ========================================================================= Sources & Live Video Preview

    private fun loadSources() {
        val list = ArrayList(TvSource.sources(this).filter { it.channels.isNotEmpty() || it.inputId != null })
        if (Playlist.channels(this).isNotEmpty()) list.add(Source(iptvKey, "IP Channels", emptyList(), null))
        sources = list
        srcIdx = srcIdx.coerceIn(0, maxOf(0, sources.size - 1))
        if (activeTab == 0) showSource()
    }

    private fun showSource() {
        val st = strip ?: return
        val ph = placeholder ?: return
        stopPreview()
        st.removeAllViews()
        val src = sources.getOrNull(srcIdx)
        val phTxt = ph.findViewWithTag<TextView>("ph")
        if (src == null) {
            ph.visibility = View.VISIBLE
            segA?.text = kit.str("الرسيفر", "Receiver")
            segB?.visibility = View.GONE
            infoBar?.text = ""
            phTxt?.text = buildString {
                append(TvSource.summary(this@MainActivity)).append("\n\n")
                append(kit.str(
                    "الترجمة تعمل فوق أي قناة:\nشاهد من مشغّل الرسيفر واضغط زر الترجمة في الريموت.",
                    "Live subtitles work over any channel:\nWatch on your receiver and press the translation key."
                ))
            }
            return
        }

        segA?.text = src.label
        val otherLabel = sources.getOrNull((srcIdx + 1) % sources.size)?.takeIf { sources.size > 1 }?.label ?: ""
        segB?.text = otherLabel
        segB?.visibility = if (otherLabel.isEmpty()) View.GONE else View.VISIBLE

        val favs = Prefs.favorites(this)
        if (src.key == iptvKey) {
            val chans = Playlist.channels(this)
            chanIdx = chanIdx.coerceIn(0, maxOf(0, chans.size - 1))
            val from = maxOf(0, chanIdx - 20)
            val to = minOf(chans.size, from + 60)
            for (i in from until to) {
                st.addView(buildStripTile("${i + 1}", chans[i].name, i, favs.contains(chans[i].name)) { previewIptv(i) })
            }
            previewIptv(chanIdx)
            val at = chanIdx - from
            st.post {
                st.getChildAt(at)?.let { c -> stripScroll?.scrollTo(maxOf(0, c.left - kit.dpi(40f)), 0) }
            }
        } else {
            chanIdx = chanIdx.coerceIn(0, maxOf(0, src.channels.size - 1))
            if (src.channels.isEmpty()) {
                st.addView(buildStripTile("SAT", kit.str("البث الفضائي المباشر (ملء الشاشة)", "Live Satellite (Fullscreen)"), 0, false) {})
            } else {
                src.channels.forEachIndexed { i, ch ->
                    st.addView(buildStripTile(ch.number, ch.name, i, favs.contains(ch.name)) { previewTv(src, i) })
                }
            }
            previewTv(src, chanIdx)
        }
    }

    private fun buildStripTile(num: String, name: String, i: Int, isFav: Boolean, onFocusZap: () -> Unit): View {
        val active = i == chanIdx
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dpi(14f), kit.dpi(8f), kit.dpi(14f), kit.dpi(8f))
            background = kit.cardStateBg(selected = active)
            kit.makeFocusable(this, 1.06f) { has ->
                if (has) {
                    ui.removeCallbacks(zap)
                    pendingZap = { chanIdx = i; onFocusZap() }
                    ui.postDelayed(zap, 420)
                }
            }
            setOnClickListener { chanIdx = i; openFull() }
            setOnLongClickListener { toggleFavWithToast(name); showSource(); true }
        }

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(kit.txt(num, 13f, t.primary, weight = 2, mono = true))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        if (isFav) top.addView(kit.txt("★", 13f, t.warning, weight = 2))
        tile.addView(top)

        tile.addView(kit.txt(name, 14f, t.text, weight = 1).apply {
            setPadding(0, kit.dpi(5f), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        tile.layoutParams = LinearLayout.LayoutParams(kit.dpi(158f), MATCH_PARENT).apply {
            marginEnd = kit.dpi(10f)
        }
        return tile
    }

    private var pendingZap: (() -> Unit)? = null
    private val zap = Runnable { pendingZap?.invoke() }

    private fun previewTv(src: Source, i: Int) {
        val sf = screenFrame ?: return
        placeholder?.visibility = View.GONE
        if (iptv != null) stopPreview()
        val tv = tvView ?: TvView(this).also {
            tvView = it
            sf.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            it.setCallback(object : TvView.TvInputCallback() {
                override fun onVideoUnavailable(inputId: String?, reason: Int) {
                    infoBar?.text = "${infoBar?.text.toString().substringBefore("  ·")}  · ${kit.str("لا تتوفر صورة", "No video")}"
                }
            })
        }
        val ch = src.channels.getOrNull(i)
        TvSource.tune(tv, src, ch)
        try { tv.setStreamVolume(0f) } catch (_: Exception) { }
        infoBar?.text = if (ch != null) "●  ${ch.number}  ·  ${ch.name}" else "●  ${src.label}"
    }

    private fun previewIptv(i: Int) {
        val sf = screenFrame ?: return
        val chans = Playlist.channels(this)
        val ch = chans.getOrNull(i) ?: return
        placeholder?.visibility = View.GONE
        tvView?.let { try { it.reset() } catch (_: Exception) { }; sf.removeView(it) }
        tvView = null
        val pv = playerView ?: PlayerView(this).also {
            it.useController = false
            it.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            playerView = it
            sf.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val p = iptv ?: ExoPlayer.Builder(this).build().also { iptv = it; pv.player = it }
        p.volume = 0f
        if (ch.url.contains(".m3u8", true)) p.setMediaItem(MediaItem.fromUri(ch.url))
        else p.setMediaSource(
            androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(TeeDataSource.Factory(TeeHub.get(ch.url)) { 0L })
                .createMediaSource(MediaItem.fromUri(ch.url))
        )
        p.prepare(); p.playWhenReady = true
        val star = if (Prefs.favorites(this).contains(ch.name)) "  ★" else ""
        infoBar?.text = "●  ${i + 1}  ·  ${ch.name}$star"
    }

    private fun stopPreview() {
        ui.removeCallbacks(zap)
        tvView?.let { try { it.reset() } catch (_: Exception) { }; (it.parent as? ViewGroup)?.removeView(it) }
        tvView = null
        if (iptv != null) TeeHub.idle()
        iptv?.release(); iptv = null
        playerView?.let { (it.parent as? ViewGroup)?.removeView(it) }; playerView = null
    }

    private fun openFull() {
        val src = sources.getOrNull(srcIdx) ?: run {
            Toast.makeText(this, kit.str("أضف قائمة قنوات أولاً من المصادر", "Add a playlist from Sources first"), Toast.LENGTH_SHORT).show()
            return
        }
        stopPreview()
        val idx = chanIdx
        ui.postDelayed({
            if (src.key == iptvKey) PlayerActivity.open(this, idx) else TvActivity.open(this, src, idx)
        }, 300)
    }

    private fun nextSource() {
        if (sources.size < 2) {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager() && Playlist.channels(this).isEmpty()) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))); return } catch (_: Exception) { }
            }
            Toast.makeText(this, kit.str("لا يوجد مصدر آخر متاح حالياً", "No other source available"), Toast.LENGTH_SHORT).show()
            return
        }
        srcIdx = (srcIdx + 1) % sources.size
        chanIdx = 0
        if (activeTab == 0) showSource()
    }

    // ========================================================================= Quick Options & Live Preview

    private fun onQuickTile(key: String) {
        when (key) {
            "lang" -> {
                showPickerModal(kit.str("لغة الترجمة", "Target Language"), Config.TARGETS.map { it.label }, Prefs.targetIdx(this)) {
                    Prefs.setTargetIdx(this, it); OverlayHost.get(this)?.restyle(); refreshDynamic()
                }
                return
            }
            "sync", "font" -> {
                adjusting = if (adjusting == key) null else key
                if (adjusting != null) showLiveSubPreview() else hideLiveSubPreview()
            }
            "color" -> {
                Prefs.setColorIdx(this, (Prefs.colorIdx(this) + 1) % Config.COLORS.size)
                OverlayHost.get(this)?.restyle()
                showLiveSubPreview(autoHideMs = 2600)
            }
            "scene" -> Prefs.setScreenText(this, !Prefs.screenText(this))
            "theme" -> {
                Prefs.setThemeIdx(this, (Prefs.themeIdx(this) + 1) % UiThemes.ALL.size)
                rebuildUi(focusTarget = "master")
                return
            }
        }
        refreshDynamic()
    }

    private val hidePreviewRun = Runnable { liveSubPreview?.visibility = View.GONE }

    private fun showLiveSubPreview(autoHideMs: Long = 0L) {
        val v = liveSubPreview ?: return
        SubStyle.apply(this, v)
        v.text = kit.str("مثال: هكذا تظهر الترجمة المتزامنة", "Sample: Live synced subtitles preview")
        v.visibility = View.VISIBLE
        ui.removeCallbacks(hidePreviewRun)
        if (autoHideMs > 0) ui.postDelayed(hidePreviewRun, autoHideMs)
    }

    private fun hideLiveSubPreview() {
        ui.removeCallbacks(hidePreviewRun)
        liveSubPreview?.visibility = View.GONE
    }

    private fun adjust(keyCode: Int): Boolean {
        val k = adjusting ?: return false
        val plus = if (kit.isArabic) keyCode == KeyEvent.KEYCODE_DPAD_LEFT else keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val minus = if (kit.isArabic) keyCode == KeyEvent.KEYCODE_DPAD_RIGHT else keyCode == KeyEvent.KEYCODE_DPAD_LEFT
        when (k) {
            "sync" -> {
                if (plus || minus) Prefs.setSyncAdjustMs(this, Prefs.syncAdjustMs(this) + if (plus) 250 else -250)
                else return false
            }
            "font" -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT ->
                    Prefs.setFontIdx(this, (Prefs.fontIdx(this) + if (plus) 1 else -1).coerceIn(0, Config.FONT_SIZES.lastIndex))
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                    Prefs.setFaceIdx(this, (Prefs.faceIdx(this) + 1) % Config.FACES.size)
                else -> return false
            }
        }
        showLiveSubPreview()
        OverlayHost.get(this)?.let { it.restyle(); it.show("مثال: هكذا تظهر الترجمة", 2200) }
        refreshDynamic()
        return true
    }

    private fun fmtAdj(ms: Long): String {
        val sign = when { ms > 0 -> "+"; ms < 0 -> "−"; else -> "±" }
        val unit = kit.str(" ث", "s")
        return sign + String.format(Locale.US, "%.2f", kotlin.math.abs(ms) / 1000.0) + unit
    }

    private fun refreshDynamic() {
        clockView?.text = clockFmt.format(Date())
        val on = CaptureService.running
        statusPill.text = if (on) kit.str("●  تعمل", "●  Active") else kit.str("○  جاهز", "○  Ready")
        statusPill.setTextColor(if (on) t.success else t.textSecondary)
        statusPill.background = kit.shape(
            if (on) kit.alpha(t.success, 0.18f) else t.surfaceElevated,
            999f,
            if (on) t.success else t.border,
            1f
        )

        masterSub?.text = kit.str(
            "إلى ${Prefs.target(this).label} · ${if (Prefs.source(this).code == "auto") "تلقائي" else Prefs.source(this).label}",
            "To ${Prefs.target(this).label} · ${Prefs.source(this).english}"
        )
        masterTrack?.background = kit.shape(if (on) t.primary else t.border, 999f)
        masterKnob?.let { knob ->
            (knob.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.CENTER_VERTICAL or (if (on) Gravity.END else Gravity.START)
            knob.background = kit.shape(if (on) t.onPrimary else Color.WHITE, 999f)
            knob.requestLayout()
        }

        tileValues["lang"]?.text = Prefs.target(this).label
        tileValues["sync"]?.apply {
            text = if (adjusting == "sync") "◀  ${fmtAdj(Prefs.syncAdjustMs(this@MainActivity))}  ▶" else fmtAdj(Prefs.syncAdjustMs(this@MainActivity))
            setTextColor(if (adjusting == "sync") t.secondary else t.text)
        }
        tileValues["font"]?.apply {
            text = if (adjusting == "font") "◀ ${Prefs.fontSp(this@MainActivity)} ▶ · ${Config.FACES[Prefs.faceIdx(this@MainActivity)].label}"
            else "${Config.FACES[Prefs.faceIdx(this@MainActivity)].label} · ${Prefs.fontSp(this@MainActivity)}sp"
            setTextColor(if (adjusting == "font") t.secondary else t.text)
        }
        tileValues["scene"]?.text = if (Prefs.screenText(this)) kit.str("تعمل", "On") else kit.str("متوقفة", "Off")
        tileValues["theme"]?.text = kit.str(t.nameAr, t.nameEn)

        colorDots?.let { dots ->
            dots.removeAllViews()
            Config.COLORS.forEachIndexed { i, (_, c) ->
                val sel = i == Prefs.colorIdx(this)
                dots.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        setStroke(kit.dpi(if (sel) 2.5f else 1f), if (sel) t.primary else 0x55888888)
                    }
                }, LinearLayout.LayoutParams(kit.dpi(if (sel) 22f else 17f), kit.dpi(if (sel) 22f else 17f)).apply {
                    marginEnd = kit.dpi(6f)
                })
            }
        }
        studioPreviewSub?.let { SubStyle.apply(this, it) }
    }

    // ========================================================================= Custom Themed Modals

    private fun openModal(title: String, body: View, widthDp: Float = 480f, focusView: View? = null) {
        closeModal(restoreFocus = false)
        modalReturnFocus = currentFocus

        val dim = FrameLayout(this).apply {
            setBackgroundColor(t.overlayDim)
            isClickable = true
            isFocusable = true
            setOnClickListener { closeModal() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dpi(24f), kit.dpi(22f), kit.dpi(24f), kit.dpi(20f))
            background = kit.shape(t.surfaceElevated, t.modalRadius, t.border, t.borderWidthDp)
            elevation = kit.dp(20f)
            isClickable = true
        }
        card.addView(kit.txt(title, 20f, t.text, weight = 2).apply {
            setPadding(0, 0, 0, kit.dpi(14f))
        })
        card.addView(body)

        val w = minOf(kit.dpi(widthDp), (resources.displayMetrics.widthPixels * 0.9f).toInt())
        val maxH = (resources.displayMetrics.heightPixels * 0.82f).toInt()
        dim.addView(card, FrameLayout.LayoutParams(w, WRAP_CONTENT, Gravity.CENTER).apply {
            if (maxH > 0) setMargins(kit.dpi(16f), kit.dpi(24f), kit.dpi(16f), kit.dpi(24f))
        })

        dim.alpha = 0f
        card.scaleX = 0.94f; card.scaleY = 0.94f
        rootFrame.addView(dim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        dim.animate().alpha(1f).setDuration(220).start()
        card.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()

        modalOverlay = dim
        (focusView ?: body).post { (focusView ?: body).requestFocus() }
    }

    private fun closeModal(restoreFocus: Boolean = true): Boolean {
        val m = modalOverlay ?: return false
        (m.parent as? ViewGroup)?.removeView(m)
        modalOverlay = null
        RemoteKeyService.learning = false
        if (restoreFocus) modalReturnFocus?.post { modalReturnFocus?.requestFocus() }
        modalReturnFocus = null
        return true
    }

    private fun showPickerModal(title: String, items: List<String>, selectedIdx: Int, onPick: (Int) -> Unit) {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        var firstFocus: View? = null
        items.forEachIndexed { i, label ->
            val sel = i == selectedIdx
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dpi(16f), kit.dpi(12f), kit.dpi(16f), kit.dpi(12f))
                background = kit.cardStateBg(radius = t.buttonRadius, selected = sel)
                kit.makeFocusable(this, 1.02f)
                setOnClickListener {
                    closeModal()
                    onPick(i)
                }
            }
            row.addView(kit.txt(label, 16f, if (sel) t.primary else t.text, weight = if (sel) 2 else 1), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (sel) row.addView(kit.txt("✓", 16f, t.primary, weight = 2))
            list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(6f) })
            if (sel || firstFocus == null) firstFocus = row
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, minOf(kit.dpi(360f), kit.dpi(items.size * 54f)))
        }
        openModal(title, scroll, widthDp = 440f, focusView = firstFocus)
    }

    private fun showKeyLearnModal() {
        RemoteKeyService.learning = true
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        box.addView(kit.icon(R.drawable.ic_remote, t.primary, 48f))
        box.addView(kit.txt(
            kit.str("اضغط الآن الزر المطلوب في الريموت لتخصيصه لتشغيل/إيقاف الترجمة", "Press the remote button you want to assign for Translation"),
            15.5f,
            t.text
        ).apply { gravity = Gravity.CENTER; setPadding(0, kit.dpi(14f), 0, kit.dpi(18f)) })
        val cancel = buildSecondaryActionBtn(kit.str("إلغاء", "Cancel")) { closeModal() }
        box.addView(cancel)
        openModal(kit.str("تعيين زر الترجمة", "Assign Remote Key"), box, widthDp = 440f, focusView = cancel)
    }

    private fun startLink() {
        val srv = linkServer ?: LinkServer(this) { n ->
            ui.post {
                Toast.makeText(this, kit.str("✓ أُضيفت $n قناة", "✓ Added $n channels"), Toast.LENGTH_LONG).show()
                loadSources()
                if (activeTab == 3) renderTab(3, focusFirst = false)
            }
        }.also { linkServer = it }
        srv.start()
        val addr = srv.address()

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(kit.txt(
            kit.str(
                "افتح هذا الرابط من متصفح هاتفك (على نفس شبكة Wi-Fi) ثم الصق رابط M3U أو اختر ملف القنوات:",
                "Open this URL on your phone browser (same Wi-Fi) and paste your M3U link or upload the file:"
            ),
            15f,
            t.textSecondary
        ).apply { setPadding(0, 0, 0, kit.dpi(14f)) })

        box.addView(kit.txt(addr ?: kit.str("تعذّر معرفة عنوان الشبكة", "Network unavailable"), 20f, t.primary, weight = 2, mono = true).apply {
            gravity = Gravity.CENTER
            setPadding(kit.dpi(16f), kit.dpi(14f), kit.dpi(16f), kit.dpi(14f))
            background = kit.shape(t.surface, t.inputRadius, t.primary, 1.5f)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dpi(16f) })

        val ok = buildPrimaryActionBtn(kit.str("تم", "Done")) { closeModal() }
        box.addView(ok)
        openModal(kit.str("إرسال قائمة IPTV عبر Wi-Fi", "Send IPTV Playlist via Wi-Fi"), box, widthDp = 500f, focusView = ok)
    }

    private fun openA11y() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, kit.str("اختر «ترجمان» ثم فعّله", "Select Tarjuman and enable it"), Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, kit.str("افتح الإعدادات ← إمكانية الوصول ← ترجمان", "Open Settings → Accessibility → Tarjuman"), Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleFavWithToast(name: String) {
        val added = Prefs.toggleFavorite(this, name)
        Toast.makeText(
            this,
            if (added) kit.str("★ أُضيفت للمفضلة: $name", "★ Added to Favorites: $name")
            else kit.str("☆ أُزيلت من المفضلة: $name", "☆ Removed from Favorites: $name"),
            Toast.LENGTH_SHORT
        ).show()
    }

    // ========================================================================= Remote Key Handling

    private val digits = StringBuilder()
    private val jump = Runnable {
        val n = digits.toString().toIntOrNull(); digits.setLength(0)
        if (n != null && n in 1..Playlist.channels(this).size) {
            chanIdx = n - 1
            if (activeTab == 0) showSource() else openFull()
        }
    }

    private val satKeys = setOf(
        KeyEvent.KEYCODE_TV_SATELLITE, KeyEvent.KEYCODE_TV_SATELLITE_BS, KeyEvent.KEYCODE_TV_SATELLITE_CS,
        KeyEvent.KEYCODE_TV_SATELLITE_SERVICE, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_TV_ANTENNA_CABLE,
    )

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (RemoteKeyService.learning) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (k in Keys.SYSTEM) {
                    if (k == KeyEvent.KEYCODE_BACK) closeModal()
                    else Toast.makeText(this, kit.str("هذا زر خاص بالنظام (${Prefs.keyName(k)})، اختر زراً آخر", "System key, choose another"), Toast.LENGTH_SHORT).show()
                } else {
                    Prefs.setToggleKey(this, k)
                    closeModal()
                    Toast.makeText(this, kit.str("✓ زر الترجمة: ${Prefs.keyName(k)}", "✓ Translation key: ${Prefs.keyName(k)}"), Toast.LENGTH_LONG).show()
                    if (activeTab == 4) renderTab(4, focusFirst = false)
                }
                refreshDynamic()
            }
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            // Modal traps Back
            if (modalOverlay != null) {
                if (k == KeyEvent.KEYCODE_BACK) { closeModal(); return true }
                return super.dispatchKeyEvent(event)
            }

            // Colored remote shortcuts (Control Room / Universal TV)
            when (k) {
                KeyEvent.KEYCODE_PROG_GREEN -> { nextSource(); return true }
                KeyEvent.KEYCODE_PROG_BLUE -> { openFull(); return true }
                KeyEvent.KEYCODE_PROG_YELLOW -> {
                    val focusedChan = currentFocus?.tag as? ChanItem
                    val targetName = focusedChan?.name
                        ?: if (sources.getOrNull(srcIdx)?.key == iptvKey) Playlist.channels(this).getOrNull(chanIdx)?.name
                        else sources.getOrNull(srcIdx)?.channels?.getOrNull(chanIdx)?.name
                    if (targetName != null) {
                        toggleFavWithToast(targetName)
                        if (activeTab == 0) showSource() else if (activeTab == 1) renderTab(1, focusFirst = false)
                    }
                    return true
                }
            }

            if (k in satKeys) { nextSource(); return true }

            if ((k == KeyEvent.KEYCODE_CHANNEL_UP || k == KeyEvent.KEYCODE_CHANNEL_DOWN) && sources.getOrNull(srcIdx)?.key == iptvKey) {
                val n = Playlist.channels(this).size
                if (n > 0) {
                    chanIdx = (chanIdx + (if (k == KeyEvent.KEYCODE_CHANNEL_UP) 1 else -1) + n) % n
                    if (activeTab == 0) showSource()
                }
                return true
            }

            if (k in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && sources.getOrNull(srcIdx)?.key == iptvKey) {
                digits.append(k - KeyEvent.KEYCODE_0)
                infoBar?.text = "●  $digits"
                ui.removeCallbacks(jump)
                if (digits.length >= Playlist.channels(this).size.toString().length) jump.run() else ui.postDelayed(jump, 650)
                return true
            }

            if (adjusting != null) {
                if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) {
                    adjusting = null; hideLiveSubPreview(); refreshDynamic(); return true
                }
                if (adjust(k)) return true
            }

            // Trap-free Back: if focus is inside content, lift focus to top nav bar; if on non-Home tab, return Home
            if (k == KeyEvent.KEYCODE_BACK) {
                val navFocused = navButtons.any { it.hasFocus() }
                if (!navFocused) {
                    navButtons.getOrNull(activeTab)?.requestFocus()
                    return true
                } else if (activeTab != 0) {
                    activeTab = 0
                    updateNavStyles()
                    renderTab(0, focusFirst = false)
                    navButtons[0].requestFocus()
                    return true
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP && (k in satKeys || (adjusting != null && k in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)))) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
