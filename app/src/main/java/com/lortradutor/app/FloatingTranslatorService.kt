package com.lortradutor.app

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FloatingTranslatorService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val ACTION_REFRESH_MASCOT = "com.lortradutor.app.ACTION_REFRESH_MASCOT"

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val TAG = "LORTradutorService"
        private const val CHANNEL_ID = "lor_tradutor_channel"
        private const val NOTIFICATION_ID = 1001

        private const val MIC_MIN_LEVEL = 150.0
        private const val INTERNAL_MIN_LEVEL = 40.0
        private const val MUTE_WARNING_MS = 5000L
        private const val STALL_MS = 700L
    }

    private lateinit var prefs: PrefsManager
    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: FrameLayout
    private lateinit var livingMascot: LivingMascotView
    private lateinit var statusBadge: TextView
    private lateinit var bubbleParams: WindowManager.LayoutParams

    private var idleAnimator: AnimatorSet? = null
    private var talkAnimator: AnimatorSet? = null
    private var subtitleView: View? = null
    private var tvSubOriginal: TextView? = null
    private var tvSubTranslated: TextView? = null
    private var overlayPanelView: View? = null

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var synthesizer: VoiceSynthesizer
    private lateinit var voice: VoiceQueue
    private var screenDisplay: VirtualDisplay? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var captureJob: Job? = null
    private var isTranslating = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = PrefsManager(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        synthesizer = VoiceSynthesizer(this, prefs)
        voice = VoiceQueue(
            serviceScope,
            synthesizer::synthesize,
            prefs,
            onSpeaking = { if (it) startTalkingAnimation() else stopTalkingAnimation() },
            onFailed = { Toast.makeText(this, R.string.msg_voice_failed, Toast.LENGTH_LONG).show() }
        )
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_MASCOT) {
            if (::livingMascot.isInitialized) {
                livingMascot.setMascot(prefs.mascot)
            }
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()

        if (!::bubbleView.isInitialized) {
            setupFloatingBubble()
        }

        if (mediaProjection == null) {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // O Android encerra a captura ao bloquear a tela ou ao tocar em "Parar".
                    mediaProjection = null
                    releaseScreenDisplay()
                    if (isTranslating && !prefs.liveMicMode) {
                        stopTranslationLoopKeepSubtitle()
                        showStatus(getString(R.string.msg_capture_ended))
                    }
                }
            }, mainHandler)
        }

        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val projection = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Sem o tipo "microphone" o Android entrega silêncio no modo microfone.
            try {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    projection or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "Microphone foreground type refused", e)
            }
        }
        startForeground(NOTIFICATION_ID, buildNotification(), projection)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingBubble() {
        val density = resources.displayMetrics.density
        val sizePx = (78 * density).toInt()
        val padPx = (4 * density).toInt()

        bubbleView = FrameLayout(this).apply {
            background = createRingDrawable(Color.parseColor("#1E6FD9"))
            setPadding(padPx, padPx, padPx, padPx)
            elevation = 12f
        }

        livingMascot = LivingMascotView(this).apply {
            setMascot(prefs.mascot)
        }

        bubbleView.addView(
            livingMascot,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        statusBadge = TextView(this).apply {
            text = "OFF"
            textSize = 9f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding((6 * density).toInt(), (1 * density).toInt(), (6 * density).toInt(), (1 * density).toInt())
            background = createPillDrawable(Color.parseColor("#1E6FD9"))
        }

        bubbleView.addView(
            statusBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        bubbleParams = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 260
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false
        var longPressed = false
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressed = true
                showBubbleMenu()
            }
        }

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_OUTSIDE -> {
                    val dm = resources.displayMetrics
                    val bx = bubbleParams.x + bubbleView.width / 2f
                    val by = bubbleParams.y + bubbleView.height / 2f
                    val rx = event.rawX
                    val ry = event.rawY
                    if (rx > 0f || ry > 0f) {
                        val nx = ((rx - bx) / (dm.widthPixels * 0.45f)).coerceIn(-1f, 1f)
                        val ny = ((ry - by) / (dm.heightPixels * 0.45f)).coerceIn(-1f, 1f)
                        livingMascot.lookAt(nx, ny)
                    } else {
                        livingMascot.lookAt(
                            (Math.random().toFloat() * 1.6f - 0.8f),
                            (Math.random().toFloat() * 1.2f - 0.6f)
                        )
                    }
                    false
                }
                MotionEvent.ACTION_DOWN -> {
                    initialX = bubbleParams.x
                    initialY = bubbleParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    bubbleParams.x = initialX + dx
                    bubbleParams.y = initialY + dy
                    windowManager.updateViewLayout(bubbleView, bubbleParams)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed && event.action == MotionEvent.ACTION_UP) {
                        toggleTranslation()
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(bubbleView, bubbleParams)
        startIdleAnimation()
    }

    private fun showBubbleMenu() {
        hideOverlayPanel()
        val density = resources.displayMetrics.density
        val pad = (12 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = createOverlayCardDrawable()
            elevation = 16f
        }

        fun addMenuItem(label: String, isDanger: Boolean = false, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(if (isDanger) Color.parseColor("#FF6B6B") else Color.WHITE)
                setPadding((10 * density).toInt(), (9 * density).toInt(), (10 * density).toInt(), (9 * density).toInt())
                setOnClickListener {
                    hideOverlayPanel()
                    onClick()
                }
            }
            container.addView(tv)
        }

        addMenuItem("📸 " + getString(R.string.menu_capture_screen)) {
            captureAndTranslateScreen()
        }
        addMenuItem("📋 " + getString(R.string.menu_paste_text)) {
            showOverlayTextInput()
        }
        val audioModeLabel = if (prefs.liveMicMode) {
            "🎙️ " + getString(R.string.menu_toggle_audio_mic)
        } else {
            "🔊 " + getString(R.string.menu_toggle_audio_internal)
        }
        addMenuItem(audioModeLabel) {
            prefs.liveMicMode = !prefs.liveMicMode
            if (isTranslating) {
                stopTranslationLoop()
                startTranslationLoop()
            } else {
                val modeMsg = if (prefs.liveMicMode) {
                    getString(R.string.msg_mic_mode_hint)
                } else {
                    getString(R.string.msg_internal_mode_hint)
                }
                showOrUpdateSubtitle(prefs.mascot.label, modeMsg)
            }
        }
        addMenuItem("🗣️ " + getString(R.string.menu_mascot_talk)) {
            interactWithMascot()
        }
        addMenuItem("🐾 " + getString(R.string.menu_change_mascot)) {
            showOverlayAvatarPicker()
        }
        addMenuItem("⚙️ " + getString(R.string.menu_open_settings)) {
            openSettings()
        }
        addMenuItem("❌ " + getString(R.string.menu_close_bubble), isDanger = true) {
            stopSelf()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (bubbleParams.x + (82 * density).toInt()).coerceAtLeast(20)
            y = bubbleParams.y.coerceAtLeast(60)
        }

        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                hideOverlayPanel()
                true
            } else {
                false
            }
        }

        windowManager.addView(container, params)
        overlayPanelView = container
    }

    private fun showOverlayAvatarPicker() {
        hideOverlayPanel()
        val density = resources.displayMetrics.density
        val pad = (14 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = createOverlayCardDrawable()
            elevation = 16f
        }

        val header = TextView(this).apply {
            text = getString(R.string.title_choose_mascot)
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        root.addView(header)

        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        MascotType.availableEntries().forEach { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                setOnClickListener {
                    prefs.mascot = item
                    livingMascot.setMascot(item)
                    hideOverlayPanel()
                }
            }
            val img = ImageView(this).apply {
                setImageResource(item.drawableRes)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            row.addView(img, LinearLayout.LayoutParams((40 * density).toInt(), (40 * density).toInt()))

            val tv = TextView(this).apply {
                text = if (item == prefs.mascot) "  ${item.label} ✓" else "  ${item.label}"
                textSize = 14f
                setTextColor(Color.WHITE)
            }
            row.addView(tv)
            list.addView(row)
        }

        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams((250 * density).toInt(), (280 * density).toInt()))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        root.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                hideOverlayPanel()
                true
            } else {
                false
            }
        }
        windowManager.addView(root, params)
        overlayPanelView = root
    }

    private fun showOverlayTextInput() {
        hideOverlayPanel()
        val density = resources.displayMetrics.density
        val pad = (14 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = createOverlayCardDrawable()
            elevation = 16f
        }

        val title = TextView(this).apply {
            text = "📋 " + getString(R.string.menu_paste_text)
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(title)

        val editText = EditText(this).apply {
            hint = getString(R.string.hint_text_input)
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            setTextColor(Color.WHITE)
            textSize = 14f
            minLines = 2
            maxLines = 4
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    // Faz o bichinho olhar para baixo enquanto você digita!
                    livingMascot.setLookingDown(!s.isNullOrEmpty())
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(editText, LinearLayout.LayoutParams((280 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (8 * density).toInt(), 0, 0)
        }

        val btnPaste = Button(this).apply {
            text = "Colar"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                if (clipText.isNotEmpty()) {
                    editText.setText(clipText)
                    editText.setSelection(clipText.length)
                }
            }
        }
        val btnTranslate = Button(this).apply {
            text = "Traduzir"
            setOnClickListener {
                val input = editText.text?.toString()?.trim().orEmpty()
                livingMascot.setLookingDown(false)
                hideOverlayPanel()
                if (input.isNotEmpty()) {
                    serviceScope.launch(Dispatchers.IO) {
                        try {
                            val translated = TranslationEngine.translate(input, prefs.resolvedTargetLang())
                            withContext(Dispatchers.Main) {
                                deliverTranslation(input, translated.text)
                            }
                        } catch (e: ApiException) {
                            withContext(Dispatchers.Main) { showStatus(e.userMessage(this@FloatingTranslatorService)) }
                        }
                    }
                }
            }
        }
        val btnClose = Button(this).apply {
            text = "✖"
            setOnClickListener {
                livingMascot.setLookingDown(false)
                hideOverlayPanel()
            }
        }
        btnRow.addView(btnPaste)
        btnRow.addView(btnTranslate)
        btnRow.addView(btnClose)
        root.addView(btnRow)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        livingMascot.setLookingDown(true)
        windowManager.addView(root, params)
        overlayPanelView = root
    }

    private fun openSettings() {
        hideOverlayPanel()
        startActivity(
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun hideOverlayPanel() {
        overlayPanelView?.let { runCatching { windowManager.removeView(it) } }
        overlayPanelView = null
    }

    private fun captureAndTranslateScreen() {
        val projection = mediaProjection
        if (projection == null) {
            showStatus(getString(R.string.msg_capture_ended))
            return
        }

        serviceScope.launch {
            bubbleView.visibility = View.INVISIBLE
            subtitleView?.visibility = View.INVISIBLE
            delay(140)

            val bitmap = withContext(Dispatchers.IO) {
                captureSingleScreenBitmap(projection)
            }

            bubbleView.visibility = View.VISIBLE
            subtitleView?.visibility = View.VISIBLE

            if (bitmap == null) {
                showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_screen_no_text))
                return@launch
            }

            try {
                val extracted = ScreenTextTranslator.extractText(bitmap)
                bitmap.recycle()
                if (extracted.isBlank()) {
                    showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_screen_no_text))
                    return@launch
                }
                val clipped = extracted.take(1500)
                val translated = withContext(Dispatchers.IO) {
                    TranslationEngine.translate(clipped, prefs.resolvedTargetLang()).text
                }
                deliverTranslation(clipped, translated)
            } catch (e: Exception) {
                showStatus(e.userMessage(this@FloatingTranslatorService))
            }
        }
    }

    private fun captureSingleScreenBitmap(projection: MediaProjection): Bitmap? {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        return try {
            // Android 14+ só permite criar um display por autorização, então reaproveitamos.
            val display = screenDisplay
            if (display == null) {
                screenDisplay = projection.createVirtualDisplay(
                    "lor_screen_capture",
                    width,
                    height,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface,
                    null,
                    null
                )
            } else {
                display.resize(width, height, density)
                display.surface = imageReader.surface
            }
            Thread.sleep(300)
            val image = imageReader.acquireLatestImage() ?: return null
            image.use { img ->
                val plane = img.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val rawBitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)
                Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Screen capture failed", e)
            null
        } finally {
            runCatching { screenDisplay?.surface = null }
            runCatching { imageReader.close() }
        }
    }

    private fun startIdleAnimation() {
        idleAnimator?.cancel()
        val scaleX = ObjectAnimator.ofFloat(livingMascot, View.SCALE_X, 1f, 1.04f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val scaleY = ObjectAnimator.ofFloat(livingMascot, View.SCALE_Y, 1f, 1.04f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        idleAnimator = AnimatorSet().apply {
            playTogether(scaleX, scaleY)
            start()
        }
    }

    private fun startTalkingAnimation() {
        livingMascot.setSpeaking(true)
        if (talkAnimator?.isRunning == true) return

        val bounce = ObjectAnimator.ofFloat(bubbleView, View.TRANSLATION_Y, 0f, -6f, 0f).apply {
            duration = 420
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        talkAnimator = AnimatorSet().apply {
            playTogether(bounce)
            start()
        }
    }

    private fun stopTalkingAnimation() {
        livingMascot.setSpeaking(false)
        talkAnimator?.cancel()
        talkAnimator = null
        if (::bubbleView.isInitialized) bubbleView.translationY = 0f
    }

    private fun interactWithMascot() {
        val mascot = prefs.mascot
        val greeting = mascot.greeting()
        showOrUpdateSubtitle(mascot.label, greeting)
        voice.say(greeting)
    }

    private fun showOrUpdateSubtitle(original: String, translated: String) {
        if (subtitleView == null) {
            val view = LayoutInflater.from(this).inflate(R.layout.floating_subtitle, null)
            tvSubOriginal = view.findViewById(R.id.tvSubOriginal)
            tvSubTranslated = view.findViewById(R.id.tvSubTranslated)
            view.findViewById<View>(R.id.btnSubClose).setOnClickListener { hideSubtitle() }
            view.findViewById<View>(R.id.btnSubCopy).setOnClickListener {
                val text = tvSubTranslated?.text?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("LOR Tradutor", text))
                    Toast.makeText(this, R.string.msg_copied, Toast.LENGTH_SHORT).show()
                }
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = 140
            }
            windowManager.addView(view, params)
            subtitleView = view
        }

        tvSubOriginal?.text = original
        tvSubTranslated?.text = translated
        subtitleView?.findViewById<View>(R.id.btnSubUseMic)?.visibility = View.GONE
    }

    /** Aviso do próprio app. Aparece até no modo "somente voz", senão a pessoa fica sem saber. */
    private fun showStatus(message: String, offerMic: Boolean = false) {
        showOrUpdateSubtitle(prefs.mascot.label, message)
        if (offerMic) subtitleView?.findViewById<View>(R.id.btnSubUseMic)?.apply {
            visibility = View.VISIBLE
            setOnClickListener {
                prefs.liveMicMode = true
                stopTranslationLoop()
                startTranslationLoop()
            }
        }
    }

    private fun releaseScreenDisplay() {
        runCatching { screenDisplay?.release() }
        screenDisplay = null
    }

    private fun hideSubtitle() {
        subtitleView?.let { runCatching { windowManager.removeView(it) } }
        subtitleView = null
        tvSubOriginal = null
        tvSubTranslated = null
    }

    private fun toggleTranslation() {
        hideOverlayPanel()
        if (isTranslating) {
            stopTranslationLoop()
        } else {
            startTranslationLoop()
        }
    }

    private fun startTranslationLoop() {
        isTranslating = true
        val activeColor = Color.parseColor("#1B8E4E")
        bubbleView.background = createRingDrawable(activeColor)
        statusBadge.text = "ON"
        statusBadge.background = createPillDrawable(activeColor)

        val useMic = prefs.liveMicMode
        if (!prefs.hasApiKey) {
            if (useMic) {
                showStatus(getString(R.string.msg_mic_mode_hint))
                startGoogleDeviceSpeechLoop()
            } else {
                stopTranslationLoopKeepSubtitle()
                showStatus(getString(R.string.msg_internal_needs_key))
            }
            return
        }

        val recorder = try {
            if (useMic) createMicRecorder() else createInternalRecorder()
        } catch (e: Exception) {
            Log.e(TAG, "Could not open audio source", e)
            null
        }
        recorder?.runCatching { startRecording() }
        if (recorder?.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            recorder?.release()
            stopTranslationLoopKeepSubtitle()
            showStatus(getString(if (useMic) R.string.msg_mic_failed else R.string.msg_capture_ended))
            return
        }

        audioRecord = recorder
        showStatus(getString(if (useMic) R.string.msg_mic_mode_hint else R.string.msg_internal_mode_hint))
        captureJob = serviceScope.launch(Dispatchers.IO) { captureLoop(recorder, useMic) }
    }

    @SuppressLint("MissingPermission")
    private fun createInternalRecorder(): AudioRecord? {
        val projection = mediaProjection ?: return null
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            // Não escuta a nossa própria voz, para não traduzir a tradução.
            .excludeUid(Process.myUid())
            .build()
        return AudioRecord.Builder()
            .setAudioFormat(captureFormat())
            .setBufferSizeInBytes(captureBufferSize())
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun createMicRecorder(): AudioRecord = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        .setAudioFormat(captureFormat())
        .setBufferSizeInBytes(captureBufferSize())
        .build()

    private fun captureFormat(): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(PcmAudio.SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()

    private fun captureBufferSize(): Int = maxOf(
        PcmAudio.SAMPLE_RATE * 2,
        2 * AudioRecord.getMinBufferSize(
            PcmAudio.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
    )

    private suspend fun captureLoop(recorder: AudioRecord, useMic: Boolean) = coroutineScope {
        val audioManager = getSystemService(AudioManager::class.java)
        val segmenter = SpeechSegmenter(if (useMic) MIC_MIN_LEVEL else INTERNAL_MIN_LEVEL)
        // Uma frase por vez, em ordem. Se a internet atrasar, descarta as mais antigas.
        val phrases = Channel<ByteArray>(6, BufferOverflow.DROP_OLDEST)
        launch {
            for (phrase in phrases) translatePhrase(phrase)
        }

        val buffer = ByteArray(100 * PcmAudio.BYTES_PER_MS)
        var mutedSince = 0L
        var warned = false
        var wasHearing = false
        var lastDataAt = SystemClock.elapsedRealtime()

        suspend fun showHearing() {
            if (segmenter.hearingSpeech == wasHearing) return
            wasHearing = segmenter.hearingSpeech
            val label = if (wasHearing) "🎧" else "ON"
            withContext(Dispatchers.Main) { if (isTranslating) statusBadge.text = label }
        }

        while (isActive) {
            val read = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            if (read == 0) {
                // Alguns aparelhos param de mandar som quando o áudio acaba, em vez de mandar
                // silêncio. Sem isto, a última frase só sairia quando outro áudio tocasse.
                if (SystemClock.elapsedRealtime() - lastDataAt > STALL_MS) {
                    segmenter.flush()?.let { phrases.trySend(it) }
                    showHearing()
                }
                delay(20)
                continue
            }
            lastDataAt = SystemClock.elapsedRealtime()
            if (read < 0) {
                withContext(Dispatchers.Main) {
                    if (isActive) {
                        stopTranslationLoopKeepSubtitle()
                        showStatus(getString(R.string.msg_capture_ended))
                    }
                }
                break
            }
            if (useMic && voice.isSpeaking) {
                // Guarda o que a pessoa disse antes de a nossa voz começar.
                segmenter.flush()?.let { phrases.trySend(it) }
                showHearing()
                continue
            }

            // Silêncio digital com algo tocando = o app de origem não deixa capturar o som.
            val muted = PcmAudio.peak(buffer, read) == 0
            if (!useMic && muted && !voice.isSpeaking && audioManager.isMusicActive) {
                val now = SystemClock.elapsedRealtime()
                if (mutedSince == 0L) mutedSince = now
                if (!warned && now - mutedSince > MUTE_WARNING_MS) {
                    warned = true
                    withContext(Dispatchers.Main) {
                        showStatus(getString(R.string.msg_app_blocks_audio), offerMic = true)
                    }
                }
            } else {
                mutedSince = 0L
                if (!muted) warned = false
            }

            segmenter.feed(buffer, read).forEach { phrases.trySend(it) }
            showHearing()
        }
    }

    private fun startGoogleDeviceSpeechLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showOrUpdateSubtitle(getString(R.string.app_name), getString(R.string.msg_need_key))
            stopTranslationLoop()
            return
        }

        speechRecognizer?.destroy()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer

        val recogIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onError(error: Int) {
                if (isTranslating) {
                    mainHandler.postDelayed({
                        if (isTranslating) runCatching { recognizer.startListening(recogIntent) }
                    }, 500)
                }
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    serviceScope.launch(Dispatchers.IO) {
                        runCatching {
                            val translated = TranslationEngine.translate(spoken, prefs.resolvedTargetLang()).text
                            if (translated.isNotBlank()) {
                                withContext(Dispatchers.Main) {
                                    deliverTranslation(spoken, translated)
                                }
                            }
                        }
                    }
                }
                if (isTranslating) {
                    mainHandler.postDelayed({
                        if (isTranslating) runCatching { recognizer.startListening(recogIntent) }
                    }, 300)
                }
            }
        })

        recognizer.startListening(recogIntent)
    }

    private suspend fun translatePhrase(pcm: ByteArray) {
        try {
            val target = prefs.resolvedTargetLang()
            val transcript = TranslationEngine.transcribe(pcm, prefs)
            if (transcript.text.isBlank()) {
                withContext(Dispatchers.Main) { showStatus(getString(R.string.msg_not_understood)) }
                return
            }
            val translation = TranslationEngine.translate(transcript.text, target)
            withContext(Dispatchers.Main) {
                val same = translation.isUnchangedFrom(transcript.text, target)
                deliverTranslation(
                    if (same) getString(R.string.msg_same_language) else transcript.text,
                    translation.text,
                    speak = !same
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error translating phrase", e)
            withContext(Dispatchers.Main) {
                showStatus(e.userMessage(this@FloatingTranslatorService))
            }
        }
    }

    private fun deliverTranslation(
        original: String,
        translated: String,
        speak: Boolean = true
    ) {
        if (prefs.outputMode == OutputMode.AUDIO_ONLY) {
            hideSubtitle()
        } else {
            showOrUpdateSubtitle(original, translated)
        }
        if (speak && prefs.outputMode != OutputMode.TEXT_ONLY) voice.say(translated)
    }

    private fun stopTranslationLoopKeepSubtitle() {
        isTranslating = false
        captureJob?.cancel()
        captureJob = null
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        if (::bubbleView.isInitialized) {
            val idleColor = Color.parseColor("#1E6FD9")
            bubbleView.background = createRingDrawable(idleColor)
            if (::statusBadge.isInitialized) {
                statusBadge.text = "OFF"
                statusBadge.background = createPillDrawable(idleColor)
            }
        }
    }

    private fun stopTranslationLoop() {
        stopTranslationLoopKeepSubtitle()
        voice.stop()
        hideSubtitle()
    }

    private fun createOverlayCardDrawable(): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18 * density
            setColor(Color.parseColor("#F0141820"))
            setStroke((1 * density).toInt(), Color.parseColor("#44FFFFFF"))
        }
    }

    private fun createRingDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setStroke((4 * resources.displayMetrics.density).toInt(), color)
        }
    }

    private fun createPillDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f
            setColor(color)
            setStroke(2, Color.WHITE)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        idleAnimator?.cancel()
        stopTalkingAnimation()
        hideOverlayPanel()
        stopTranslationLoop()
        serviceScope.cancel()
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        releaseScreenDisplay()
        synthesizer.release()
        if (::bubbleView.isInitialized) {
            runCatching { windowManager.removeView(bubbleView) }
        }
        hideSubtitle()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
