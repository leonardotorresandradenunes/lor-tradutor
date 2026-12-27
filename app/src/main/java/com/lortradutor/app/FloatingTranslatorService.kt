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
import android.os.IBinder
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
import kotlin.math.abs

class FloatingTranslatorService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val STT_API_KEY = "SUA_CHAVE_API_AQUI"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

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
    private lateinit var statusBadge: TextView
    private var idleAnimator: AnimatorSet? = null
    private var talkAnimator: AnimatorSet? = null
    private var subtitleView: View? = null
    private var tvSubOriginal: TextView? = null
    private var tvSubTranslated: TextView? = null

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var captureJob: Job? = null
    private var isTranslating = false

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        setupFloatingBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null && mediaProjection == null) {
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
            val locale = prefs.resolvedTtsLocale()
            tts?.language = locale
            tts?.setSpeechRate(prefs.speechRate)
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    serviceScope.launch(Dispatchers.Main) { startTalkingAnimation() }
                }

                override fun onDone(utteranceId: String?) {
                    serviceScope.launch(Dispatchers.Main) { stopTalkingAnimation() }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    serviceScope.launch(Dispatchers.Main) { stopTalkingAnimation() }
                }
            })
            ttsReady = true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingBubble() {
        val density = resources.displayMetrics.density
        val sizePx = (72 * density).toInt()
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

        val params = WindowManager.LayoutParams(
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
        var downTime = 0L
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    downTime = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) {
                        moved = true
                    }
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(bubbleView, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val heldMs = System.currentTimeMillis() - downTime
                        if (heldMs >= longPressTimeout) {
                            interactWithMascot()
                        } else {
                            toggleTranslation()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(bubbleView, params)
        startIdleAnimation()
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
        if (talkAnimator?.isRunning == true) return
        val bounce = ObjectAnimator.ofFloat(bubbleView, View.TRANSLATION_Y, 0f, -10f, 0f).apply {
            duration = 360
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val tilt = ObjectAnimator.ofFloat(avatarImage, View.ROTATION, -5f, 5f).apply {
            duration = 320
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        talkAnimator = AnimatorSet().apply {
            playTogether(bounce, tilt)
            start()
        }
    }

    private fun stopTalkingAnimation() {
        talkAnimator?.cancel()
        talkAnimator = null
        if (::bubbleView.isInitialized) bubbleView.translationY = 0f
        if (::avatarImage.isInitialized) avatarImage.rotation = 0f
    }

    private fun interactWithMascot() {
        val mascot = prefs.mascot
        val greeting = mascot.greeting()
        showOrUpdateSubtitle(mascot.label, greeting)
        if (ttsReady) {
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
        subtitleView?.let {
            runCatching { windowManager.removeView(it) }
        }
        subtitleView = null
        tvSubOriginal = null
        tvSubTranslated = null
    }

    private fun toggleTranslation() {
        if (isTranslating) {
            stopTranslationLoop()
        } else {
            startTranslationLoop()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startTranslationLoop() {
        val projection = mediaProjection
        if (projection == null) {
            Log.w(TAG, "MediaProjection not initialized")
            return
        }

        if (!prefs.hasValidCredential(STT_API_KEY)) {
            showOrUpdateSubtitle(
                getString(R.string.app_name),
                getString(R.string.msg_missing_api_key)
            )
            return
        }

        isTranslating = true
        val activeColor = Color.parseColor("#1B8E4E")
        bubbleView.background = createRingDrawable(activeColor)
        statusBadge.text = "ON"
        statusBadge.background = createPillDrawable(activeColor)

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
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
                if (prefs.outputMode != OutputMode.AUDIO_ONLY) {
                    showOrUpdateSubtitle(transcribed, translated)
                }
                if (prefs.outputMode != OutputMode.TEXT_ONLY && ttsReady) {
                    tts?.setSpeechRate(prefs.speechRate)
                    tts?.speak(translated, TextToSpeech.QUEUE_ADD, null, System.nanoTime().toString())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing audio chunk", e)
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
        idleAnimator?.cancel()
        stopTalkingAnimation()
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
