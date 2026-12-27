package com.lortradutor.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.random.Random

/**
 * Custom View that brings the chosen mascot avatar to life with:
 * - Natural eye blinking
 * - Idle head/gaze movement (and looking down when typing)
 * - Periodic gentle smiles
 * - Realistic Bezier lip-sync animation while speaking
 */
class LivingMascotView(context: Context) : View(context) {

    private data class FaceCalibration(
        val leftEyeX: Float,
        val rightEyeX: Float,
        val eyeY: Float,
        val eyeRadius: Float,
        val mouthX: Float,
        val mouthY: Float,
        val mouthWidth: Float,
        val skinColor: Int,
        val lipColor: Int,
        val supportsFaceOverlay: Boolean
    )

    private var mascotType: MascotType = MascotType.JENIFFER_PETER_PAN
    private var bitmap: Bitmap? = null
    private val clipPath = Path()
    private val mouthPath = Path()
    private val upperLipPath = Path()
    private val lowerLipPath = Path()
    private val rectF = RectF()

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val skinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val lashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#2A1B18")
    }
    private val mouthInteriorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#4E1620")
    }
    private val tonguePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E57382")
    }
    private val teethPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FFF8F2")
    }
    private val lipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#40FF7B8A")
    }

    private var blinkProgress = 0f
    private var speakProgress = 0f
    private var smileBoost = 0f
    private var gazeX = 0f
    private var gazeY = 0f
    private var isSpeaking = false
    private var isLookingDown = false

    private val scleraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FFFDFB")
    }
    private val irisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#4B2E1E")
    }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#1A0F0A")
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private var speakAnimator: ValueAnimator? = null
    private val handler = Handler(Looper.getMainLooper())

    private val blinkRunnable = object : Runnable {
        override fun run() {
            triggerBlink()
            handler.postDelayed(this, Random.nextLong(2400L, 4800L))
        }
    }

    private val gazeRunnable = object : Runnable {
        override fun run() {
            if (!isLookingDown) {
                val targetX = Random.nextFloat() * 1.8f - 0.9f
                val targetY = Random.nextFloat() * 1.2f - 0.6f
                lookAt(targetX, targetY)

                if (Random.nextFloat() < 0.35f) {
                    triggerSmile()
                }
            }
            handler.postDelayed(this, Random.nextLong(1600L, 3200L))
        }
    }

    fun lookAt(normX: Float, normY: Float) {
        val targetX = normX.coerceIn(-1f, 1f)
        val targetY = normY.coerceIn(-1f, 1f)
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            val startX = gazeX
            val startY = gazeY
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                gazeX = startX + (targetX - startX) * f
                gazeY = startY + (targetY - startY) * f
                invalidate()
            }
            start()
        }
        animate()
            .rotationY(targetX * 10f)
            .rotationX(-targetY * 8f)
            .setDuration(260L)
            .start()
    }

    init {
        cameraDistance = 6000f * resources.displayMetrics.density
    }

    fun setMascot(type: MascotType) {
        mascotType = type
        bitmap?.recycle()
        bitmap = BitmapFactory.decodeResource(resources, type.drawableRes)
        invalidate()
    }

    fun setSpeaking(speaking: Boolean) {
        if (isSpeaking == speaking) return
        isSpeaking = speaking
        if (speaking) {
            speakAnimator?.cancel()
            speakAnimator = ValueAnimator.ofFloat(0.15f, 1f, 0.35f, 0.9f, 0.1f).apply {
                duration = 460L
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    speakProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            speakAnimator?.cancel()
            speakAnimator = null
            speakProgress = 0f
            invalidate()
        }
    }

    fun setLookingDown(lookingDown: Boolean) {
        isLookingDown = lookingDown
        if (lookingDown) {
            lookAt(0f, 0.95f)
            animate()
                .translationY(3f * resources.displayMetrics.density)
                .setDuration(250L)
                .start()
        } else {
            lookAt(0f, 0f)
            animate()
                .translationY(0f)
                .setDuration(300L)
                .start()
        }
    }

    private fun triggerBlink() {
        ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 170L
            addUpdateListener {
                blinkProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun triggerSmile() {
        ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 1600L
            addUpdateListener {
                smileBoost = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.postDelayed(blinkRunnable, 1200L)
        handler.postDelayed(gazeRunnable, 1800L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        speakAnimator?.cancel()
        bitmap?.recycle()
        bitmap = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        clipPath.reset()
        clipPath.addOval(0f, 0f, w, h, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)

        bitmap?.let { bmp ->
            rectF.set(0f, 0f, w, h)
            canvas.drawBitmap(bmp, null, rectF, bitmapPaint)
        }

        val cal = calibrationFor(mascotType)
        if (cal.supportsFaceOverlay) {
            drawMovingEyes(canvas, w, h, cal)
            drawBlink(canvas, w, h, cal)
            drawSmileBlush(canvas, w, h, cal)
            if (isSpeaking && speakProgress > 0.02f) {
                drawRealisticLips(canvas, w, h, cal)
            }
        }

        canvas.restore()
    }

    private fun drawMovingEyes(canvas: Canvas, w: Float, h: Float, cal: FaceCalibration) {
        if (kotlin.math.abs(gazeX) < 0.08f && kotlin.math.abs(gazeY) < 0.08f) return
        val r = cal.eyeRadius * w
        val maxShift = r * 0.34f
        val dx = gazeX * maxShift
        val dy = gazeY * maxShift * 0.7f

        for (ex in listOf(cal.leftEyeX * w, cal.rightEyeX * w)) {
            val ey = cal.eyeY * h
            // Clean sclera inside eye socket
            canvas.drawCircle(ex, ey, r * 0.76f, scleraPaint)
            // Moving iris + pupil + sparkle
            val ix = ex + dx
            val iy = ey + dy
            canvas.drawCircle(ix, iy, r * 0.48f, irisPaint)
            canvas.drawCircle(ix, iy, r * 0.27f, pupilPaint)
            canvas.drawCircle(ix - r * 0.14f, iy - r * 0.14f, r * 0.11f, highlightPaint)
        }
    }

    private fun drawBlink(canvas: Canvas, w: Float, h: Float, cal: FaceCalibration) {
        if (blinkProgress <= 0.02f) return
        val r = cal.eyeRadius * w
        skinPaint.color = cal.skinColor
        lashPaint.strokeWidth = (1.8f * resources.displayMetrics.density).coerceAtLeast(2f)

        val lidHeight = r * 2.1f * blinkProgress
        for (ex in listOf(cal.leftEyeX * w, cal.rightEyeX * w)) {
            val ey = cal.eyeY * h
            rectF.set(ex - r * 1.15f, ey - r * 1.15f, ex + r * 1.15f, ey - r * 1.15f + lidHeight)
            canvas.drawRoundRect(rectF, r * 0.4f, r * 0.4f, skinPaint)
            if (blinkProgress > 0.65f) {
                val lashY = ey - r * 1.05f + lidHeight
                canvas.drawArc(
                    ex - r, lashY - r * 0.35f,
                    ex + r, lashY + r * 0.35f,
                    15f, 150f, false, lashPaint
                )
            }
        }
    }

    private fun drawSmileBlush(canvas: Canvas, w: Float, h: Float, cal: FaceCalibration) {
        if (smileBoost <= 0.05f && !isSpeaking) return
        val alpha = ((smileBoost * 75f) + (if (isSpeaking) 25f else 0f)).toInt().coerceIn(0, 90)
        blushPaint.alpha = alpha
        val cheekY = (cal.eyeY + 0.095f) * h
        val cheekR = 0.045f * w
        canvas.drawOval(
            cal.leftEyeX * w - cheekR * 1.3f, cheekY - cheekR * 0.6f,
            cal.leftEyeX * w + cheekR * 0.7f, cheekY + cheekR * 0.6f,
            blushPaint
        )
        canvas.drawOval(
            cal.rightEyeX * w - cheekR * 0.7f, cheekY - cheekR * 0.6f,
            cal.rightEyeX * w + cheekR * 1.3f, cheekY + cheekR * 0.6f,
            blushPaint
        )
    }

    private fun drawRealisticLips(canvas: Canvas, w: Float, h: Float, cal: FaceCalibration) {
        val mx = cal.mouthX * w
        val my = cal.mouthY * h
        val halfW = (cal.mouthWidth * w) * 0.5f
        val openH = (0.036f * h) * speakProgress

        // Subtle skin blend over static mouth line while lips animate
        skinPaint.color = cal.skinColor
        canvas.drawOval(mx - halfW * 1.15f, my - openH * 0.8f - 4f, mx + halfW * 1.15f, my + openH * 1.1f + 4f, skinPaint)

        // Mouth interior
        mouthPath.reset()
        mouthPath.moveTo(mx - halfW, my)
        mouthPath.quadTo(mx, my - openH * 0.45f, mx + halfW, my)
        mouthPath.quadTo(mx, my + openH * 1.35f, mx - halfW, my)
        mouthPath.close()
        canvas.drawPath(mouthPath, mouthInteriorPaint)

        // Upper teeth & tongue clipped inside mouth cavity
        if (speakProgress > 0.25f) {
            canvas.save()
            canvas.clipPath(mouthPath)
            // Upper teeth arc
            canvas.drawRect(
                mx - halfW * 0.78f,
                my - openH * 0.55f,
                mx + halfW * 0.78f,
                my + openH * 0.18f,
                teethPaint
            )
            // Tongue at bottom
            if (speakProgress > 0.35f) {
                canvas.drawOval(
                    mx - halfW * 0.62f,
                    my + openH * 0.28f,
                    mx + halfW * 0.62f,
                    my + openH * 1.45f,
                    tonguePaint
                )
            }
            canvas.restore()
        }

        // Upper & lower lips with natural Cupid's bow
        lipPaint.color = cal.lipColor
        lipPaint.strokeWidth = (1.6f * resources.displayMetrics.density).coerceAtLeast(2f)

        upperLipPath.reset()
        upperLipPath.moveTo(mx - halfW, my)
        upperLipPath.cubicTo(
            mx - halfW * 0.45f, my - openH * 0.45f - 1.5f,
            mx - halfW * 0.15f, my - openH * 0.20f,
            mx, my - openH * 0.32f
        )
        upperLipPath.cubicTo(
            mx + halfW * 0.15f, my - openH * 0.20f,
            mx + halfW * 0.45f, my - openH * 0.45f - 1.5f,
            mx + halfW, my
        )
        canvas.drawPath(upperLipPath, lipPaint)

        lowerLipPath.reset()
        lowerLipPath.moveTo(mx - halfW * 0.92f, my + 0.5f)
        lowerLipPath.quadTo(mx, my + openH * 1.2f + 1f, mx + halfW * 0.92f, my + 0.5f)
        canvas.drawPath(lowerLipPath, lipPaint)
    }

    private fun calibrationFor(type: MascotType): FaceCalibration = when (type) {
        MascotType.JENIFFER -> FaceCalibration(
            leftEyeX = 0.38f, rightEyeX = 0.58f, eyeY = 0.51f, eyeRadius = 0.08f,
            mouthX = 0.48f, mouthY = 0.64f, mouthWidth = 0.105f,
            skinColor = Color.parseColor("#F8CFB5"),
            lipColor = Color.parseColor("#C7636B"),
            supportsFaceOverlay = true
        )
        MascotType.JENIFFER_PETER_PAN -> FaceCalibration(
            leftEyeX = 0.45f, rightEyeX = 0.62f, eyeY = 0.45f, eyeRadius = 0.072f,
            mouthX = 0.54f, mouthY = 0.57f, mouthWidth = 0.095f,
            skinColor = Color.parseColor("#F8CFB5"),
            lipColor = Color.parseColor("#C7636B"),
            supportsFaceOverlay = true
        )
        MascotType.PETER_PAN -> FaceCalibration(
            leftEyeX = 0.40f, rightEyeX = 0.60f, eyeY = 0.47f, eyeRadius = 0.068f,
            mouthX = 0.50f, mouthY = 0.62f, mouthWidth = 0.095f,
            skinColor = Color.parseColor("#D4A16D"),
            lipColor = Color.parseColor("#B55460"),
            supportsFaceOverlay = true
        )
        else -> FaceCalibration(
            leftEyeX = 0.38f, rightEyeX = 0.62f, eyeY = 0.48f, eyeRadius = 0.065f,
            mouthX = 0.50f, mouthY = 0.62f, mouthWidth = 0.09f,
            skinColor = Color.parseColor("#2A3B52"),
            lipColor = Color.parseColor("#38BDF8"),
            supportsFaceOverlay = false
        )
    }
}
