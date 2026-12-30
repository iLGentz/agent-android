package com.aiandroid.agent.core

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.aiandroid.agent.ui.ConfirmActionActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

/**
 * Ponte sincrono/suspend per richiedere conferma manuale obbligatoria tramite ConfirmActionActivity.
 * Timeout 30s -> default DENY (false). Chiude automaticamente il dialog se scatta il Kill Switch.
 */
object ConfirmationBridge {
    private val appContextRef = AtomicReference<Context?>(null)
    private val pendingRef = AtomicReference<CompletableDeferred<Boolean>?>(null)
    private val dialogActivityRef = AtomicReference<WeakReference<Activity>?>(null)

    fun init(context: Context) {
        appContextRef.set(context.applicationContext)
    }

    fun attachActivity(activity: Activity) {
        dialogActivityRef.set(WeakReference(activity))
    }

    suspend fun requestConfirmation(title: String, message: String, timeoutMs: Long = 30_000L): Boolean {
        val ctx = appContextRef.get() ?: return false
        val deferred = CompletableDeferred<Boolean>()
        pendingRef.getAndSet(deferred)?.complete(false)

        val intent = Intent(ctx, ConfirmActionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ConfirmActionActivity.EXTRA_TITLE, title)
            putExtra(ConfirmActionActivity.EXTRA_MESSAGE, message)
        }
        runCatching { ctx.startActivity(intent) }.onFailure {
            pendingRef.compareAndSet(deferred, null)
            return false
        }

        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        } finally {
            pendingRef.compareAndSet(deferred, null)
            dismissActivityIfOpen()
        }
    }

    fun resolve(approved: Boolean) {
        pendingRef.getAndSet(null)?.complete(approved)
        dismissActivityIfOpen()
    }

    private fun dismissActivityIfOpen() {
        val act = dialogActivityRef.getAndSet(null)?.get() ?: return
        if (!act.isFinishing && !act.isDestroyed) {
            act.runOnUiThread { runCatching { act.finish() } }
        }
    }
}
