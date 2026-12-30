package com.aiandroid.agent.voice

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Motore ASR offline on-demand (`libagent_asr.so`, whisper.cpp v1.9.6 ARMv8.0-A).
 * Eseguito come processo figlio separato: a fine trascrizione muore rilasciando il 100% della RAM.
 */
class OfflineAsrEngine(private val context: Context) {

    data class AsrResult(
        val ok: Boolean,
        val text: String = "",
        val audioMs: Long = 0L,
        val loadMs: Long = 0L,
        val asrMs: Long = 0L,
        val totalMs: Long = 0L,
        val rssKb: Long = 0L,
        val hwmKb: Long = 0L,
        val errorCode: String = "",
        val error: String = "",
    )

    private val activeProcess = AtomicReference<Process?>(null)
    private val cancelled = AtomicBoolean(false)

    fun binaryFile(): File = File(context.applicationInfo.nativeLibraryDir, "libagent_asr.so")

    fun modelsDir(): File {
        val dir = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun resolveModelFile(): File? {
        val dir = modelsDir()
        val preferred = listOf("ggml-base-q5_1.bin", "ggml-tiny-q5_1.bin")
        for (name in preferred) {
            val f = File(dir, name)
            if (f.isFile && f.canRead() && f.length() > 1_000_000L) return f
        }
        return dir.listFiles { f ->
            f.isFile && f.canRead() && f.name.startsWith("ggml-") && f.name.endsWith(".bin") && f.length() > 1_000_000L
        }?.sortedBy { it.name }?.firstOrNull()
    }

    fun statusSummary(): String {
        val binOk = binaryFile().let { it.isFile && it.canExecute() }
        val mdl = resolveModelFile()?.name ?: "MISSING"
        return "bin=${if (binOk) "OK" else "MISSING"} model=$mdl"
    }

    fun cancelActive() {
        cancelled.set(true)
        activeProcess.getAndSet(null)?.let { p ->
            Log.w(TAG, "Cancelling active ASR process")
            runCatching { p.destroyForcibly() }
        }
    }

    fun transcribe(
        wavFile: File,
        threads: Int = 4,
        cpuMask: String = "0xf0",
        language: String = "it",
        initialPrompt: String = DEFAULT_IT_PROMPT,
        timeoutMs: Long = 30_000L,
    ): AsrResult {
        cancelled.set(false)
        val bin = binaryFile()
        if (!bin.isFile || !bin.canExecute()) {
            return AsrResult(ok = false, errorCode = "NO_ASR_BIN", error = bin.absolutePath)
        }
        val model = resolveModelFile()
            ?: return AsrResult(ok = false, errorCode = "NO_ASR_MODEL", error = modelsDir().absolutePath)
        if (!wavFile.isFile || wavFile.length() < 44L) {
            return AsrResult(ok = false, errorCode = "BAD_WAV", error = wavFile.absolutePath)
        }

        val cmd = listOf(
            bin.absolutePath,
            "--model", model.absolutePath,
            "--wav", wavFile.absolutePath,
            "--lang", language,
            "--threads", threads.coerceIn(1, 8).toString(),
            "--cpu-mask", cpuMask,
            "--prompt", initialPrompt,
        )

        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(false)
            val proc = pb.start()
            activeProcess.set(proc)

            val stdoutBuilder = StringBuilder()
            val tOut = Thread {
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                        stdoutBuilder.append(line).append('\n')
                    }
                }
            }
            val stderrBuilder = StringBuilder()
            val tErr = Thread {
                runCatching {
                    proc.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                        if (stderrBuilder.length < 1024) stderrBuilder.append(line).append('\n')
                    }
                }
            }
            tOut.start()
            tErr.start()

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (cancelled.get()) {
                activeProcess.compareAndSet(proc, null)
                runCatching { proc.destroyForcibly() }
                return AsrResult(ok = false, errorCode = "CANCELLED", error = "cancelled by user")
            }
            if (!finished) {
                proc.destroyForcibly()
                activeProcess.compareAndSet(proc, null)
                return AsrResult(ok = false, errorCode = "TIMEOUT", error = "ASR timeout dopo ${timeoutMs}ms")
            }
            tOut.join(1000L)
            tErr.join(1000L)
            activeProcess.compareAndSet(proc, null)

            if (cancelled.get()) {
                return AsrResult(ok = false, errorCode = "CANCELLED", error = "cancelled by user")
            }

            val jsonLine = stdoutBuilder.toString()
                .lineSequence()
                .map { it.trim() }
                .lastOrNull { it.startsWith("{") && it.endsWith("}") }
                ?: return AsrResult(
                    ok = false,
                    errorCode = "NO_JSON",
                    error = "exit=${proc.exitValue()} stderr=${stderrBuilder.toString().take(180)}",
                )

            val parsed = parseAsrJson(jsonLine)
            Log.i(TAG, "ASR ok=${parsed.ok} text='${parsed.text}' audio=${parsed.audioMs}ms load=${parsed.loadMs}ms asr=${parsed.asrMs}ms rss=${parsed.rssKb / 1024}MiB")
            parsed
        } catch (e: Exception) {
            activeProcess.set(null)
            if (cancelled.get()) {
                AsrResult(ok = false, errorCode = "CANCELLED", error = "cancelled by user")
            } else {
                AsrResult(ok = false, errorCode = "EXEC_ERR", error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    companion object {
        private const val TAG = "OfflineAsrEngine"
        const val DEFAULT_IT_PROMPT =
            "Comandi vocali italiani: apri Wi-Fi, apri Bluetooth, alza il volume, abbassa il volume, metti in pausa, portami a casa, Casa Teresa, HERE WeGo, metti samurai su Spotify, scrivi a Teresita su Telegram, F-Droid, Clock."

        private val NOISE_TAG_RE = Regex("""\[[^\]]*\]|\((?:silenzio|musica|music|silence|applausi|risate)\)""", RegexOption.IGNORE_CASE)
        private val MULTI_WS_RE = Regex("""\s+""")

        fun cleanTranscript(raw: String): String {
            var s = NOISE_TAG_RE.replace(raw, " ")
            s = MULTI_WS_RE.replace(s, " ").trim()
            // Rimuove eventuale punteggiatura finale aggiunta da Whisper su comandi brevi ("Apri wifi.")
            while (s.isNotEmpty() && (s.endsWith('.') || s.endsWith(',') || s.endsWith('!'))) {
                s = s.dropLast(1).trimEnd()
            }
            return s
        }

        fun parseAsrJson(jsonLine: String): AsrResult = runCatching {
            val obj = JSONObject(jsonLine.trim())
            val ok = obj.optBoolean("ok", false)
            if (!ok) {
                AsrResult(
                    ok = false,
                    errorCode = obj.optString("error_code", "ASR_ERROR"),
                    error = obj.optString("error", "unknown"),
                )
            } else {
                AsrResult(
                    ok = true,
                    text = cleanTranscript(obj.optString("text", "")),
                    audioMs = obj.optLong("audio_ms", 0L),
                    loadMs = obj.optLong("load_ms", 0L),
                    asrMs = obj.optLong("asr_ms", 0L),
                    totalMs = obj.optLong("total_ms", 0L),
                    rssKb = obj.optLong("rss_kb", 0L),
                    hwmKb = obj.optLong("hwm_kb", 0L),
                )
            }
        }.getOrElse {
            AsrResult(ok = false, errorCode = "PARSE_ERR", error = it.message ?: "bad json")
        }
    }
}
