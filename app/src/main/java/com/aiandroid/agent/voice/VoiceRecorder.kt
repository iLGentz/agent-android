package com.aiandroid.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Registratore PCM16 mono 16 kHz locale (zero rete) su `AudioRecord`.
 * Scrive un file WAV RIFF standard con header aggiornato allo stop e calcola RMS/picco reali.
 */
class VoiceRecorder {

    data class RecordingResult(
        val ok: Boolean,
        val wavFile: File?,
        val durationMs: Long,
        val peakAmp: Int,
        val rmsAmp: Double,
        val error: String = "",
    )

    private val recording = AtomicBoolean(false)
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeFile: File? = null
    @Volatile
    private var startTimeMs: Long = 0L
    @Volatile
    private var totalBytesWritten: Long = 0L
    @Volatile
    private var maxPeak: Int = 0
    @Volatile
    private var sumSquares: Double = 0.0
    @Volatile
    private var totalSamples: Long = 0L
    @Volatile
    private var lastError: String = ""

    fun isRecording(): Boolean = recording.get()

    @SuppressLint("MissingPermission")
    fun startRecording(
        outputWavFile: File,
        onAutoStop: (() -> Unit)? = null,
    ): Result<Unit> {
        if (!recording.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Registrazione già attiva"))
        }

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBuf <= 0) {
            recording.set(false)
            return Result.failure(IllegalStateException("AudioRecord buffer size non valido: $minBuf"))
        }
        val bufBytes = (minBuf * 2).coerceAtLeast(4096)

        val audioRecord = runCatching {
            createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes)
                ?: createAudioRecord(MediaRecorder.AudioSource.MIC, bufBytes)
        }.getOrNull()

        if (audioRecord == null) {
            recording.set(false)
            return Result.failure(IllegalStateException("Impossibile inizializzare AudioRecord"))
        }

        outputWavFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        if (outputWavFile.exists()) outputWavFile.delete()

        activeFile = outputWavFile
        startTimeMs = System.currentTimeMillis()
        totalBytesWritten = 0L
        maxPeak = 0
        sumSquares = 0.0
        totalSamples = 0L
        lastError = ""

        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val shortBuf = ShortArray(bufBytes / 2)
            val byteBuf = ByteArray(shortBuf.size * 2)
            var hitMaxDuration = false
            try {
                FileOutputStream(outputWavFile).use { fos ->
                    // Spazio riservato per header WAV 44 byte
                    fos.write(ByteArray(44))
                    audioRecord.startRecording()
                    val deadline = System.currentTimeMillis() + MAX_RECORD_MS
                    while (recording.get()) {
                        if (System.currentTimeMillis() >= deadline) {
                            hitMaxDuration = true
                            recording.set(false)
                            break
                        }
                        val read = audioRecord.read(shortBuf, 0, shortBuf.size)
                        if (read > 0) {
                            var bi = 0
                            for (i in 0 until read) {
                                val s = shortBuf[i]
                                val a = abs(s.toInt())
                                if (a > maxPeak) maxPeak = a
                                sumSquares += s.toDouble() * s.toDouble()
                                byteBuf[bi++] = (s.toInt() and 0xFF).toByte()
                                byteBuf[bi++] = ((s.toInt() shr 8) and 0xFF).toByte()
                            }
                            totalSamples += read.toLong()
                            fos.write(byteBuf, 0, bi)
                            totalBytesWritten += bi.toLong()
                        } else if (read < 0) {
                            lastError = "AudioRecord read err=$read"
                            break
                        }
                    }
                    fos.flush()
                }
                if (outputWavFile.isFile && outputWavFile.length() >= 44L) {
                    RandomAccessFile(outputWavFile, "rw").use { raf ->
                        writeWavHeader(raf, totalBytesWritten.toInt(), SAMPLE_RATE)
                    }
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "Recording failed", e)
            } finally {
                runCatching { audioRecord.stop() }
                runCatching { audioRecord.release() }
                recording.set(false)
                if (hitMaxDuration) {
                    onAutoStop?.invoke()
                }
            }
        }, "voice-recorder")
        workerThread = t
        t.start()
        return Result.success(Unit)
    }

    fun stopRecording(): RecordingResult {
        recording.set(false)
        runCatching { workerThread?.join(2500L) }
        workerThread = null

        val file = activeFile
        val bytes = totalBytesWritten
        val durationMs = if (totalSamples > 0L) (totalSamples * 1000L) / SAMPLE_RATE else (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
        val rms = if (totalSamples > 0L) sqrt(sumSquares / totalSamples.toDouble()) else 0.0
        val ok = lastError.isEmpty() && file != null && file.isFile && bytes > 0L
        Log.i(TAG, "Stopped recording: ok=$ok dur=${durationMs}ms bytes=$bytes rms=${"%.1f".format(rms)} peak=$maxPeak err='$lastError'")
        return RecordingResult(
            ok = ok,
            wavFile = file,
            durationMs = durationMs,
            peakAmp = maxPeak,
            rmsAmp = rms,
            error = lastError,
        )
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int, bufBytes: Int): AudioRecord? {
        val ar = AudioRecord(source, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufBytes)
        return if (ar.state == AudioRecord.STATE_INITIALIZED) {
            ar
        } else {
            ar.release()
            null
        }
    }

    companion object {
        private const val TAG = "VoiceRecorder"
        const val SAMPLE_RATE = 16000
        const val MAX_RECORD_MS = 15_000L
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        fun computeRms(samples: ShortArray, count: Int): Double {
            if (count <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until count) {
                val v = samples[i].toDouble()
                sum += v * v
            }
            return sqrt(sum / count.toDouble())
        }

        fun writeWavHeader(out: RandomAccessFile, pcmDataBytes: Int, sampleRate: Int = SAMPLE_RATE) {
            val totalDataLen = pcmDataBytes + 36
            val byteRate = sampleRate * 2
            val h = ByteArray(44)
            // RIFF
            h[0] = 'R'.code.toByte(); h[1] = 'I'.code.toByte(); h[2] = 'F'.code.toByte(); h[3] = 'F'.code.toByte()
            putIntLE(h, 4, totalDataLen)
            // WAVE
            h[8] = 'W'.code.toByte(); h[9] = 'A'.code.toByte(); h[10] = 'V'.code.toByte(); h[11] = 'E'.code.toByte()
            // fmt
            h[12] = 'f'.code.toByte(); h[13] = 'm'.code.toByte(); h[14] = 't'.code.toByte(); h[15] = ' '.code.toByte()
            putIntLE(h, 16, 16) // PCM chunk size
            putShortLE(h, 20, 1) // PCM format
            putShortLE(h, 22, 1) // mono
            putIntLE(h, 24, sampleRate)
            putIntLE(h, 28, byteRate)
            putShortLE(h, 32, 2) // block align
            putShortLE(h, 34, 16) // bits per sample
            // data
            h[36] = 'd'.code.toByte(); h[37] = 'a'.code.toByte(); h[38] = 't'.code.toByte(); h[39] = 'a'.code.toByte()
            putIntLE(h, 40, pcmDataBytes)
            out.seek(0L)
            out.write(h)
        }

        private fun putIntLE(buf: ByteArray, offset: Int, v: Int) {
            buf[offset] = (v and 0xFF).toByte()
            buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
            buf[offset + 2] = ((v shr 16) and 0xFF).toByte()
            buf[offset + 3] = ((v shr 24) and 0xFF).toByte()
        }

        private fun putShortLE(buf: ByteArray, offset: Int, v: Int) {
            buf[offset] = (v and 0xFF).toByte()
            buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
        }
    }
}
