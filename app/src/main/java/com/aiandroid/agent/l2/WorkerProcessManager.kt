package com.aiandroid.agent.l2

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Supervisore di Process 2 (`libagent_worker.so` in `nativeLibraryDir`):
 * - Avvio on-demand con lo stesso UID di Process 1 (compatibile con UDS 0600 + SO_PEERCRED + W^X Android 10-16).
 * - Sopravvive a eventuali kill `lmkd` o crash di Process 2 e riavvia pulitamente alla richiesta successiva.
 * - Gestisce unload immediato su pressione RAM (`onTrimMemory`) e cancel out-of-band.
 */
class WorkerProcessManager(private val context: Context) {

    private val lock = ReentrantLock()
    private val ipcDir = File(context.filesDir, "ipc")
    val socketFile = File(ipcDir, "worker.sock")
    val client = UdsIpcClient(socketFile.absolutePath)

    @Volatile
    private var process: Process? = null
    @Volatile
    private var lastModelPath: String? = null

    fun workerBinaryFile(): File = File(context.applicationInfo.nativeLibraryDir, "libagent_worker.so")

    fun modelsExternalDir(): File {
        val dir = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun modelsInternalDir(): File {
        val dir = File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Cerca il modello GGUF preferendo LFM2.5-1.2B-Instruct-QAD-Q4_0 (storage interno ext4/f2fs -> esterno).
     */
    fun resolveModelFile(): File? {
        val dirs = listOf(modelsInternalDir(), modelsExternalDir())
        val preferredNames = listOf(
            "LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf",
            "LFM2.5-1.2B-Instruct-Q4_0.gguf",
            "Qwen3.5-0.8B-Q4_0.gguf",
        )
        for (dir in dirs) {
            for (name in preferredNames) {
                val f = File(dir, name)
                if (f.isFile && f.canRead() && f.length() > 10_000_000L) return f
            }
        }
        for (dir in dirs) {
            val anyGguf = dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) && f.length() > 10_000_000L }
                ?.sortedBy { it.name }
                ?.firstOrNull()
            if (anyGguf != null) return anyGguf
        }
        return null
    }

    fun detectProfile(modelFile: File): String =
        if (modelFile.name.contains("qwen", ignoreCase = true)) "qwen35" else "lfm25"

    fun ensureGrammarFile(): File {
        ensureIpcDir0700()
        val gFile = File(ipcDir, "action.gbnf")
        runCatching {
            val assetBytes = context.assets.open("grammars/action.gbnf").use { it.readBytes() }
            val existing = if (gFile.exists()) gFile.readBytes() else null
            if (existing == null || !existing.contentEquals(assetBytes)) {
                gFile.writeBytes(assetBytes)
                Os.chmod(gFile.absolutePath, 0b110_000_000) // 0600
            }
        }.onFailure {
            Log.w(TAG, "Failed to extract action.gbnf asset: ${it.message}")
        }
        return gFile
    }

    fun ensurePrefixCacheDir(): File {
        ensureIpcDir0700()
        val dir = File(ipcDir, "prefix_cache")
        if (!dir.exists()) dir.mkdirs()
        runCatching { Os.chmod(dir.absolutePath, 0b111_000_000) } // 0700
        return dir
    }

    fun isProcessAlive(): Boolean = process?.isAlive == true

    /**
     * Avvia Process 2 on-demand se non è già vivo e risponde su `health`.
     */
    fun ensureStarted(): Result<Unit> = lock.withLock {
        if (isProcessAlive() && client.health(1000).ok) {
            return Result.success(Unit)
        }
        stopLocked()

        val bin = workerBinaryFile()
        if (!bin.exists() || !bin.canExecute()) {
            return Result.failure(IllegalStateException("Worker binary missing/non-exec: ${bin.absolutePath}"))
        }
        val model = resolveModelFile()
            ?: return Result.failure(IllegalStateException("Nessun modello GGUF trovato in ${modelsExternalDir().absolutePath}"))

        ensureIpcDir0700()
        val grammar = ensureGrammarFile()
        val cacheDir = ensurePrefixCacheDir()
        if (socketFile.exists()) socketFile.delete()

        val profile = detectProfile(model)
        val cmd = listOf(
            bin.absolutePath,
            "--socket", socketFile.absolutePath,
            "--model", model.absolutePath,
            "--grammar", grammar.absolutePath,
            "--cache-dir", cacheDir.absolutePath,
            "--profile", profile,
            "--ctx", "1024",
            "--threads", "8",
            "--cpu-mask", "0xff",
            "--temp", "0.0",
            "--max-tokens", "48",
            "--idle-sec", "45",
            "--min-ram-mb", "450",
        )

        Log.i(TAG, "Starting Process 2: bin=${bin.name} model=${model.name} profile=$profile")
        val proc = try {
            ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        process = proc
        lastModelPath = model.absolutePath
        startLogPump(proc)

        // Attende che il server UDS sia in ascolto (max 3000 ms)
        val deadline = System.currentTimeMillis() + 3000L
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) {
                val rc = runCatching { proc.exitValue() }.getOrDefault(-1)
                stopLocked()
                return Result.failure(IllegalStateException("Process 2 exited prematurely rc=$rc"))
            }
            if (socketFile.exists() && client.health(500).ok) {
                Log.i(TAG, "Process 2 ready on ${socketFile.absolutePath}")
                return Result.success(Unit)
            }
            Thread.sleep(80L)
        }
        stopLocked()
        return Result.failure(IllegalStateException("Timeout waiting for Process 2 UDS socket"))
    }

    fun cancelActive(reqId: String = ""): Boolean {
        if (!isProcessAlive() || !socketFile.exists()) return false
        return client.cancel(reqId)
    }

    fun unloadModel(): Boolean {
        if (!isProcessAlive() || !socketFile.exists()) return false
        return client.unload()
    }

    fun shutdown() = lock.withLock {
        if (isProcessAlive() && socketFile.exists()) {
            client.shutdown(1500)
        }
        stopLocked()
    }

    fun statusSummary(): String {
        val model = resolveModelFile()
        val modelStr = model?.name ?: "NO_GGUF"
        if (!isProcessAlive()) {
            return "W2:STOPPED | model=$modelStr"
        }
        val h = client.health(800)
        return if (h.ok) {
            "W2:${h.state} (rss=${h.rssKb / 1024}MiB, idle=${h.idleSec}s) | model=${h.modelId}"
        } else {
            "W2:UNREACHABLE | model=$modelStr"
        }
    }

    private fun ensureIpcDir0700() {
        if (!ipcDir.exists()) ipcDir.mkdirs()
        runCatching { Os.chmod(ipcDir.absolutePath, 0b111_000_000) } // 0700
    }

    private fun stopLocked() {
        process?.let { p ->
            if (p.isAlive) {
                runCatching { p.destroy() }
                runCatching {
                    if (!p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        p.destroyForcibly()
                    }
                }
            }
        }
        process = null
        if (socketFile.exists()) socketFile.delete()
    }

    private fun startLogPump(proc: Process) {
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        Log.i(TAG_WORKER, line)
                    }
                }
            }
            val rc = runCatching { proc.waitFor() }.getOrDefault(-1)
            Log.w(TAG, "Process 2 terminated (exit=$rc)")
        }, "worker2-log").apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private const val TAG = "WorkerProcessMgr"
        private const val TAG_WORKER = "NativeWorker2"
    }
}
