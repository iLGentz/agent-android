package com.aiandroid.agent.shell

import android.content.Context
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService (Shizuku 13.x) eseguito nel processo privilegiato gestito da shizuku_server.
 * Su SM-A515F shizuku_server gira con privilegi elevati, consentendo L0 e uiautomator dump senza Magisk su.
 */
class ShizukuShellService : IShizukuShellService.Stub {

    constructor() : super()
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun execCommand(command: String, timeoutMs: Int): String {
        val safeTimeout = timeoutMs.coerceIn(500, 15000).toLong()
        return try {
            val pb = ProcessBuilder("sh", "-c", command).redirectErrorStream(true)
            val proc = pb.start()
            val finished = proc.waitFor(safeTimeout, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return "EXIT:124\nTIMEOUT"
            }
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            "EXIT:${proc.exitValue()}\n$out"
        } catch (e: Exception) {
            "EXIT:-1\n${e.message ?: "exec_failed"}"
        }
    }
}
