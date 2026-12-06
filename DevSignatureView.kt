package com.tarjuman.tv

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Creative animated showcase for the transparent QAYVEX developer logo (R.drawable.dev_logo).
 *
 * Features:
 *  - Adapts seamlessly to ALL 3 themes (Cinematic dark, Aurora Glass light, Control Room neon):
 *    uses a deep obsidian-emerald glass jewel plaque on Aurora Glass so brushed silver & Arabic
 *    lettering always maintain luxury contrast, and a refined translucent dark plaque on dark themes.
 *  - Smooth 60 fps multi-layer motion:
 *      1) Breathing & gently drifting emerald/theme ambient aura behind the emblem
 *      2) Subtle floating levitation (+/- 3 dp) & micro-breathing scale
 *      3) Diagonal traveling specular light beam masked strictly to the logo pixels (SRC_ATOP)
 *      4) Sweeping luminous rim accent across the badge perimeter
 *  - Respects Android's reduced-motion setting automatically.
 */
class DevSignatureView(ctx: Context, private val th: ThemePalette) : View(ctx) {

    private val dm = ctx.resources.displayMetrics
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm)

    private val logoBitmap: Bitmap? = try {
        BitmapFactory.decodeResource(ctx.resources, R.drawable.dev_logo)
    } catch (_: Throwable) { null }

    // Emerald brand accent from the QAYVEX ribbon harmonizing with every theme
    private val emerald = 0xFF00D68F.toInt()
    private val emeraldDeep = 0xFF006B48.toInt()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, dm)
        letterSpacing = 0.22f
    }

    private val cardRect = RectF()
    private val logoRect = RectF()
    private val shimmerMatrix = Matrix()
    private val borderMatrix = Matrix()

    private var phase = 0f          // 0..1 continuous cycle (4.4 s)
    private var boost = 0f          // interactive focus/click glow boost (0..1)
    private var animator: ValueAnimator? = null
    private var reducedMotion = false

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        reducedMotion = try {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        } catch (_: Throwable) { false }
    }

    /** Triggers a smooth celebratory specular sweep & glow when focused or clicked. */
    fun pulse(focused: Boolean) {
        boost = if (focused) 1f else 0f
        if (focused && !reducedMotion) {
            // Jump right into the start of a fresh light sweep so feedback feels instant
            phase = 0.06f
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (reducedMotion) return
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = dp(4f)
        cardRect.set(pad, pad, w - pad, h - pad)
        val radius = dp(when (th.id) {
            1 -> 24f   // Aurora Glass smooth jewel capsule
            2 -> 10f   // Control Room sharp broadcast badge
            else -> 18f // Cinematic rounded obsidian plaque
        })

        // 1) Adaptive Luxury Backdrop Plaque (ensures crisp silver/Arabic visibility on ALL 3 themes)
        val bgColors = when (th.id) {
            1 -> intArrayOf(0xEB0E1524.toInt(), 0xF20A101B.toInt(), 0xEB0C1A1C.toInt()) // Deep jewel obsidian on Aurora light
            2 -> intArrayOf(0xF011181E.toInt(), 0xF50C1216.toInt(), 0xF00D1B1C.toInt()) // Broadcast dark carbon
            else -> intArrayOf(0xE814141A.toInt(), 0xF20D0E12.toInt(), 0xE80C1715.toInt()) // Cinematic obsidian-emerald
        }
        bgPaint.shader = LinearGradient(
            cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
            bgColors, null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, radius, radius, bgPaint)

        // 2) Traveling Ambient Radial Aura (drifts gently behind the QAYVEX emblem)
        val angle = (phase * 2.0 * PI).toFloat()
        val cx = w * (0.50f + 0.22f * cos(angle))
        val cy = h * (0.48f + 0.08f * sin(angle * 2f))
        val auraRadius = w * (0.46f + 0.06f * sin(angle))
        val auraAlpha = ((0.22f + 0.10f * sin(angle) + 0.14f * boost) * 255).toInt().coerceIn(25, 130)
        val accentTint = if (th.id == 2) th.secondary else emerald
        auraPaint.shader = RadialGradient(
            cx, cy, auraRadius.coerceAtLeast(1f),
            intArrayOf(
                (accentTint and 0x00FFFFFF) or (auraAlpha shl 24),
                (emeraldDeep and 0x00FFFFFF) or ((auraAlpha / 2) shl 24),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.save()
        val clipPath = android.graphics.Path().apply { addRoundRect(cardRect, radius, radius, android.graphics.Path.Direction.CW) }
        canvas.clipPath(clipPath)
        canvas.drawRect(cardRect, auraPaint)

        // Subtle top micro-eyebrow label ("DEVELOPED BY")
        val labelY = cardRect.top + dp(15f)
        labelPaint.color = if (th.id == 2) 0xB3B6FF3B.toInt() else 0xB39CE8C8.toInt()
        canvas.drawText(if (Prefs.isRtl(context)) "تطوير وإبداع" else "DEVELOPED BY", w / 2f, labelY, labelPaint)

        // 3) High-Res Transparent QAYVEX Logo with Gentle Levitation + Masked Traveling Light Sweep!
        val bmp = logoBitmap
        if (bmp != null && !bmp.isRecycled) {
            val topArea = cardRect.top + dp(21f)
            val availW = cardRect.width() - dp(28f)
            val availH = cardRect.bottom - topArea - dp(12f)
            val aspect = bmp.width.toFloat() / bmp.height.toFloat()
            var drawW = availW
            var drawH = drawW / aspect
            if (drawH > availH) {
                drawH = availH
                drawW = drawH * aspect
            }

            // Smooth levitation (+/- 2.6 dp) & gentle micro-breathing scale
            val floatY = if (reducedMotion) 0f else dp(2.6f) * sin(angle)
            val breathScale = if (reducedMotion) 1f else (1f + 0.018f * sin(angle) + 0.025f * boost)

            val centerX = w / 2f
            val centerY = topArea + availH / 2f + floatY
            val halfW = (drawW * breathScale) / 2f
            val halfH = (drawH * breathScale) / 2f
            logoRect.set(centerX - halfW, centerY - halfH, centerX + halfW, centerY + halfH)

            // Isolated layer so the traveling light sweep illuminates ONLY the logo pixels (SRC_ATOP)!
            val layer = canvas.saveLayer(logoRect.left - dp(4f), logoRect.top - dp(4f), logoRect.right + dp(4f), logoRect.bottom + dp(4f), null)
            canvas.drawBitmap(bmp, null, logoRect, logoPaint)

            // Traveling diagonal specular light sweep (active during 0.05..0.55 of each cycle, calm pause after)
            val sweepProgress = ((phase - 0.04f) / 0.52f)
            if (!reducedMotion && sweepProgress in 0f..1f) {
                val span = logoRect.width() * 1.9f
                val beamX = logoRect.left - logoRect.width() * 0.45f + span * sweepProgress
                val beamW = logoRect.width() * 0.34f
                val shineShader = LinearGradient(
                    0f, 0f, beamW, beamW * 0.42f,
                    intArrayOf(
                        Color.TRANSPARENT,
                        0x4400F5A0,
                        0xD6FFFFFF.toInt(),
                        0x5500F5A0,
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.28f, 0.50f, 0.72f, 1f),
                    Shader.TileMode.CLAMP
                )
                shimmerMatrix.reset()
                shimmerMatrix.setTranslate(beamX, logoRect.top)
                shineShader.setLocalMatrix(shimmerMatrix)
                shimmerPaint.shader = shineShader
                canvas.drawRect(logoRect, shimmerPaint)
            }
            canvas.restoreToCount(layer)
        }
        canvas.restore()

        // 4) Traveling Specular Rim Border (gives a live illuminated edge around the badge!)
        val rimW = dp(if (boost > 0.5f) 2.5f else 1.4f)
        borderPaint.strokeWidth = rimW
        val rimShift = w * (-0.5f + 2.0f * phase)
        val rimHighlight = when {
            boost > 0.5f -> th.focusRing
            th.id == 1 -> 0xFFFFFFFF.toInt()
            th.id == 2 -> th.secondary
            else -> emerald
        }
        val rimBase = when (th.id) {
            1 -> 0x80FFFFFF.toInt()
            2 -> 0x552A343C
            else -> 0x5500D68F
        }
        val rimShader = LinearGradient(
            0f, 0f, w * 0.85f, h * 0.6f,
            intArrayOf(rimBase, rimHighlight, Color.WHITE, rimHighlight, rimBase),
            floatArrayOf(0f, 0.38f, 0.50f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        borderMatrix.reset()
        borderMatrix.setTranslate(rimShift, 0f)
        rimShader.setLocalMatrix(borderMatrix)
        borderPaint.shader = rimShader
        canvas.drawRoundRect(cardRect, radius, radius, borderPaint)
    }
}
