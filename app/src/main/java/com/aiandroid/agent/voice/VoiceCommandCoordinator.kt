package com.aiandroid.agent.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.core.AgentOrchestrator
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.service.AgentForegroundService
import com.aiandroid.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordina la modalità solo vocale offline con esecuzione strettamente sequenziale in RAM:
 * IDLE -> (tap) LISTENING -> (tap) TRANSCRIBING (scarica prima LLM L2!) -> EXECUTING -> IDLE.
 */
class VoiceCommandCoordinator(
    private val context: Context,
    private val orchestrator: AgentOrchestrator,
) {
    enum class VoiceState { IDLE, LISTENING, TRANSCRIBING, EXECUTING }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recorder = VoiceRecorder()
    private val stateRef = AtomicReference(VoiceState.IDLE)
    private val sessionGen = AtomicLong(0L)

    fun currentState(): VoiceState = stateRef.get()

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun overlay(): VoiceOverlayController? =
        AgentAccessibilityService.getInstance()?.voiceOverlayController

    private fun setState(newState: VoiceState, chipMsg: String? = null, autoHideMs: Long = 0L) {
        stateRef.set(newState)
        overlay()?.updateState(newState, chipMsg, autoHideMs)
    }

    fun onButtonTap() {
        when (stateRef.get()) {
            VoiceState.IDLE -> startListening()
            VoiceState.LISTENING -> stopListeningAndProcess()
            VoiceState.TRANSCRIBING -> {
                sessionGen.incrementAndGet()
                orchestrator.asrEngine.cancelActive()
                orchestrator.appendLog("VOICE: trascrizione annullata")
                setState(VoiceState.IDLE, "Annullato", autoHideMs = 1500L)
            }
            VoiceState.EXECUTING -> {
                sessionGen.incrementAndGet()
                KillSwitch.trigger("VOICE_OVERLAY_STOP")
                orchestrator.appendLog("VOICE: esecuzione fermata da overlay")
                setState(VoiceState.IDLE, "Fermato", autoHideMs = 1500L)
            }
        }
    }

    private fun startListening() {
        if (!hasMicPermission()) {
            orchestrator.appendLog("VOICE: permesso RECORD_AUDIO mancante")
            setState(VoiceState.IDLE, "Concedi microfono", autoHideMs = 3000L)
            runCatching {
                val i = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
                }
                context.startActivity(i)
            }
            return
        }
        if (orchestrator.asrEngine.resolveModelFile() == null) {
            orchestrator.appendLog("VOICE: modello ASR ggml-*.bin mancante in files/models/")
            setState(VoiceState.IDLE, "Modello ASR mancante", autoHideMs = 3000L)
            return
        }

        if (recorder.isRecording()) {
            val stale = recorder.stopRecording()
            runCatching { stale.wavFile?.delete() }
            AgentForegroundService.setMicActive(context, false)
            orchestrator.appendLog("VOICE: stop registrazione residua prima di nuovo ascolto")
        }

        // Promuove FGS con type=microphone solo per la durata della registrazione
        sessionGen.incrementAndGet()
        AgentForegroundService.setMicActive(context, true)
        val wavFile = File(context.cacheDir, "voice_cmd_${System.currentTimeMillis()}.wav")
        val res = recorder.startRecording(wavFile) {
            // Auto-stop a 15s
            stopListeningAndProcess()
        }
        if (res.isFailure) {
            AgentForegroundService.setMicActive(context, false)
            val err = res.exceptionOrNull()?.message ?: "err"
            orchestrator.appendLog("VOICE start failed: $err")
            setState(VoiceState.IDLE, "Errore microfono", autoHideMs = 2500L)
            return
        }
        orchestrator.appendLog("VOICE: ascolto avviato (premi ancora per inviare)")
        setState(VoiceState.LISTENING)
    }

    private fun stopListeningAndProcess() {
        if (!stateRef.compareAndSet(VoiceState.LISTENING, VoiceState.TRANSCRIBING)) return
        val gen = sessionGen.get()
        setState(VoiceState.TRANSCRIBING, "Trascrivo...")

        scope.launch {
            val rec = recorder.stopRecording()
            AgentForegroundService.setMicActive(context, false)
            val wav = rec.wavFile
            if (!rec.ok || wav == null) {
                runCatching { wav?.delete() }
                if (sessionGen.get() != gen) return@launch
                orchestrator.appendLog("VOICE record err: ${rec.error}")
                setState(VoiceState.IDLE, "Errore audio", autoHideMs = 2200L)
                return@launch
            }
            if (rec.durationMs < 250L || (rec.rmsAmp < 35.0 && rec.peakAmp < 250)) {
                runCatching { wav.delete() }
                if (sessionGen.get() != gen) return@launch
                orchestrator.appendLog("VOICE: audio troppo breve o silenzio (dur=${rec.durationMs}ms rms=${"%.1f".format(rec.rmsAmp)} peak=${rec.peakAmp})")
                setState(VoiceState.IDLE, "Nessuna voce", autoHideMs = 2000L)
                return@launch
            }

            runAsrAndOptionallyDispatch(wav, deleteWavAfter = true, dispatchGoal = true, expectedGen = gen)
        }
    }

    fun testTranscribeWav(wavPath: String, dispatchGoal: Boolean) {
        val wav = File(wavPath)
        if (!wav.isFile) {
            orchestrator.appendLog("VOICE TEST WAV mancante: $wavPath")
            return
        }
        val gen = sessionGen.incrementAndGet()
        orchestrator.asrEngine.cancelActive()
        if (recorder.isRecording()) {
            val stale = recorder.stopRecording()
            runCatching { stale.wavFile?.delete() }
            AgentForegroundService.setMicActive(context, false)
        }
        setState(VoiceState.TRANSCRIBING, "Trascrivo WAV...")
        scope.launch {
            runAsrAndOptionallyDispatch(wav, deleteWavAfter = false, dispatchGoal = dispatchGoal, expectedGen = gen)
        }
    }

    private fun runAsrAndOptionallyDispatch(
        wav: File,
        deleteWavAfter: Boolean,
        dispatchGoal: Boolean,
        expectedGen: Long,
    ) {
        // Igiene RAM strettamente sequenziale: mai LLM e ASR in RAM insieme su 4 GB!
        if (orchestrator.workerManager.isProcessAlive()) {
            val unloaded = orchestrator.workerManager.unloadModel()
            orchestrator.appendLog("VOICE: unload preventivo L2 worker -> $unloaded")
        }

        if (sessionGen.get() != expectedGen) {
            if (deleteWavAfter) runCatching { wav.delete() }
            return
        }

        val health = orchestrator.healthMonitor.sample()
        val asrRes = orchestrator.asrEngine.transcribe(
            wavFile = wav,
            threads = 4,
            cpuMask = "0xf0",
            language = "it",
        )
        if (deleteWavAfter) {
            runCatching { wav.delete() }
        }

        logAsrTelemetry(asrRes, health.memAvailableMb, health.bigCpuTempC, health.batteryTempC)

        if (asrRes.errorCode == "CANCELLED") {
            orchestrator.appendLog("VOICE ASR annullato")
            return
        }
        if (sessionGen.get() != expectedGen) {
            return
        }

        if (!asrRes.ok) {
            orchestrator.appendLog("VOICE ASR err [${asrRes.errorCode}]: ${asrRes.error}")
            setState(VoiceState.IDLE, "Errore ASR", autoHideMs = 2500L)
            return
        }
        val text = asrRes.text.trim()
        orchestrator.appendLog(
            "VOICE ASR OK: \"$text\" (audio=${asrRes.audioMs}ms load=${asrRes.loadMs}ms asr=${asrRes.asrMs}ms rss=${asrRes.rssKb / 1024}MiB)"
        )
        if (text.isEmpty()) {
            setState(VoiceState.IDLE, "Nessun testo", autoHideMs = 2000L)
            return
        }

        if (!dispatchGoal) {
            setState(VoiceState.IDLE, "\"$text\"", autoHideMs = 2500L)
            return
        }

        setState(VoiceState.EXECUTING, "\"$text\"")
        orchestrator.submitGoal(text) { summary ->
            if (sessionGen.get() != expectedGen) return@submitGoal
            val chip = if (summary.status == "OK") "OK: \"$text\"" else "${summary.status}: \"$text\""
            setState(VoiceState.IDLE, chip, autoHideMs = 2500L)
        }
    }

    private fun logAsrTelemetry(
        res: OfflineAsrEngine.AsrResult,
        memAvailMb: Long,
        bigC: Float?,
        batC: Float?,
    ) {
        val obj = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("tier", "ASR")
            put("ok", res.ok)
            put("transcript", res.text)
            put("audio_ms", res.audioMs)
            put("load_ms", res.loadMs)
            put("asr_ms", res.asrMs)
            put("total_ms", res.totalMs)
            put("rss_kb", res.rssKb)
            put("hwm_kb", res.hwmKb)
            put("mem_avail_mb", memAvailMb)
            put("big_c", bigC)
            put("bat_c", batC)
            if (!res.ok) {
                put("error_code", res.errorCode)
                put("error", res.error)
            }
        }
        orchestrator.jsonlLogger.append(obj)
    }

    companion object {
        private const val TAG = "VoiceCmdCoordinator"
    }
}
