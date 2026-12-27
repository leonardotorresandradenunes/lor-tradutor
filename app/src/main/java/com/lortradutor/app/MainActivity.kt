package com.lortradutor.app

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.lortradutor.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_OPEN_ACTION = "extra_open_action"
        const val ACTION_OPEN_MASCOT_PICKER = "mascot_picker"
        const val ACTION_OPEN_SETTINGS = "settings"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val audioGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (audioGranted) {
            checkOverlayAndStartProjection()
        } else {
            Toast.makeText(this, R.string.msg_audio_perm_needed, Toast.LENGTH_LONG).show()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, FloatingTranslatorService::class.java).apply {
                putExtra(FloatingTranslatorService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FloatingTranslatorService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            finish()
        }
    }

    private var pendingGoogleStatusView: TextView? = null

    private val googleAccountPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val accountName = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty()
            if (accountName.isNotEmpty()) {
                fetchGoogleOAuthToken(accountName)
            }
        }
    }

    private val googleConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && prefs.googleAccountEmail.isNotEmpty()) {
            fetchGoogleOAuthToken(prefs.googleAccountEmail)
        }
    }

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            translateMediaFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)
        tts = TextToSpeech(this, this)
        binding.ivMascotPreview.setImageResource(prefs.mascot.drawableRes)

        binding.btnStartBubble.setOnClickListener {
            requestPermissionsAndStart()
        }

        binding.btnStopService.setOnClickListener {
            stopService(Intent(this, FloatingTranslatorService::class.java))
            Toast.makeText(this, R.string.msg_service_stopped, Toast.LENGTH_SHORT).show()
        }

        binding.btnPickFile.setOnClickListener {
            pickMediaLauncher.launch(arrayOf("audio/*", "video/*"))
        }

        binding.btnTranslateText.setOnClickListener {
            val input = binding.etTextInput.text?.toString().orEmpty().trim()
            if (input.isNotEmpty()) {
                translatePlainText(input)
            }
        }

        binding.btnSettings.setOnClickListener {
            showSettingsDialog()
        }

        binding.layoutMascotPicker.setOnClickListener {
            showMascotPickerDialog()
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates(silent = false)
        }

        handleIncomingShareIntent(intent)
        handleOpenAction(intent)
        checkForUpdates(silent = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        binding.ivMascotPreview.setImageResource(prefs.mascot.drawableRes)
        handleIncomingShareIntent(intent)
        handleOpenAction(intent)
    }

    private fun handleOpenAction(intent: Intent?) {
        when (intent?.getStringExtra(EXTRA_OPEN_ACTION)) {
            ACTION_OPEN_MASCOT_PICKER -> showMascotPickerDialog()
            ACTION_OPEN_SETTINGS -> showSettingsDialog()
        }
        intent?.removeExtra(EXTRA_OPEN_ACTION)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val locale = prefs.resolvedTtsLocale()
            tts?.language = locale
            val best = runCatching { tts?.voices }.getOrNull()
                ?.filter { it.locale.language.equals(locale.language, ignoreCase = true) }
                ?.maxByOrNull { it.quality }
            if (best != null) tts?.voice = best
            tts?.setSpeechRate(prefs.speechRate)
            tts?.setPitch(prefs.mascot.defaultPitch())
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            ttsReady = true
        }
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val type = intent.type ?: return

        if (type.startsWith("text/")) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (sharedText.isNotEmpty()) {
                binding.etTextInput.setText(sharedText)
                translatePlainText(sharedText)
            }
        } else if (type.startsWith("audio/") || type.startsWith("video/")) {
            val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (streamUri != null) {
                translateMediaFile(streamUri)
            }
        }
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            checkOverlayAndStartProjection()
        }
    }

    private fun checkOverlayAndStartProjection() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.msg_overlay_needed, Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun translatePlainText(text: String) {
        lifecycleScope.launch {
            try {
                val translated = withContext(Dispatchers.IO) {
                    TranslationEngine.translateText(text, prefs.resolvedTargetLang())
                }
                showResult(text, translated)
                speakIfEnabled(translated)
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.msg_error_prefix, e.message ?: "unknown"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun fetchGoogleOAuthToken(email: String) {
        prefs.googleAccountEmail = email
        pendingGoogleStatusView?.text = getString(R.string.settings_google_signed_in, email)

        val account = Account(email, "com.google")
        lifecycleScope.launch {
            try {
                val token = withContext(Dispatchers.IO) {
                    GoogleAuthUtil.getToken(
                        this@MainActivity,
                        account,
                        "oauth2:https://www.googleapis.com/auth/generative-language.retriever"
                    )
                }
                if (token.isNotEmpty()) {
                    prefs.googleOAuthToken = token
                    prefs.provider = SttProvider.GEMINI
                } else if (prefs.apiKey.isBlank()) {
                    prefs.provider = SttProvider.GOOGLE_DEVICE
                }
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.msg_google_sign_in_ok, email),
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: UserRecoverableAuthException) {
                e.intent?.let { googleConsentLauncher.launch(it) }
            } catch (_: Exception) {
                if (prefs.apiKey.isBlank()) {
                    prefs.provider = SttProvider.GOOGLE_DEVICE
                }
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.msg_google_sign_in_ok, email),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun startGoogleSignIn() {
        val intent = AccountManager.newChooseAccountIntent(
            null,
            null,
            arrayOf("com.google"),
            null,
            null,
            null,
            null
        )
        googleAccountPickerLauncher.launch(intent)
    }

    private fun signOutGoogle(statusView: TextView) {
        val oldToken = prefs.googleOAuthToken
        prefs.googleAccountEmail = ""
        prefs.googleOAuthToken = ""
        statusView.text = getString(R.string.settings_google_not_signed_in)
        if (oldToken.isNotEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { GoogleAuthUtil.clearToken(this@MainActivity, oldToken) }
            }
        }
    }

    private fun translateMediaFile(uri: Uri) {
        if (prefs.shouldUseDeviceGoogleSpeech(FloatingTranslatorService.STT_API_KEY)) {
            Toast.makeText(this, R.string.msg_file_needs_ai_key, Toast.LENGTH_LONG).show()
            showSettingsDialog()
            return
        }

        binding.progressFile.visibility = View.VISIBLE
        binding.btnPickFile.isEnabled = false

        lifecycleScope.launch {
            try {
                val (original, translated) = withContext(Dispatchers.IO) {
                    val pcm = MediaFileAudioExtractor.extractPcm16kMono(this@MainActivity, uri)
                    val wav = TranslationEngine.pcmToWav(pcm)
                    TranslationEngine.processWav(
                        wavBytes = wav,
                        prefs = prefs,
                        fallbackApiKey = FloatingTranslatorService.STT_API_KEY
                    )
                }

                showResult(original, translated)
                speakIfEnabled(translated)
            } catch (e: IllegalArgumentException) {
                val msg = if (e.message == "NO_AUDIO_TRACK") {
                    getString(R.string.msg_no_audio_track)
                } else {
                    getString(R.string.msg_error_prefix, e.message ?: "unknown")
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.msg_error_prefix, e.message ?: "unknown"),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.progressFile.visibility = View.GONE
                binding.btnPickFile.isEnabled = true
            }
        }
    }

    private fun showResult(original: String, translated: String) {
        binding.cardResult.visibility = View.VISIBLE
        binding.tvOriginal.text = original
        binding.tvTranslated.text = translated
    }

    private fun speakIfEnabled(text: String) {
        if (text.isBlank()) return
        if (prefs.outputMode == OutputMode.TEXT_ONLY) return
        if (!ttsReady) return

        tts?.language = prefs.resolvedTtsLocale()
        tts?.setSpeechRate(prefs.speechRate)
        tts?.setPitch(prefs.mascot.defaultPitch())
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, System.nanoTime().toString())
    }

    private fun showMascotPickerDialog() {
        val mascots = MascotType.entries
        val adapter = object : ArrayAdapter<MascotType>(
            this,
            R.layout.item_mascot_choice,
            mascots
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: LayoutInflater.from(context)
                    .inflate(R.layout.item_mascot_choice, parent, false)
                val item = mascots[position]
                view.findViewById<ImageView>(R.id.ivItemMascot).setImageResource(item.drawableRes)
                val nameTv = view.findViewById<TextView>(R.id.tvItemMascotName)
                nameTv.text = if (item == prefs.mascot) "${item.label} ✓" else item.label
                return view
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.title_choose_mascot)
            .setAdapter(adapter) { _, which ->
                val chosen = mascots[which]
                prefs.mascot = chosen
                binding.ivMascotPreview.setImageResource(chosen.drawableRes)
                if (FloatingTranslatorService.isRunning) {
                    startService(
                        Intent(this, FloatingTranslatorService::class.java).apply {
                            action = FloatingTranslatorService.ACTION_REFRESH_MASCOT
                        }
                    )
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showSettingsDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val spinnerMascot = dialogView.findViewById<Spinner>(R.id.spinnerMascot)
        val tvGoogleStatus = dialogView.findViewById<TextView>(R.id.tvGoogleAccountStatus)
        val btnGoogleSignIn = dialogView.findViewById<MaterialButton>(R.id.btnGoogleSignIn)
        val btnGoogleSignOut = dialogView.findViewById<MaterialButton>(R.id.btnGoogleSignOut)
        val spinnerProvider = dialogView.findViewById<Spinner>(R.id.spinnerProvider)

        pendingGoogleStatusView = tvGoogleStatus
        val savedEmail = prefs.googleAccountEmail
        tvGoogleStatus.text = if (savedEmail.isNotEmpty()) {
            getString(R.string.settings_google_signed_in, savedEmail)
        } else {
            getString(R.string.settings_google_not_signed_in)
        }
        btnGoogleSignIn.setOnClickListener { startGoogleSignIn() }
        btnGoogleSignOut.setOnClickListener { signOutGoogle(tvGoogleStatus) }
        val etApiKey = dialogView.findViewById<TextInputEditText>(R.id.etApiKey)
        val etEndpoint = dialogView.findViewById<TextInputEditText>(R.id.etEndpoint)
        val etModel = dialogView.findViewById<TextInputEditText>(R.id.etModel)
        val etTargetLang = dialogView.findViewById<TextInputEditText>(R.id.etTargetLang)
        val rgOutputMode = dialogView.findViewById<RadioGroup>(R.id.rgOutputMode)
        val tvSpeechRateLabel = dialogView.findViewById<TextView>(R.id.tvSpeechRateLabel)
        val sliderSpeechRate = dialogView.findViewById<Slider>(R.id.sliderSpeechRate)

        val mascots = MascotType.entries
        spinnerMascot.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            mascots.map { it.label }
        )
        spinnerMascot.setSelection(mascots.indexOf(prefs.mascot).coerceAtLeast(0))

        val providers = SttProvider.entries
        spinnerProvider.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            providers.map { it.label }
        )
        spinnerProvider.setSelection(providers.indexOf(prefs.provider).coerceAtLeast(0))

        etApiKey.setText(prefs.apiKey)
        etEndpoint.setText(prefs.endpoint)
        etModel.setText(prefs.model)
        etTargetLang.setText(prefs.targetLang)

        var firstSelection = true
        spinnerProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (firstSelection) {
                    firstSelection = false
                    return
                }
                val selected = providers[pos]
                if (selected != SttProvider.CUSTOM) {
                    etEndpoint.setText(selected.defaultEndpoint)
                    etModel.setText(selected.defaultModel)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        when (prefs.outputMode) {
            OutputMode.BOTH -> rgOutputMode.check(R.id.rbBoth)
            OutputMode.AUDIO_ONLY -> rgOutputMode.check(R.id.rbAudioOnly)
            OutputMode.TEXT_ONLY -> rgOutputMode.check(R.id.rbTextOnly)
        }

        sliderSpeechRate.value = prefs.speechRate.coerceIn(0.75f, 1.75f)
        tvSpeechRateLabel.text = getString(R.string.settings_speech_rate, sliderSpeechRate.value)
        sliderSpeechRate.addOnChangeListener { _, value, _ ->
            tvSpeechRateLabel.text = getString(R.string.settings_speech_rate, value)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_title)
            .setView(dialogView)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val chosenMascot = mascots[spinnerMascot.selectedItemPosition]
                prefs.mascot = chosenMascot
                binding.ivMascotPreview.setImageResource(chosenMascot.drawableRes)
                if (FloatingTranslatorService.isRunning) {
                    startService(
                        Intent(this, FloatingTranslatorService::class.java).apply {
                            action = FloatingTranslatorService.ACTION_REFRESH_MASCOT
                        }
                    )
                }
                prefs.provider = providers[spinnerProvider.selectedItemPosition]
                prefs.endpoint = etEndpoint.text?.toString().orEmpty()
                prefs.model = etModel.text?.toString().orEmpty()
                prefs.autoConfigureFromApiKey(etApiKey.text?.toString().orEmpty())
                prefs.targetLang = etTargetLang.text?.toString().orEmpty()
                prefs.outputMode = when (rgOutputMode.checkedRadioButtonId) {
                    R.id.rbAudioOnly -> OutputMode.AUDIO_ONLY
                    R.id.rbTextOnly -> OutputMode.TEXT_ONLY
                    else -> OutputMode.BOTH
                }
                prefs.speechRate = sliderSpeechRate.value
                tts?.language = prefs.resolvedTtsLocale()
                tts?.setSpeechRate(prefs.speechRate)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun checkForUpdates(silent: Boolean) {
        lifecycleScope.launch {
            val update = withContext(Dispatchers.IO) {
                runCatching { AppUpdater.checkForUpdate() }.getOrNull()
            }
            if (update != null) {
                showUpdateDialog(update)
            } else if (!silent) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showUpdateDialog(update: UpdateInfo) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available_title, update.versionName))
            .setMessage(update.notes.ifBlank { "Nova versão disponível para baixar e instalar." })
            .setPositiveButton(R.string.update_download_install) { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !packageManager.canRequestPackageInstalls()
                ) {
                    Toast.makeText(this, R.string.update_install_perm, Toast.LENGTH_LONG).show()
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                    )
                    return@setPositiveButton
                }

                Toast.makeText(this, R.string.update_downloading, Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    try {
                        val file = withContext(Dispatchers.IO) {
                            AppUpdater.downloadApk(this@MainActivity, update.apkUrl)
                        }
                        // Fecha a bolha e o app para o instalador atualizar sem conflito;
                        // PackageReplacedReceiver reabrirá o app automaticamente após concluir.
                        stopService(Intent(this@MainActivity, FloatingTranslatorService::class.java))
                        AppUpdater.installApk(this@MainActivity, file)
                        finishAffinity()
                    } catch (e: Exception) {
                        // Fallback: abre o link no navegador/Drive para baixar manualmente
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.apkUrl)))
                        }
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.msg_error_prefix, e.message ?: "update"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    override fun onDestroy() {
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        super.onDestroy()
    }
}
