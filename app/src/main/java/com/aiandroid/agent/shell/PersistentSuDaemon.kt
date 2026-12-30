package com.aiandroid.agent.shell

import android.util.Log
import com.aiandroid.agent.core.Guardrails
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Demone `su` persistente (evita fork ripetuti per ogni comando L0).
 * Gestisce in modo pulito l'eventuale mancato grant Magisk Superuser senza crashare Process 1.
 */
class PersistentSuDaemon {

    data class ShellResult(val exitCode: Int, val output: String, val backend: String)

    private val lock = ReentrantLock()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    @Volatile
    private var available: Boolean = false

    fun isAvailable(): Boolean = available && process?.isAlive == true

    fun probe(): Boolean = lock.withLock {
        if (isAvailable()) return true
        val res = execInternal("id", skipGuardrail = true)
        available = res.exitCode == 0 && res.output.contains("uid=0")
        if (!available) {
            closeLocked()
            Log.w(TAG, "su daemon unavailable: rc=${res.exitCode} out=${res.output.take(120)}")
        } else {
            Log.i(TAG, "Persistent su daemon ready: ${res.output.trim()}")
        }
        return available
    }

    fun exec(command: String): ShellResult = lock.withLock {
        val check = Guardrails.validateShellCommand(command)
        if (!check.allowed) {
            return ShellResult(-1, "GUARDRAIL_DENIED:${check.reason}", "su")
        }
        execInternal(command, skipGuardrail = false)
    }

    /**
     * Metodo hardcoded sicuro per fallback `uiautomator dump` senza esporre operatori shell arbitrari.
     */
    fun dumpUiXml(): ShellResult = lock.withLock {
        val cmd = "uiautomator dump /data/local/tmp/aiagent_fb.xml >/dev/null 2>&1 && cat /data/local/tmp/aiagent_fb.xml && rm -f /data/local/tmp/aiagent_fb.xml"
        execInternal(cmd, skipGuardrail = true)
    }

    private fun execInternal(command: String, skipGuardrail: Boolean): ShellResult {
        if (!skipGuardrail) {
            val check = Guardrails.validateShellCommand(command)
            if (!check.allowed) return ShellResult(-1, "GUARDRAIL_DENIED:${check.reason}", "su")
        }
        return try {
            ensureStartedLocked()
            val w = writer ?: return ShellResult(-1, "su_not_started", "su")
            val r = reader ?: return ShellResult(-1, "su_not_started", "su")

            val marker = "__AIAGENT_DONE_${UUID.randomUUID().toString().replace("-", "")}__"
            w.write(command)
            w.write("\necho $marker$?\n")
            w.flush()

            val sb = StringBuilder()
            var exitCode = -1
            while (true) {
                val line = r.readLine() ?: break
                val idx = line.indexOf(marker)
                if (idx >= 0) {
                    if (idx > 0) sb.append(line.substring(0, idx))
                    exitCode = line.substring(idx + marker.length).trim().toIntOrNull() ?: 0
                    break
                }
                sb.append(line).append('\n')
            }
            ShellResult(exitCode, sb.toString().trimEnd(), "su")
        } catch (e: Exception) {
            closeLocked()
            available = false
            ShellResult(-1, "su_error:${e.message}", "su")
        }
    }

    private fun ensureStartedLocked() {
        if (process?.isAlive == true && writer != null && reader != null) return
        closeLocked()
        val suBin = listOf("/product/bin/su", "/system/bin/su", "/sbin/su", "su")
            .firstOrNull { it == "su" || File(it).canExecute() } ?: "su"
        val pb = ProcessBuilder(suBin).redirectErrorStream(true)
        val p = pb.start()
        process = p
        writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
        reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
    }

    fun close() = lock.withLock {
        closeLocked()
        available = false
    }

    private fun closeLocked() {
        runCatching { writer?.write("exit\n"); writer?.flush() }
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching { process?.destroy() }
        writer = null
        reader = null
        process = null
    }

    companion object {
        private const val TAG = "PersistentSuDaemon"
    }
}
