package com.tarjuman.tv

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Unified Design System Tokens for Tarjuman (v1.0 Handoff Spec).
 * Supports 3 distinct switchable themes:
 *   0 = Cinematic (Dark Cinema — Obsidian + Amber/Crimson)
 *   1 = Aurora Glass (Luminous Frosted Glass — Pastel Aurora + Royal Blue/Violet)
 *   2 = Control Room (Broadcast Neon — Carbon + Electric Lime/Cyan + Remote Key Bar)
 *
 * Works seamlessly across Android TV (960x540dp+ remote D-pad), Tablet, and Phone (touch).
 */
data class ThemePalette(
    val id: Int,
    val nameAr: String,
    val nameEn: String,
    val descAr: String,
    val descEn: String,
    val isLight: Boolean,
    val bg: Int,
    val bgGrad: IntArray?,          // multi-stop background gradient (Aurora / ambient dark)
    val surface: Int,
    val surfaceElevated: Int,
    val surfaceFocused: Int,
    val border: Int,
    val borderWidthDp: Float,
    val primary: Int,
    val secondary: Int,
    val onPrimary: Int,
    val text: Int,
    val textSecondary: Int,
    val success: Int,
    val error: Int,
    val warning: Int,
    val focusRing: Int,
    val cardRadius: Float,
    val buttonRadius: Float,
    val inputRadius: Float,
    val modalRadius: Float,
    val overlayDim: Int,
    val remoteRed: Int = 0xFFFF4D4D.toInt(),
    val remoteGreen: Int = 0xFF3DDC6B.toInt(),
    val remoteYellow: Int = 0xFFFFD23F.toInt(),
    val remoteBlue: Int = 0xFF3D8BFF.toInt(),
)

object UiThemes {
    val CINEMATIC = ThemePalette(
        id = 0,
        nameAr = "سينمائي",
        nameEn = "Cinematic",
        descAr = "داكن سينمائي بلمسات ذهبية دافئة",
        descEn = "Deep obsidian with warm cinema amber",
        isLight = false,
        bg = 0xFF0A0A0C.toInt(),
        bgGrad = intArrayOf(0xFF0E0C15.toInt(), 0xFF0A0A0C.toInt(), 0xFF100C12.toInt()),
        surface = 0xFF16161A.toInt(),
        surfaceElevated = 0xFF202026.toInt(),
        surfaceFocused = 0xFF29241E.toInt(),
        border = 0xFF2A2A31.toInt(),
        borderWidthDp = 1f,
        primary = 0xFFFFB020.toInt(),
        secondary = 0xFFE5322D.toInt(),
        onPrimary = 0xFF111114.toInt(),
        text = 0xFFF5F5F7.toInt(),
        textSecondary = 0xFFA1A1AA.toInt(),
        success = 0xFF3DDC84.toInt(),
        error = 0xFFFF5A5F.toInt(),
        warning = 0xFFFFB020.toInt(),
        focusRing = 0xFFFFFFFF.toInt(),
        cardRadius = 16f,
        buttonRadius = 12f,
        inputRadius = 12f,
        modalRadius = 24f,
        overlayDim = 0xA606060A.toInt(),
    )

    val AURORA = ThemePalette(
        id = 1,
        nameAr = "أورورا زجاجي",
        nameEn = "Aurora Glass",
        descAr = "فاتح زجاجي مضيء بتدرجات باستيل ناعمة",
        descEn = "Luminous pastel aurora with frosted glass cards",
        isLight = true,
        bg = 0xFFE8F7F1.toInt(),
        bgGrad = intArrayOf(0xFFE8F7F1.toInt(), 0xFFEDE7FF.toInt(), 0xFFFFF0E6.toInt(), 0xFFE6F3FF.toInt()),
        surface = 0xB8FFFFFF.toInt(),          // ~72% frosted white
        surfaceElevated = 0xDCFFFFFF.toInt(),  // ~86% elevated glass
        surfaceFocused = 0xF5FFFFFF.toInt(),
        border = 0xE6FFFFFF.toInt(),           // 90% crisp white border
        borderWidthDp = 1f,
        primary = 0xFF3B6EF5.toInt(),
        secondary = 0xFF8B5CF6.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        text = 0xFF12151F.toInt(),
        textSecondary = 0xFF566074.toInt(),
        success = 0xFF12B76A.toInt(),
        error = 0xFFE5484D.toInt(),
        warning = 0xFFF79009.toInt(),
        focusRing = 0xFF2F6BFF.toInt(),
        cardRadius = 24f,
        buttonRadius = 999f,
        inputRadius = 16f,
        modalRadius = 28f,
        overlayDim = 0x9912151F.toInt(),
    )

    val CONTROL_ROOM = ThemePalette(
        id = 2,
        nameAr = "غرفة التحكم",
        nameEn = "Control Room",
        descAr = "لوحة بث احترافية داكنة بألوان النيون",
        descEn = "Broadcast carbon console with electric neon accents",
        isLight = false,
        bg = 0xFF0D1114.toInt(),
        bgGrad = intArrayOf(0xFF0B1014.toInt(), 0xFF0D1114.toInt(), 0xFF10181D.toInt()),
        surface = 0xFF151B20.toInt(),
        surfaceElevated = 0xFF1C242B.toInt(),
        surfaceFocused = 0xFF1E2D36.toInt(),
        border = 0xFF2A343C.toInt(),
        borderWidthDp = 1.5f,
        primary = 0xFFB6FF3B.toInt(),
        secondary = 0xFF22E1FF.toInt(),
        onPrimary = 0xFF0B1012.toInt(),
        text = 0xFFE8EEF2.toInt(),
        textSecondary = 0xFF8A98A3.toInt(),
        success = 0xFF3DDC6B.toInt(),
        error = 0xFFFF4D4D.toInt(),
        warning = 0xFFFFD23F.toInt(),
        focusRing = 0xFF22E1FF.toInt(),
        cardRadius = 8f,
        buttonRadius = 6f,
        inputRadius = 6f,
        modalRadius = 12f,
        overlayDim = 0xB3070A0D.toInt(),
    )

    val ALL = listOf(CINEMATIC, AURORA, CONTROL_ROOM)

    fun current(ctx: Context): ThemePalette = ALL[Prefs.themeIdx(ctx).coerceIn(0, ALL.lastIndex)]
}

/** Shared UI kit helpers: responsive metrics, theme drawables, focus ring & motion. */
class UiKit(private val ctx: Context, val t: ThemePalette) {
    private val dm = ctx.resources.displayMetrics
    private val easeOut = DecelerateInterpolator(2f)

    val widthDp: Float get() = dm.widthPixels / dm.density
    val isPhone: Boolean get() = widthDp < 600f
    val isTv: Boolean get() = widthDp >= 820f
    val isArabic: Boolean get() = Prefs.isRtl(ctx)

    fun str(ar: String, en: String): String = if (isArabic) ar else en
    fun dp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm)
    fun dpi(v: Float): Int = dp(v).toInt()

    fun alpha(color: Int, frac: Float): Int {
        val a = (frac.coerceIn(0f, 1f) * 255).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    /** Root background matching the active theme's gradient/color. */
    fun rootBg(): Drawable = if (t.bgGrad != null && t.bgGrad.size >= 2) {
        GradientDrawable(GradientDrawable.Orientation.TL_BR, t.bgGrad)
    } else {
        GradientDrawable().apply { setColor(t.bg) }
    }

    fun shape(
        fill: Int,
        radius: Float = t.cardRadius,
        stroke: Int? = null,
        strokeW: Float = t.borderWidthDp,
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radius)
        setColor(fill)
        if (stroke != null) setStroke(dpi(strokeW).coerceAtLeast(1), stroke)
    }

    /** Primary 135° gradient button background (Primary -> Secondary). */
    fun primaryGrad(radius: Float = t.buttonRadius, focused: Boolean = false): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(t.primary, t.secondary)).apply {
            cornerRadius = dp(radius)
            if (focused) setStroke(dpi(3f), t.focusRing)
        }

    /** Focusable card / tile background with 3dp high-contrast focus ring + touch ripple. */
    fun cardStateBg(
        radius: Float = t.cardRadius,
        baseFill: Int = t.surface,
        focusedFill: Int = t.surfaceFocused,
        baseStroke: Int = t.border,
        selected: Boolean = false,
    ): Drawable {
        val normal = shape(
            fill = if (selected) alpha(t.primary, if (t.isLight) 0.14f else 0.18f) else baseFill,
            radius = radius,
            stroke = if (selected) t.primary else baseStroke,
            strokeW = if (selected) 2f else t.borderWidthDp,
        )
        val focused = shape(
            fill = focusedFill,
            radius = radius,
            stroke = t.focusRing,
            strokeW = 3f,
        )
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), shape(
                fill = alpha(t.primary, if (t.isLight) 0.18f else 0.22f),
                radius = radius,
                stroke = t.primary,
                strokeW = 2f,
            ))
            addState(intArrayOf(), normal)
        }
        val rippleColor = ColorStateList.valueOf(alpha(t.primary, 0.22f))
        return RippleDrawable(rippleColor, states, shape(Color.WHITE, radius))
    }

    /** Primary CTA button background with gradient + 3dp focus ring. */
    fun primaryButtonBg(radius: Float = t.buttonRadius): Drawable {
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), primaryGrad(radius, focused = true))
            addState(intArrayOf(), primaryGrad(radius, focused = false))
        }
        return RippleDrawable(ColorStateList.valueOf(alpha(Color.WHITE, 0.25f)), states, shape(Color.WHITE, radius))
    }

    /** Navigation pill/tab background. */
    fun navBg(active: Boolean): Drawable {
        val radius = if (t.id == 2) t.buttonRadius else 999f
        val normalFill = if (active) alpha(t.primary, if (t.isLight) 0.18f else 0.22f) else Color.TRANSPARENT
        val normalStroke = if (active) t.primary else Color.TRANSPARENT
        val focused = shape(
            fill = if (active) alpha(t.primary, 0.30f) else t.surfaceElevated,
            radius = radius,
            stroke = t.focusRing,
            strokeW = 3f,
        )
        val normal = shape(fill = normalFill, radius = radius, stroke = normalStroke, strokeW = if (active) 1.5f else 0f)
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
        return RippleDrawable(ColorStateList.valueOf(alpha(t.primary, 0.2f)), states, shape(Color.WHITE, radius))
    }

    /** Crisp focus behavior: 150ms ease-out scale (1.06x on TV) + elevation lift. */
    fun makeFocusable(
        v: View,
        scale: Float = 1.05f,
        onFocus: ((Boolean) -> Unit)? = null,
    ) {
        v.isFocusable = true
        v.isClickable = true
        v.setOnFocusChangeListener { view, has ->
            val targetScale = if (has) scale else 1f
            view.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .translationZ(if (has) dp(12f) else 0f)
                .setDuration(150)
                .setInterpolator(easeOut)
                .start()
            view.elevation = if (has) dp(10f) else dp(2f)
            onFocus?.invoke(has)
        }
    }

    private fun appTypeface(weight: Int, mono: Boolean): Typeface {
        if (mono) return Typeface.create(Typeface.MONOSPACE, if (weight >= 2) Typeface.BOLD else Typeface.NORMAL)
        return when (weight) {
            2 -> Typeface.create("sans-serif", Typeface.BOLD)
            1 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.create("sans-serif", Typeface.NORMAL)
        }
    }

    /**
     * Typography scale aligned with handoff spec:
     * Minimum 14sp on TV, 12sp on phone, line height 1.4x for Arabic / 1.3x for English.
     */
    fun txt(
        s: String,
        sizeSp: Float,
        color: Int = t.text,
        weight: Int = 0,
        mono: Boolean = false,
    ): TextView = TextView(ctx).apply {
        text = s
        setTextColor(color)
        val safeSp = if (isTv) sizeSp.coerceAtLeast(13.5f) else sizeSp.coerceAtLeast(12f)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, safeSp)
        typeface = appTypeface(weight, mono)
        includeFontPadding = false
        setLineSpacing(0f, if (isArabic) 1.35f else 1.25f)
    }

    fun icon(res: Int, color: Int = t.textSecondary, sizeDp: Float = 24f): ImageView = ImageView(ctx).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color)
        layoutParams = LinearLayout.LayoutParams(dpi(sizeDp), dpi(sizeDp))
    }

    fun pill(text: String, textColor: Int, bgColor: Int, strokeColor: Int? = null): TextView =
        txt(text, 13.5f, textColor, weight = 1).apply {
            setPadding(dpi(12f), dpi(5f), dpi(12f), dpi(5f))
            background = shape(bgColor, 999f, strokeColor, 1f)
        }
}
