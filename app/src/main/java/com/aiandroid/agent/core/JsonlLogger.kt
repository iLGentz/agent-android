package com.aiandroid.agent.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Logger locale JSONL con rotazione (max 2 MiB per file, 3 archivi).
 * Salva in `getExternalFilesDir("logs")/agent_runs.jsonl` per telemetria e promozione L2 -> L1.
 */
class JsonlLogger(private val context: Context) {

    private val lock = ReentrantLock()

    fun logFile(): File {
        val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "agent_runs.jsonl")
    }

    fun append(record: JSONObject) = lock.withLock {
        runCatching {
            val f = logFile()
            rotateIfNeeded(f)
            f.appendText(record.toString() + "\n", Charsets.UTF_8)
        }
    }

    private fun rotateIfNeeded(f: File) {
        if (!f.exists() || f.length() < MAX_FILE_BYTES) return
        val dir = f.parentFile ?: return
        val oldest = File(dir, "agent_runs.jsonl.$MAX_ARCHIVES")
        if (oldest.exists()) oldest.delete()
        for (i in (MAX_ARCHIVES - 1) downTo 1) {
            val src = File(dir, "agent_runs.jsonl.$i")
            val dst = File(dir, "agent_runs.jsonl.${i + 1}")
            if (src.exists()) src.renameTo(dst)
        }
        f.renameTo(File(dir, "agent_runs.jsonl.1"))
    }

    companion object {
        private const val MAX_FILE_BYTES = 2L * 1024L * 1024L
        private const val MAX_ARCHIVES = 3
    }
}
