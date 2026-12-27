package com.lortradutor.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Atualizar o app não pode apagar nem trocar a chave e a conta que a pessoa já salvou. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpgradeTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val raw = context.getSharedPreferences("lor_tradutor_prefs", Context.MODE_PRIVATE)

    /** O que a versão 1.6.0 gravava. */
    private fun saveAsOldVersion(provider: String, key: String) = raw.edit()
        .putString("stt_provider", provider)
        .putString("stt_api_key", key)
        .putString("google_account_email", "pessoa@example.com")
        .putString("google_oauth_token", "token")
        .putString("stt_endpoint", "https://api.groq.com/openai/v1/audio/transcriptions")
        .putString("stt_model", "gemini-2.5-flash")
        .putFloat("speech_rate", 1.15f)
        .commit()

    @Test
    fun `opening the new version keeps key and account untouched`() {
        saveAsOldVersion("groq", "AQ.Ab8abc")
        val before = HashMap(raw.all)
        Robolectric.buildActivity(MainActivity::class.java).setup()
        Robolectric.buildActivity(SettingsActivity::class.java).setup().pause().stop().destroy()
        assertEquals(before, raw.all.filterKeys { it in before })
    }

    @Test
    fun `new google key saved under groq now goes to gemini with a current model`() {
        saveAsOldVersion("groq", "AQ.Ab8abc")
        val prefs = PrefsManager(context)
        assertEquals(SttProvider.GEMINI, prefs.effectiveProvider())
        assertEquals("", prefs.geminiModel)
    }

    @Test
    fun `other keys keep their own service`() {
        saveAsOldVersion("gemini", "gsk_abc")
        assertEquals(SttProvider.GROQ, PrefsManager(context).effectiveProvider())
        saveAsOldVersion("custom", "AIzaabc")
        assertEquals(SttProvider.CUSTOM, PrefsManager(context).effectiveProvider())
    }
}
