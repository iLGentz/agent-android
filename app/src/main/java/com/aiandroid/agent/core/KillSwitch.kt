package com.aiandroid.agent.core

import kotlinx.coroutines.Job
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Kill Switch centralizzato condiviso tra notifica persistente (Stop), Quick Settings Tile,
 * combo tasti hardware (Volume Up+Down / long-press Volume Down) e UI principale.
 */
object KillSwitch {
    private val active = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val lastReason = AtomicReference("")
    private val currentJob = AtomicReference<Job?>(null)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun beginTask(job: Job) {
        stopped.set(false)
        lastReason.set("")
        currentJob.set(job)
        active.set(true)
    }

    fun endTask() {
        active.set(false)
        currentJob.set(null)
    }

    fun isTaskActive(): Boolean = active.get()

    fun isStopped(): Boolean = stopped.get()

    fun lastStopReason(): String = lastReason.get()

    fun trigger(reason: String) {
        stopped.set(true)
        lastReason.set(reason)
        active.set(false)
        currentJob.getAndSet(null)?.cancel()
        for (l in listeners) {
            runCatching { l(reason) }
        }
    }

    fun reset() {
        stopped.set(false)
        lastReason.set("")
    }

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }
}
