package com.aiandroid.agent.shell

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.aiandroid.agent.BuildConfig
import com.aiandroid.agent.core.Guardrails
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicReference

/**
 * Client Shizuku 13.1.5 + Facade unificata PrivilegedExecutor (su daemon <-> Shizuku UserService).
 */
class ShizukuShellClient(private val context: Context) {

    private val serviceRef = AtomicReference<IShizukuShellService?>(null)

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(context, ShizukuShellService::class.java)
    )
        .daemon(false)
        .processNameSuffix("agent_shizuku_shell")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                serviceRef.set(IShizukuShellService.Stub.asInterface(binder))
                Log.i(TAG, "ShizukuShellService connected")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceRef.set(null)
            Log.w(TAG, "ShizukuShellService disconnected")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received (uid=${runCatching { Shizuku.getUid() }.getOrDefault(-1)})")
        bindIfReady()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        serviceRef.set(null)
        Log.w(TAG, "Shizuku binder dead")
    }

    fun registerListeners() {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        }
    }

    fun unregisterListeners() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
        }
    }

    fun isBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean = isBinderAlive() &&
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    fun isBound(): Boolean = serviceRef.get()?.asBinder()?.pingBinder() == true

    fun requestPermission(requestCode: Int = 1001) {
        if (isBinderAlive() && !hasPermission()) {
            runCatching { Shizuku.requestPermission(requestCode) }
        }
    }

    fun bindIfReady(): Boolean {
        if (isBound()) return true
        if (!hasPermission()) return false
        return runCatching {
            Shizuku.bindUserService(userServiceArgs, connection)
            true
        }.getOrElse {
            Log.w(TAG, "Shizuku bind failed: ${it.message}")
            false
        }
    }

    fun unbind() {
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        serviceRef.set(null)
    }

    fun exec(command: String, timeoutMs: Int = 4000, skipGuardrail: Boolean = false): PersistentSuDaemon.ShellResult {
        if (!skipGuardrail) {
            val check = Guardrails.validateShellCommand(command)
            if (!check.allowed) {
                return PersistentSuDaemon.ShellResult(-1, "GUARDRAIL_DENIED:${check.reason}", "shizuku")
            }
        }
        val svc = serviceRef.get() ?: return PersistentSuDaemon.ShellResult(-1, "shizuku_not_bound", "shizuku")
        return try {
            val raw = svc.execCommand(command, timeoutMs)
            val nl = raw.indexOf('\n')
            if (raw.startsWith("EXIT:") && nl > 5) {
                val rc = raw.substring(5, nl).trim().toIntOrNull() ?: -1
                val body = raw.substring(nl + 1).trimEnd()
                PersistentSuDaemon.ShellResult(rc, body, "shizuku")
            } else {
                PersistentSuDaemon.ShellResult(-1, raw, "shizuku")
            }
        } catch (e: Exception) {
            serviceRef.set(null)
            PersistentSuDaemon.ShellResult(-1, "shizuku_ipc_error:${e.message}", "shizuku")
        }
    }

    fun dumpUiXml(): PersistentSuDaemon.ShellResult {
        val cmd = "uiautomator dump /data/local/tmp/aiagent_fb.xml >/dev/null 2>&1 && cat /data/local/tmp/aiagent_fb.xml && rm -f /data/local/tmp/aiagent_fb.xml"
        return exec(cmd, timeoutMs = 8000, skipGuardrail = true)
    }

    companion object {
        private const val TAG = "ShizukuShellClient"
    }
}

/**
 * Esecutore privilegiato a degradazione ordinata:
 * 1. Persistent su daemon (se grant Magisk presente)
 * 2. Shizuku UserService (se permesso Shizuku concesso)
 * 3. Nessun privilegio (degrada pulitamente, L0 continua via Android Intent/Media API standard)
 */
class PrivilegedExecutor(context: Context) {

    val suDaemon = PersistentSuDaemon()
    val shizuku = ShizukuShellClient(context.applicationContext)

    fun init() {
        shizuku.registerListeners()
        suDaemon.probe()
        shizuku.bindIfReady()
    }

    fun statusSummary(): String {
        val suStr = if (suDaemon.isAvailable()) "su:OK" else "su:NO"
        val shizStr = when {
            shizuku.isBound() -> "shizuku:BOUND"
            shizuku.hasPermission() -> "shizuku:PERM_OK"
            shizuku.isBinderAlive() -> "shizuku:NO_PERM"
            else -> "shizuku:DOWN"
        }
        return "$suStr | $shizStr"
    }

    fun exec(command: String, timeoutMs: Int = 4000): PersistentSuDaemon.ShellResult {
        val check = Guardrails.validateShellCommand(command)
        if (!check.allowed) {
            return PersistentSuDaemon.ShellResult(-1, "GUARDRAIL_DENIED:${check.reason}", "guardrail")
        }
        if (suDaemon.isAvailable()) {
            return suDaemon.exec(command)
        }
        if (shizuku.isBound()) {
            return shizuku.exec(command, timeoutMs)
        }
        // Tenta bind/probe on-demand una volta
        if (shizuku.bindIfReady() && shizuku.isBound()) {
            return shizuku.exec(command, timeoutMs)
        }
        if (suDaemon.probe()) {
            return suDaemon.exec(command)
        }
        return PersistentSuDaemon.ShellResult(-1, "NO_PRIVILEGED_BACKEND", "none")
    }

    fun dumpUiXmlFallback(): PersistentSuDaemon.ShellResult {
        if (suDaemon.isAvailable()) return suDaemon.dumpUiXml()
        if (shizuku.isBound()) return shizuku.dumpUiXml()
        if (suDaemon.probe()) return suDaemon.dumpUiXml()
        return PersistentSuDaemon.ShellResult(-1, "NO_PRIVILEGED_BACKEND", "none")
    }

    fun close() {
        suDaemon.close()
        shizuku.unregisterListeners()
        shizuku.unbind()
    }
}
