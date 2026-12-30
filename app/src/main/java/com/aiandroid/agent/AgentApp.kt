package com.aiandroid.agent

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import com.aiandroid.agent.core.AgentOrchestrator
import com.aiandroid.agent.perception.SnapshotRegistry

class AgentApp : Application() {

    lateinit var orchestrator: AgentOrchestrator
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        orchestrator = AgentOrchestrator(this)
        orchestrator.init()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Log.w(TAG, "onTrimMemory level=$level: invalidating snapshots + unloading L2 worker")
            SnapshotRegistry.invalidateAll()
            orchestrator.onLowMemoryPressure()
        }
    }

    companion object {
        private const val TAG = "AgentApp"
        lateinit var instance: AgentApp
            private set
    }
}
