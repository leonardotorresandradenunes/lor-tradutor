package com.lortradutor.app

import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.MediaController
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lortradutor.app.databinding.ActivityVideoBinding
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Um trecho de voz traduzida e o momento do vídeo em que ele deve tocar. */
data class VoiceCue(val startMs: Long, val slotMs: Long, val text: String)

/** Junta legendas vizinhas em falas mais longas, para a voz não sair picotada. */
fun voiceCues(subtitles: List<Subtitle>, maxMs: Long = 12_000, gapMs: Long = 1_500): List<VoiceCue> {
    val groups = mutableListOf<MutableList<Subtitle>>()
    for (s in subtitles) {
        val group = groups.lastOrNull()
        if (group != null && s.startMs - group.last().endMs <= gapMs && s.endMs - group.first().startMs <= maxMs) {
            group += s
        } else {
            groups += mutableListOf(s)
        }
    }
    return groups.mapIndexed { i, g ->
        val start = g.first().startMs
        val next = groups.getOrNull(i + 1)?.first()?.startMs ?: (g.last().endMs + 3_000)
        VoiceCue(start, maxOf(next - start, 500), g.joinToString(" ") { it.translated })
    }
}

/** Mostra o vídeo com a legenda traduzida e a voz traduzida por cima do som original. */
class VideoActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoBinding
    private lateinit var prefs: PrefsManager
    private lateinit var synthesizer: VoiceSynthesizer

    private var subtitles = emptyList<Subtitle>()
    private var cues = emptyList<VoiceCue>()
    private val voices = mutableMapOf<Int, Deferred<File?>>()
    private var videoPlayer: MediaPlayer? = null
    private var voicePlayer: MediaPlayer? = null
    private var playedCue = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)
        synthesizer = VoiceSynthesizer(this, prefs)
        val uri = intent.data ?: return finish()

        binding.btnClose.setOnClickListener { finish() }
        binding.chipVoice.isChecked = prefs.outputMode != OutputMode.TEXT_ONLY
        binding.chipVoice.setOnCheckedChangeListener { _, on ->
            if (!on) stopVoice()
            setOriginalVolume()
        }
        lifecycleScope.launch { prepare(uri) }
    }

    private suspend fun prepare(uri: Uri) {
        showProgress(0)
        try {
            val audio = withContext(Dispatchers.IO) {
                MediaFileAudioExtractor.extractPcm16kMono(this@VideoActivity, uri)
            }
            val result = withContext(Dispatchers.IO) {
                TranslationEngine.translateMedia(audio.pcm, prefs, timed = true) { percent ->
                    runOnUiThread { showProgress(percent) }
                }
            }
            subtitles = result.subtitles
            cues = voiceCues(subtitles)
            binding.boxProgress.visibility = View.GONE
            when {
                subtitles.isEmpty() -> notice(getString(R.string.msg_no_speech))
                audio.wasCut -> notice(getString(R.string.msg_file_cut, MediaFileAudioExtractor.MAX_MINUTES))
            }
            play(uri)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            binding.boxProgress.visibility = View.GONE
            val message = if (e.message == "NO_AUDIO_TRACK") {
                getString(R.string.msg_no_audio_track)
            } else {
                e.userMessage(this)
            }
            MaterialAlertDialogBuilder(this)
                .setMessage(message)
                .setPositiveButton(R.string.btn_close) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    private suspend fun play(uri: Uri) {
        // Deixa a primeira fala pronta antes de começar.
        if (binding.chipVoice.isChecked && cues.isNotEmpty()) voiceFor(0).join()
        val controller = MediaController(this)
        controller.setAnchorView(binding.video)
        binding.video.setMediaController(controller)
        binding.video.setOnPreparedListener {
            videoPlayer = it
            setOriginalVolume()
            binding.video.start()
        }
        binding.video.setOnCompletionListener { playedCue = -1 }
        binding.video.setVideoURI(uri)
        while (true) {
            tick()
            delay(100)
        }
    }

    private fun tick() {
        val now = binding.video.currentPosition.toLong()
        showSubtitle(subtitles.lastOrNull { it.startMs <= now && now < it.endMs + 400 })

        if (!binding.video.isPlaying) {
            if (voicePlayer?.isPlaying == true) voicePlayer?.pause()
            return
        }
        if (!binding.chipVoice.isChecked) return

        val index = cues.indexOfLast { it.startMs <= now }
        for (i in maxOf(index, 0)..minOf(index + 2, cues.lastIndex)) voiceFor(i)
        if (index < 0) return
        if (index == playedCue) {
            // Voltou de uma pausa no meio da fala.
            voicePlayer?.let { if (!it.isPlaying) it.start() }
            return
        }
        stopVoice()
        val cue = cues[index]
        if (now - cue.startMs > LATE_MS) return
        val voice = voices.getValue(index)
        if (!voice.isCompleted) return
        playedCue = index
        startVoice(cue, runCatching { voice.getCompleted() }.getOrNull() ?: return)
    }

    private fun startVoice(cue: VoiceCue, file: File) {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(VoiceQueue.VOICE_ATTRIBUTES)
            player.setDataSource(file.path)
            player.prepare()
            // Acelera um pouco só quando a tradução é mais longa que a fala original.
            val needed = player.duration.toFloat() / cue.slotMs
            player.setOnCompletionListener {
                if (voicePlayer === it) voicePlayer = null
                it.release()
            }
            voicePlayer = player
            player.start()
            runCatching {
                player.playbackParams = player.playbackParams.setSpeed(
                    maxOf(prefs.speechRate, needed.coerceAtMost(MAX_SPEED))
                )
            }
        } catch (e: Exception) {
            voicePlayer = null
            player.release()
        }
    }

    private fun voiceFor(index: Int): Deferred<File?> = voices.getOrPut(index) {
        lifecycleScope.async { synthesizer.synthesize(cues[index].text) }
    }

    private fun stopVoice() {
        voicePlayer?.release()
        voicePlayer = null
        playedCue = -1
    }

    private fun setOriginalVolume() {
        val volume = if (binding.chipVoice.isChecked && cues.isNotEmpty()) 0.15f else 1f
        runCatching { videoPlayer?.setVolume(volume, volume) }
    }

    private fun showSubtitle(subtitle: Subtitle?) {
        val text = when {
            subtitle == null -> ""
            binding.chipOriginal.isChecked -> "${subtitle.original}\n${subtitle.translated}"
            else -> subtitle.translated
        }
        if (binding.tvSubtitle.text.toString() != text) binding.tvSubtitle.text = text
        binding.tvSubtitle.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showProgress(percent: Int) {
        binding.tvProgress.text = getString(R.string.processing_file, percent)
    }

    private fun notice(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        stopVoice()
        synthesizer.release()
        super.onDestroy()
    }

    private companion object {
        const val LATE_MS = 2_500L
        const val MAX_SPEED = 1.5f
    }
}
