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
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs

class FloatingTranslatorService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val STT_API_KEY = "SUA_CHAVE_API_AQUI"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val ACTION_REFRESH_MASCOT = "com.lortradutor.app.ACTION_REFRESH_MASCOT"

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val TAG = "LORTradutorService"
        private const val CHANNEL_ID = "lor_tradutor_channel"
        private const val NOTIFICATION_ID = 1001

        private const val SAMPLE_RATE = 16000
        private const val CHUNK_DURATION_MS = 3500
        private const val VAD_THRESHOLD = 40.0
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
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var captureJob: Job? = null
    private var isTranslating = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = PrefsManager(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        if (!::bubbleView.isInitialized) {
            setupFloatingBubble()
        }

        if (mediaProjection == null) {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopTranslationLoop()
                }
            }, null)
        }

        return START_NOT_STICKY
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val targetLocale = prefs.resolvedTtsLocale()
            tts?.language = targetLocale
            applyBestNaturalVoice(targetLocale)
            tts?.setSpeechRate(prefs.speechRate)
            tts?.setPitch(prefs.mascot.defaultPitch())
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post { startTalkingAnimation() }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post { stopTalkingAnimation() }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { stopTalkingAnimation() }
                }
            })
            ttsReady = true
        }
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
            showOverlayQuickSettings()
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

        MascotType.entries.forEach { item ->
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

        val btnGetKey = TextView(this).apply {
            text = "🔑 Obter Chave Grátis (Google Gemini)"
            textSize = 12f
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
        }
        root.addView(btnGetKey)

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
                        runCatching {
                            val translated = TranslationEngine.translateText(input, prefs.resolvedTargetLang())
                            withContext(Dispatchers.Main) {
                                deliverTranslation(input, translated)
                            }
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

    private fun showOverlayQuickSettings() {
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
            text = "⚙️ " + getString(R.string.menu_open_settings)
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(title)

        val providerText = TextView(this).apply {
            text = "Provedor atual: ${prefs.provider.label} (toque para alternar)"
            textSize = 12f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, (8 * density).toInt(), 0, (6 * density).toInt())
            setOnClickListener {
                val list = listOf(SttProvider.GROQ, SttProvider.GEMINI, SttProvider.OPENAI)
                val next = list[(list.indexOf(prefs.provider) + 1) % list.size]
                prefs.provider = next
                prefs.endpoint = next.defaultEndpoint
                prefs.model = next.defaultModel
                text = "Provedor atual: ${next.label} (toque para alternar)"
            }
        }
        root.addView(providerText)

        val etKey = EditText(this).apply {
            hint = getString(R.string.settings_api_key_hint)
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            setTextColor(Color.WHITE)
            setText(prefs.apiKey)
            textSize = 13f
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    livingMascot.setLookingDown(true)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(etKey, LinearLayout.LayoutParams((280 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))

        val btnGetKey = TextView(this).apply {
            text = "🔑 Obter Chave Grátis (Google Gemini)"
            textSize = 12f
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
        }
        root.addView(btnGetKey)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        val btnSave = Button(this).apply {
            text = getString(R.string.btn_save)
            setOnClickListener {
                prefs.autoConfigureFromApiKey(etKey.text?.toString().orEmpty())
                livingMascot.setLookingDown(false)
                hideOverlayPanel()
                Toast.makeText(
                    this@FloatingTranslatorService,
                    "Salvo! (${prefs.provider.label})",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val btnClose = Button(this).apply {
            text = "✖"
            setOnClickListener {
                livingMascot.setLookingDown(false)
                hideOverlayPanel()
            }
        }
        btnRow.addView(btnSave)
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
        windowManager.addView(root, params)
        overlayPanelView = root
    }

    private fun hideOverlayPanel() {
        overlayPanelView?.let { runCatching { windowManager.removeView(it) } }
        overlayPanelView = null
    }

    private fun captureAndTranslateScreen() {
        val projection = mediaProjection
        if (projection == null) {
            showOrUpdateSubtitle(prefs.mascot.label, "Captura de tela não autorizada.")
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
                    TranslationEngine.translateText(clipped, prefs.resolvedTargetLang())
                }
                deliverTranslation(clipped, translated)
            } catch (e: Exception) {
                showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_error_prefix, e.message ?: "OCR"))
            }
        }
    }

    private fun captureSingleScreenBitmap(projection: MediaProjection): Bitmap? {
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        var virtualDisplay: VirtualDisplay? = null
        return try {
            virtualDisplay = projection.createVirtualDisplay(
                "lor_screen_capture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface,
                null,
                null
            )
            Thread.sleep(160)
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
            runCatching { virtualDisplay?.release() }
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
        if (ttsReady) {
            tts?.language = prefs.resolvedTtsLocale()
            tts?.setSpeechRate(prefs.speechRate)
            tts?.speak(greeting, TextToSpeech.QUEUE_FLUSH, null, "mascot_greeting_${System.nanoTime()}")
        }
    }

    private fun showOrUpdateSubtitle(original: String, translated: String) {
        if (prefs.outputMode == OutputMode.AUDIO_ONLY) return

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

    @SuppressLint("MissingPermission")
    private fun startTranslationLoop() {
        isTranslating = true
        val activeColor = Color.parseColor("#1B8E4E")
        bubbleView.background = createRingDrawable(activeColor)
        statusBadge.text = "ON"
        statusBadge.background = createPillDrawable(activeColor)

        if (prefs.liveMicMode) {
            showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_mic_mode_hint))
            startGoogleDeviceSpeechLoop()
            return
        }

        // Modo padrão: Áudio Interno do Celular / Apps (NÃO usa microfone!)
        val hasCloudKey = !prefs.shouldUseDeviceGoogleSpeech(STT_API_KEY)
        if (!hasCloudKey) {
            showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_internal_needs_key))
            stopTranslationLoopKeepSubtitle()
            return
        }

        val projection = mediaProjection
        if (projection == null) {
            showOrUpdateSubtitle(prefs.mascot.label, "MediaProjection indisponível.")
            stopTranslationLoopKeepSubtitle()
            return
        }

        showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_internal_mode_hint))

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuffer * 2, SAMPLE_RATE * 2)

        val recorder = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        audioRecord = recorder
        recorder.startRecording()

        val targetBytesPerChunk = (SAMPLE_RATE * 2 * CHUNK_DURATION_MS) / 1000

        captureJob = serviceScope.launch(Dispatchers.IO) {
            val readBuf = ByteArray(4096)
            val chunkBuffer = ByteArray(targetBytesPerChunk)
            var filled = 0

            while (isActive && isTranslating) {
                val read = recorder.read(readBuf, 0, readBuf.size)
                if (read > 0) {
                    val toCopy = minOf(read, targetBytesPerChunk - filled)
                    System.arraycopy(readBuf, 0, chunkBuffer, filled, toCopy)
                    filled += toCopy

                    if (filled >= targetBytesPerChunk) {
                        val pcmCopy = chunkBuffer.copyOf()
                        filled = 0

                        if (computeAverageAbsEnergy(pcmCopy) > VAD_THRESHOLD) {
                            launch {
                                processAudioChunk(pcmCopy)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startGoogleDeviceSpeechLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showOrUpdateSubtitle(getString(R.string.app_name), getString(R.string.msg_missing_api_key))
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
                            val translated = TranslationEngine.translateText(spoken, prefs.resolvedTargetLang())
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

    private suspend fun processAudioChunk(pcmBytes: ByteArray) {
        try {
            val wavBytes = TranslationEngine.pcmToWav(pcmBytes, SAMPLE_RATE, 1, 16)
            val (transcribed, translated) = TranslationEngine.processWav(
                wavBytes = wavBytes,
                prefs = prefs,
                fallbackApiKey = STT_API_KEY
            )
            if (transcribed.isBlank() && translated.isBlank()) return

            withContext(Dispatchers.Main) {
                deliverTranslation(transcribed, translated)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing audio chunk", e)
            withContext(Dispatchers.Main) {
                showOrUpdateSubtitle(
                    "${prefs.provider.label}",
                    getString(R.string.msg_error_prefix, e.message ?: "API")
                )
            }
        }
    }

    private fun applyBestNaturalVoice(locale: Locale) {
        val engine = tts ?: return
        val voices = runCatching { engine.voices }.getOrNull() ?: return
        val savedName = prefs.ttsVoiceName
        if (savedName.isNotEmpty()) {
            voices.firstOrNull { it.name == savedName }?.let {
                engine.voice = it
                return
            }
        }
        val best = voices
            .filter { it.locale.language.equals(locale.language, ignoreCase = true) }
            .sortedWith(
                compareByDescending<android.speech.tts.Voice> { it.quality }
                    .thenByDescending { !it.isNetworkConnectionRequired }
            )
            .firstOrNull()
        if (best != null) {
            engine.voice = best
        }
    }

    private fun deliverTranslation(original: String, translated: String) {
        if (prefs.outputMode != OutputMode.AUDIO_ONLY) {
            showOrUpdateSubtitle(original, translated)
        }
        if (prefs.outputMode != OutputMode.TEXT_ONLY && ttsReady) {
            val locale = prefs.resolvedTtsLocale()
            tts?.language = locale
            applyBestNaturalVoice(locale)
            tts?.setSpeechRate(prefs.speechRate)
            tts?.setPitch(prefs.mascot.defaultPitch())
            tts?.speak(translated, TextToSpeech.QUEUE_ADD, null, System.nanoTime().toString())
        }
    }

    private fun computeAverageAbsEnergy(pcmBytes: ByteArray): Double {
        val shortBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = shortBuf.remaining()
        if (count == 0) return 0.0
        var sum = 0L
        for (i in 0 until count) {
            sum += abs(shortBuf.get(i).toInt())
        }
        return sum.toDouble() / count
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
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        if (::bubbleView.isInitialized) {
            runCatching { windowManager.removeView(bubbleView) }
        }
        hideSubtitle()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
