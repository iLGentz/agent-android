package com.aiandroid.agent.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aiandroid.agent.AgentApp
import com.aiandroid.agent.R
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.tile.AgentTileService
import com.aiandroid.agent.ui.MainActivity

/**
 * ForegroundService leggero (specialUse, Android 16 / API 36) con notifica persistente e bottone STOP.
 */
class AgentForegroundService : Service() {

    private val stateListener: (String, String) -> Unit = { state, detail ->
        updateNotification(state, detail)
        AgentTileService.requestSync(this)
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val notif = buildNotification("IDLE", "Offline Controller attivo")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        AgentApp.instance.orchestrator.addStateListener(stateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_TASK -> {
                KillSwitch.trigger("NOTIFICATION_STOP")
                updateNotification("STOPPED", "Fermato da notifica")
            }
            ACTION_STOP_SERVICE -> {
                KillSwitch.trigger("SERVICE_STOP")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RUN_GOAL -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty()
                if (goal.isNotBlank()) {
                    AgentApp.instance.orchestrator.submitGoal(goal)
                }
            }
            ACTION_LIST_APPS -> {
                AgentApp.instance.orchestrator.runAppListScan()
            }
            ACTION_ANALYZE_APP -> {
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                val maxScreens = intent.getIntExtra(EXTRA_MAX_SCREENS, 12)
                if (pkg.isNotBlank()) {
                    AgentApp.instance.orchestrator.submitAppAnalysis(pkg, maxScreens)
                }
            }
            ACTION_SET_MIC_FGS -> {
                val active = intent.getBooleanExtra(EXTRA_MIC_ACTIVE, false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    val fgsType = if (active && hasMic) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    }
                    val notif = if (active && hasMic) {
                        buildNotification("LISTENING", "Ascolto vocale offline...")
                    } else {
                        buildNotification("IDLE", "Offline Controller attivo")
                    }
                    runCatching { startForeground(NOTIF_ID, notif, fgsType) }
                        .onSuccess { android.util.Log.i("AgentFGS", "startForeground(fgsType=$fgsType, active=$active) OK") }
                        .onFailure { android.util.Log.e("AgentFGS", "startForeground(fgsType=$fgsType, active=$active) FAILED: ${it.message}", it) }
                }
            }
            ACTION_TEST_VOICE_WAV -> {
                val wavPath = intent.getStringExtra(EXTRA_WAV_PATH).orEmpty()
                val dispatch = intent.getBooleanExtra(EXTRA_DISPATCH, false)
                if (wavPath.isNotBlank()) {
                    AgentApp.instance.orchestrator.voiceCoordinator.testTranscribeWav(wavPath, dispatch)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        AgentApp.instance.orchestrator.removeStateListener(stateListener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification(state: String, detail: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(state, detail))
    }

    private fun buildNotification(state: String, detail: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, AgentForegroundService::class.java).apply {
            action = ACTION_STOP_TASK
        }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_agent_tile)
            .setContentTitle("Offline Agent [$state]")
            .setContentText(detail.take(80))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_stop, getString(R.string.action_stop), stopPi)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "offline_agent_ctrl"
        const val NOTIF_ID = 101
        const val ACTION_START = "com.aiandroid.agent.FGS_START"
        const val ACTION_STOP_TASK = "com.aiandroid.agent.FGS_STOP_TASK"
        const val ACTION_STOP_SERVICE = "com.aiandroid.agent.FGS_STOP_SERVICE"
        const val ACTION_RUN_GOAL = "com.aiandroid.agent.FGS_RUN_GOAL"
        const val ACTION_LIST_APPS = "com.aiandroid.agent.FGS_LIST_APPS"
        const val ACTION_ANALYZE_APP = "com.aiandroid.agent.FGS_ANALYZE_APP"
        const val ACTION_SET_MIC_FGS = "com.aiandroid.agent.FGS_SET_MIC"
        const val ACTION_TEST_VOICE_WAV = "com.aiandroid.agent.FGS_TEST_VOICE_WAV"
        const val EXTRA_GOAL = "goal"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_MAX_SCREENS = "max_screens"
        const val EXTRA_MIC_ACTIVE = "mic_active"
        const val EXTRA_WAV_PATH = "wav_path"
        const val EXTRA_DISPATCH = "dispatch"

        fun setMicActive(context: Context, active: Boolean) {
            val i = Intent(context, AgentForegroundService::class.java)
                .setAction(ACTION_SET_MIC_FGS)
                .putExtra(EXTRA_MIC_ACTIVE, active)
            context.startForegroundService(i)
        }

        fun testVoiceWav(context: Context, wavPath: String, dispatch: Boolean) {
            val i = Intent(context, AgentForegroundService::class.java)
                .setAction(ACTION_TEST_VOICE_WAV)
                .putExtra(EXTRA_WAV_PATH, wavPath)
                .putExtra(EXTRA_DISPATCH, dispatch)
            context.startForegroundService(i)
        }

        fun start(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).setAction(ACTION_START)
            context.startForegroundService(i)
        }

        fun runGoal(context: Context, goal: String) {
            val i = Intent(context, AgentForegroundService::class.java)
                .setAction(ACTION_RUN_GOAL)
                .putExtra(EXTRA_GOAL, goal)
            context.startForegroundService(i)
        }

        fun listApps(context: Context) {
            val i = Intent(context, AgentForegroundService::class.java).setAction(ACTION_LIST_APPS)
            context.startForegroundService(i)
        }

        fun analyzeApp(context: Context, pkg: String, maxScreens: Int = 12) {
            val i = Intent(context, AgentForegroundService::class.java)
                .setAction(ACTION_ANALYZE_APP)
                .putExtra(EXTRA_PKG, pkg)
                .putExtra(EXTRA_MAX_SCREENS, maxScreens)
            context.startForegroundService(i)
        }
    }
}
