package com.lortradutor.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lortradutor.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private lateinit var synthesizer: VoiceSynthesizer
    private lateinit var voice: VoiceQueue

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
        synthesizer = VoiceSynthesizer(this, prefs)
        voice = VoiceQueue(
            lifecycleScope,
            synthesizer::synthesize,
            prefs,
            onFailed = { Toast.makeText(this, R.string.msg_voice_failed, Toast.LENGTH_LONG).show() }
        )
        binding.ivMascotPreview.setImageResource(prefs.mascot.drawableRes)

        binding.btnStartBubble.setOnClickListener {
            requestPermissionsAndStart()
        }

        binding.btnStopService.setOnClickListener {
            stopService(Intent(this, FloatingTranslatorService::class.java))
            Toast.makeText(this, R.string.msg_service_stopped, Toast.LENGTH_SHORT).show()
            binding.btnStopService.visibility = View.GONE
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

        binding.toolbar.inflateMenu(R.menu.main)
        binding.toolbar.setOnMenuItemClickListener {
            openSettings()
            true
        }
        binding.btnConnect.setOnClickListener { openSettings() }

        binding.toggleSource.addOnButtonCheckedListener { _, id, checked ->
            if (checked) prefs.liveMicMode = id == R.id.btnSourceMic
        }

        binding.btnListen.setOnClickListener {
            voice.stop()
            voice.say(binding.tvTranslated.text.toString())
        }
        binding.btnCopy.setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("LOR Tradutor", binding.tvTranslated.text))
            Toast.makeText(this, R.string.msg_copied, Toast.LENGTH_SHORT).show()
        }
        binding.btnShare.setOnClickListener {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, binding.tvTranslated.text.toString())
            startActivity(Intent.createChooser(send, null))
        }

        binding.layoutMascotPicker.setOnClickListener {
            showMascotPickerDialog()
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates(silent = false)
        }

        // Depois de girar a tela, o mesmo compartilhamento não deve ser traduzido de novo.
        if (savedInstanceState == null) handleIncomingShareIntent(intent)
        checkForUpdates(silent = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val connected = prefs.hasApiKey
        binding.tvConnection.text = when {
            !connected -> getString(R.string.status_disconnected)
            prefs.effectiveProvider() == SttProvider.GEMINI -> getString(R.string.status_connected)
            else -> getString(R.string.status_connected_other, prefs.effectiveProvider().label)
        }
        binding.btnConnect.visibility = if (connected) View.GONE else View.VISIBLE
        binding.toggleSource.check(if (prefs.liveMicMode) R.id.btnSourceMic else R.id.btnSourceInternal)
        binding.btnStopService.visibility =
            if (FloatingTranslatorService.isRunning) View.VISIBLE else View.GONE
        TargetLanguages.bind(binding.ddTarget, prefs)
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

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
                    TranslationEngine.translate(text, prefs.resolvedTargetLang()).text
                }
                showResult(text, translated)
                speakIfEnabled(translated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(e.userMessage(this@MainActivity))
            }
        }
    }

    private fun translateMediaFile(uri: Uri) {
        if (!prefs.hasApiKey) {
            Toast.makeText(this, R.string.msg_need_key, Toast.LENGTH_LONG).show()
            openSettings()
            return
        }
        if (contentResolver.getType(uri)?.startsWith("video/") == true) {
            startActivity(
                Intent(this, VideoActivity::class.java)
                    .setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
            return
        }

        showProgress(0)
        binding.btnPickFile.isEnabled = false
        lifecycleScope.launch {
            try {
                val audio = withContext(Dispatchers.IO) {
                    MediaFileAudioExtractor.extractPcm16kMono(this@MainActivity, uri)
                }
                val result = withContext(Dispatchers.IO) {
                    TranslationEngine.translateMedia(audio.pcm, prefs, timed = false) { percent ->
                        runOnUiThread { showProgress(percent) }
                    }
                }
                if (result.original.isBlank()) {
                    showMessage(getString(R.string.msg_no_speech))
                } else {
                    showResult(result.original, result.translated)
                    speakIfEnabled(result.translated)
                    if (audio.wasCut) {
                        showMessage(getString(R.string.msg_file_cut, MediaFileAudioExtractor.MAX_MINUTES))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val noAudio = e.message == "NO_AUDIO_TRACK"
                showMessage(
                    if (noAudio) getString(R.string.msg_no_audio_track) else e.userMessage(this@MainActivity)
                )
            } finally {
                binding.progressFile.visibility = View.GONE
                binding.tvProgress.visibility = View.GONE
                binding.btnPickFile.isEnabled = true
            }
        }
    }

    private fun showProgress(percent: Int) {
        binding.progressFile.visibility = View.VISIBLE
        binding.tvProgress.visibility = View.VISIBLE
        binding.tvProgress.text = getString(R.string.processing_file, percent)
    }

    /** Erros ficam na tela até a pessoa ler; um aviso rápido some antes disso. */
    private fun showMessage(text: String) {
        MaterialAlertDialogBuilder(this)
            .setMessage(text)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }

    private fun showResult(original: String, translated: String) {
        binding.cardResult.visibility = View.VISIBLE
        binding.tvOriginal.text = original
        binding.tvTranslated.text = translated
    }

    private fun speakIfEnabled(text: String) {
        if (prefs.outputMode == OutputMode.TEXT_ONLY) return
        voice.stop()
        voice.say(text)
    }

    private fun showMascotPickerDialog() {
        val mascots = MascotType.availableEntries()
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
        voice.stop()
        synthesizer.release()
        super.onDestroy()
    }
}
