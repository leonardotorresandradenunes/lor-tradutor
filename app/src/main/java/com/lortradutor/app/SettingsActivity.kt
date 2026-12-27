package com.lortradutor.app

import android.accounts.AccountManager
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lortradutor.app.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: PrefsManager
    private lateinit var synthesizer: VoiceSynthesizer
    private lateinit var voice: VoiceQueue

    /** A pessoa saiu para copiar a chave; ao voltar, procuramos a chave na área de transferência. */
    private var waitingForKey = false

    private val accountPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty()
        if (result.resultCode == RESULT_OK && name.isNotEmpty()) {
            prefs.googleAccountEmail = name
            showConnection()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)
        synthesizer = VoiceSynthesizer(this, prefs)
        voice = VoiceQueue(
            lifecycleScope,
            synthesizer::synthesize,
            prefs,
            onFailed = { Toast.makeText(this, R.string.msg_voice_failed, Toast.LENGTH_LONG).show() }
        )
        waitingForKey = savedInstanceState?.getBoolean(STATE_WAITING) ?: false

        binding.toolbar.setNavigationOnClickListener { finish() }
        setUpConnection()
        setUpTranslation()
        setUpVoice()
        setUpCustomServer()
        showConnection()
        loadModels()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_WAITING, waitingForKey)
    }

    // O Android só deixa ler a área de transferência quando a janela tem foco.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !waitingForKey) return
        val copied = getSystemService(ClipboardManager::class.java).primaryClip
            ?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
        if (GOOGLE_KEY.matches(copied)) {
            waitingForKey = false
            if (copied != prefs.apiKey) {
                binding.etApiKey.setText(copied)
                testAndSaveKey(copied)
            }
        }
    }

    private fun setUpConnection() {
        binding.btnAccount.setOnClickListener {
            accountPicker.launch(
                AccountManager.newChooseAccountIntent(
                    null, null, arrayOf("com.google"), null, null, null, null
                )
            )
        }
        binding.btnGetKey.setOnClickListener {
            val url = Uri.parse("https://aistudio.google.com/apikey").buildUpon()
            if (prefs.googleAccountEmail.isNotEmpty()) {
                url.appendQueryParameter("authuser", prefs.googleAccountEmail)
            }
            waitingForKey = true
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, url.build())) }
                .onFailure { toast(it.userMessage(this)) }
        }
        binding.btnTestKey.setOnClickListener {
            val key = binding.etApiKey.text?.toString()?.trim().orEmpty()
            if (key.isNotEmpty()) testAndSaveKey(key) else if (prefs.hasApiKey) testAndSaveKey(prefs.apiKey)
        }
        binding.btnRemoveKey.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage(R.string.confirm_remove_key)
                .setPositiveButton(R.string.btn_remove_key) { _, _ ->
                    prefs.apiKey = ""
                    showConnection()
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    /** A chave atual só é trocada depois que a nova for aceita. */
    private fun testAndSaveKey(key: String) {
        val provider = SttProvider.fromApiKey(key)
        if (prefs.provider == SttProvider.CUSTOM || (provider != null && provider != SttProvider.GEMINI)) {
            saveKey(key)
            toast(getString(R.string.key_saved_untested, prefs.effectiveProvider().label))
            return
        }
        binding.btnTestKey.isEnabled = false
        binding.boxApiKey.error = null
        binding.boxApiKey.helperText = getString(R.string.key_testing)
        lifecycleScope.launch {
            try {
                val models = withContext(Dispatchers.IO) {
                    GeminiClient.shared.listListeningModels(key)
                }
                saveKey(key)
                showModels(models)
                binding.boxApiKey.helperText = getString(R.string.key_ok)
            } catch (e: ApiException) {
                val kept = if (key != prefs.apiKey) "\n" + getString(R.string.key_kept) else ""
                binding.boxApiKey.helperText = null
                binding.boxApiKey.error = e.userMessage(this@SettingsActivity) + kept
            } finally {
                binding.btnTestKey.isEnabled = true
            }
        }
    }

    private fun saveKey(key: String) {
        prefs.apiKey = key
        binding.etApiKey.setText("")
        showConnection()
    }

    private fun showConnection() {
        val email = prefs.googleAccountEmail
        binding.tvAccount.text =
            if (email.isEmpty()) getString(R.string.account_none) else getString(R.string.account_linked, email)
        binding.btnAccount.setText(
            if (email.isEmpty()) R.string.btn_choose_account else R.string.btn_change_account
        )
        binding.tvKeyStatus.text = if (prefs.hasApiKey) {
            getString(R.string.key_saved, prefs.apiKey.takeLast(4))
        } else {
            getString(R.string.key_none)
        }
        binding.btnRemoveKey.visibility = if (prefs.hasApiKey) View.VISIBLE else View.GONE
        binding.boxModel.visibility =
            if (prefs.effectiveProvider() == SttProvider.GEMINI) View.VISIBLE else View.GONE
    }

    private fun loadModels() {
        showModels(emptyList())
        if (!prefs.hasApiKey || prefs.effectiveProvider() != SttProvider.GEMINI) return
        lifecycleScope.launch {
            val models = withContext(Dispatchers.IO) {
                runCatching { GeminiClient.shared.listListeningModels(prefs.apiKey) }.getOrNull()
            }
            if (models != null) showModels(models)
        }
    }

    private fun showModels(available: List<String>) {
        val models = listOf("") + (GeminiClient.LISTENING_MODELS + available + prefs.geminiModel)
            .filter { it.isNotEmpty() }.distinct()
        binding.ddModel.bindChoices(
            models.map { it.ifEmpty { getString(R.string.model_auto) } },
            models.indexOf(prefs.geminiModel)
        ) { prefs.geminiModel = models[it] }
    }

    private fun setUpTranslation() {
        TargetLanguages.bind(binding.ddTarget, prefs)
        val modes = listOf(OutputMode.BOTH, OutputMode.AUDIO_ONLY, OutputMode.TEXT_ONLY)
        val labels = listOf(R.string.output_both, R.string.output_audio, R.string.output_text)
        binding.ddOutput.bindChoices(labels.map(::getString), modes.indexOf(prefs.outputMode)) {
            prefs.outputMode = modes[it]
        }
    }

    private fun setUpVoice() {
        binding.swNatural.isChecked = prefs.naturalVoiceEnabled
        binding.swNatural.setOnCheckedChangeListener { _, on -> prefs.naturalVoiceEnabled = on }

        val voices = listOf("", "Aoede", "Leda", "Kore", "Sulafat", "Puck", "Charon", "Orus", "Achird")
        binding.ddVoice.bindChoices(
            voices.map { it.ifEmpty { getString(R.string.voice_mascot, prefs.mascot.label) } },
            voices.indexOf(prefs.naturalVoiceName).coerceAtLeast(0)
        ) { prefs.naturalVoiceName = voices[it] }

        // O controle só aceita passos de 0,05; um valor salvo fora disso faria a tela fechar.
        val rate = Math.round(prefs.speechRate.coerceIn(0.75f, 1.75f) * 20) / 20f
        binding.sliderSpeechRate.value = rate
        binding.tvSpeechRate.text = getString(R.string.settings_speech_rate, rate)
        binding.sliderSpeechRate.addOnChangeListener { _, value, _ ->
            prefs.speechRate = value
            binding.tvSpeechRate.text = getString(R.string.settings_speech_rate, value)
        }
        binding.btnListen.setOnClickListener {
            voice.stop()
            voice.say(getString(R.string.voice_sample))
        }
    }

    private fun setUpCustomServer() {
        val custom = prefs.provider == SttProvider.CUSTOM
        binding.swCustom.isChecked = custom
        binding.boxCustom.visibility = if (custom) View.VISIBLE else View.GONE
        binding.etEndpoint.setText(prefs.endpoint)
        binding.etModel.setText(prefs.model)
        binding.etEndpoint.doAfterTextChanged { prefs.endpoint = it.toString() }
        binding.etModel.doAfterTextChanged { prefs.model = it.toString() }
        binding.swCustom.setOnCheckedChangeListener { _, on ->
            prefs.provider = if (on) SttProvider.CUSTOM else SttProvider.GEMINI
            binding.boxCustom.visibility = if (on) View.VISIBLE else View.GONE
            showConnection()
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        voice.stop()
        synthesizer.release()
        super.onDestroy()
    }

    private companion object {
        const val STATE_WAITING = "waiting_for_key"
        val GOOGLE_KEY = Regex("(AIza|AQ\\.)[A-Za-z0-9_.\\-]{20,}")
    }
}
