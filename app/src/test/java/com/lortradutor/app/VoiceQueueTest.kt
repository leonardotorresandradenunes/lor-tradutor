package com.lortradutor.app

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceQueueTest {

    private val prefs = PrefsManager(ApplicationProvider.getApplicationContext())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val spoken = mutableListOf<String>()
    private var failures = 0

    private fun queue(synthesize: suspend (String) -> File?) =
        VoiceQueue(scope, synthesize, prefs, onFailed = { failures++ })

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun `waiting phrases are joined and none is dropped`() {
        val voice = queue { spoken += it; File.createTempFile("voice", ".wav") }
        listOf("um.", "dois.", "três.", "quatro.", "cinco.").forEach(voice::say)
        settle()
        assertEquals("um. dois. três. quatro. cinco.", spoken.joinToString(" "))
        scope.cancel()
    }

    @Test
    fun `one failed voice is reported and does not silence the next`() {
        val voice = queue { spoken += it; if (it == "a") throw IOException("x") else null }
        voice.say("a"); settle()
        voice.say("b"); settle()
        assertEquals(listOf("a", "b"), spoken)
        assertEquals(2, failures)
        scope.cancel()
    }

    @Test
    fun `stop discards what was waiting but later phrases still speak`() {
        val voice = queue { spoken += it; null }
        voice.say("antiga"); voice.stop(); voice.say("nova"); settle()
        assertEquals(listOf("nova"), spoken)
        scope.cancel()
    }
}
