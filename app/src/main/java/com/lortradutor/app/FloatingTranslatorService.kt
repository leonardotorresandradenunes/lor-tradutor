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
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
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
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        private const val VAD_THRESHOLD = 150.0
    }

    private lateinit var prefs: PrefsManager
    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: FrameLayout
    private lateinit var avatarImage: ImageView
    private lateinit var voiceWaveContainer: LinearLayout
    private lateinit var waveBars: List<View>
    private lateinit var statusBadge: TextView
    private lateinit var bubbleParams: WindowManager.LayoutParams

    private var idleAnimator: AnimatorSet? = null
    private var talkAnimator: AnimatorSet? = null
    private var subtitleView: View? = null
    private var tvSubOriginal: TextView? = null
    private var tvSubTranslated: TextView? = null
    private var menuView: View? = null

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
            if (::avatarImage.isInitialized) {
                avatarImage.setImageResource(prefs.mascot.drawableRes)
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
            tts?.language = prefs.resolvedTtsLocale()
            tts?.setSpeechRate(prefs.speechRate)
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
        val sizePx = (74 * density).toInt()
        val padPx = (4 * density).toInt()

        bubbleView = FrameLayout(this).apply {
            background = createRingDrawable(Color.parseColor("#1E6FD9"))
            setPadding(padPx, padPx, padPx, padPx)
            elevation = 12f
        }

        avatarImage = ImageView(this).apply {
            setImageResource(prefs.mascot.drawableRes)
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
        }

        bubbleView.addView(
            avatarImage,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Ondas de voz animadas discretas quando o bichinho está falando
        voiceWaveContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding((6 * density).toInt(), (3 * density).toInt(), (6 * density).toInt(), (3 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12 * density
                setColor(Color.parseColor("#CC111827"))
            }
        }
        waveBars = List(4) { idx ->
            View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 4 * density
                    setColor(Color.parseColor("#38BDF8"))
                }
                val barLp = LinearLayout.LayoutParams(
                    (3 * density).toInt(),
                    (if (idx % 2 == 0) 10 else 14) * density.toInt()
                ).apply {
                    marginStart = if (idx == 0) 0 else (3 * density).toInt()
                }
                voiceWaveContainer.addView(this, barLp)
            }
        }
        val waveLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = (2 * density).toInt()
        }
        bubbleView.addView(voiceWaveContainer, waveLp)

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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
        hideBubbleMenu()
        val density = resources.displayMetrics.density
        val pad = (12 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18 * density
                setColor(Color.parseColor("#EE1A1D24"))
                setStroke((1 * density).toInt(), Color.parseColor("#44FFFFFF"))
            }
            elevation = 16f
        }

        fun addMenuItem(label: String, isDanger: Boolean = false, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(if (isDanger) Color.parseColor("#FF6B6B") else Color.WHITE)
                setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
                setOnClickListener {
                    hideBubbleMenu()
                    onClick()
                }
            }
            container.addView(tv)
        }

        addMenuItem("🗣️ " + getString(R.string.menu_mascot_talk)) {
            interactWithMascot()
        }
        addMenuItem("🐾 " + getString(R.string.menu_change_mascot)) {
            openMainActivityWithAction(MainActivity.ACTION_OPEN_MASCOT_PICKER)
        }
        addMenuItem("⚙️ " + getString(R.string.menu_open_settings)) {
            openMainActivityWithAction(MainActivity.ACTION_OPEN_SETTINGS)
        }
        addMenuItem("❌ " + getString(R.string.menu_close_bubble), isDanger = true) {
            stopSelf()
        }

        val menuParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (bubbleParams.x + (80 * density).toInt()).coerceAtLeast(20)
            y = bubbleParams.y.coerceAtLeast(60)
        }

        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                hideBubbleMenu()
                true
            } else {
                false
            }
        }

        windowManager.addView(container, menuParams)
        menuView = container
    }

    private fun hideBubbleMenu() {
        menuView?.let { runCatching { windowManager.removeView(it) } }
        menuView = null
    }

    private fun openMainActivityWithAction(actionName: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_ACTION, actionName)
        }
        startActivity(intent)
    }

    private fun startIdleAnimation() {
        idleAnimator?.cancel()
        val scaleX = ObjectAnimator.ofFloat(avatarImage, View.SCALE_X, 1f, 1.06f).apply {
            duration = 1400
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val scaleY = ObjectAnimator.ofFloat(avatarImage, View.SCALE_Y, 1f, 1.06f).apply {
            duration = 1400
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
        voiceWaveContainer.visibility = View.VISIBLE
        if (talkAnimator?.isRunning == true) return

        val bounce = ObjectAnimator.ofFloat(bubbleView, View.TRANSLATION_Y, 0f, -10f, 0f).apply {
            duration = 340
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val tilt = ObjectAnimator.ofFloat(avatarImage, View.ROTATION, -4f, 4f).apply {
            duration = 300
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        val anims = mutableListOf<android.animation.Animator>(bounce, tilt)
        waveBars.forEachIndexed { index, bar ->
            anims.add(
                ObjectAnimator.ofFloat(bar, View.SCALE_Y, 0.4f, 1.35f).apply {
                    duration = 220L + (index * 55L)
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                }
            )
        }
        talkAnimator = AnimatorSet().apply {
            playTogether(anims)
            start()
        }
    }

    private fun stopTalkingAnimation() {
        talkAnimator?.cancel()
        talkAnimator = null
        voiceWaveContainer.visibility = View.GONE
        waveBars.forEach { it.scaleY = 1f }
        if (::bubbleView.isInitialized) bubbleView.translationY = 0f
        if (::avatarImage.isInitialized) avatarImage.rotation = 0f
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
            view.setOnClickListener { hideSubtitle() }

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
        hideBubbleMenu()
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

        if (prefs.shouldUseDeviceGoogleSpeech(STT_API_KEY)) {
            showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_mic_mode_hint))
            startGoogleDeviceSpeechLoop()
            return
        }

        val projection = mediaProjection
        if (projection == null) {
            Log.w(TAG, "MediaProjection not initialized")
            showOrUpdateSubtitle(prefs.mascot.label, getString(R.string.msg_mic_mode_hint))
            startGoogleDeviceSpeechLoop()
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
        }
    }

    private fun deliverTranslation(original: String, translated: String) {
        if (prefs.outputMode != OutputMode.AUDIO_ONLY) {
            showOrUpdateSubtitle(original, translated)
        }
        if (prefs.outputMode != OutputMode.TEXT_ONLY && ttsReady) {
            tts?.language = prefs.resolvedTtsLocale()
            tts?.setSpeechRate(prefs.speechRate)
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

    private fun stopTranslationLoop() {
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
        hideSubtitle()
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
        hideBubbleMenu()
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
