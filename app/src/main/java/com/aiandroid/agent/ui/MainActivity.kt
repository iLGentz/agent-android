package com.aiandroid.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.aiandroid.agent.AgentApp
import com.aiandroid.agent.R
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.core.PreferredAppsStore
import com.aiandroid.agent.service.AgentForegroundService
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var etGoal: EditText
    private lateinit var btnRun: Button
    private lateinit var cbVoiceOverlay: CheckBox
    private var syncingVoiceCb = false

    private val stateListener: (String, String) -> Unit = { _, _ ->
        runOnUiThread { refreshUi() }
    }
    private val logListener: () -> Unit = {
        runOnUiThread { refreshLogOnly() }
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            AgentApp.instance.orchestrator.privileged.shizuku.bindIfReady()
        }
        runOnUiThread { refreshUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        etGoal = findViewById(R.id.etGoal)
        btnRun = findViewById(R.id.btnRun)

        requestNotificationPermissionIfNeeded()
        AgentForegroundService.start(this)
        Shizuku.addRequestPermissionResultListener(shizukuPermListener)

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        findViewById<Button>(R.id.btnShizuku).setOnClickListener {
            val priv = AgentApp.instance.orchestrator.privileged
            if (!priv.shizuku.hasPermission()) {
                priv.shizuku.requestPermission()
            } else {
                priv.shizuku.bindIfReady()
            }
            refreshUi()
        }

        btnRun.setOnClickListener {
            val goal = etGoal.text?.toString().orEmpty().trim()
            if (goal.isNotEmpty()) {
                AgentForegroundService.runGoal(this, goal)
            }
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            KillSwitch.trigger("UI_STOP_BUTTON")
            refreshUi()
        }

        findViewById<Button>(R.id.btnDumpUi).setOnClickListener {
            val goal = etGoal.text?.toString().orEmpty().trim()
            AgentApp.instance.orchestrator.dumpCurrentUi(goal)
            refreshUi()
        }

        findViewById<Button>(R.id.btnReloadPlaybooks).setOnClickListener {
            val n = AgentApp.instance.orchestrator.playbooks.reload()
            AgentApp.instance.orchestrator.appendLog("Ricaricati $n playbook L1")
            refreshUi()
        }

        findViewById<Button>(R.id.btnPreferredApps).setOnClickListener {
            showPreferredAppsDialog()
        }

        findViewById<Button>(R.id.btnAppAnalyzer).setOnClickListener {
            startActivity(Intent(this, AppAnalyzerActivity::class.java))
        }

        cbVoiceOverlay = findViewById(R.id.cbVoiceOverlay)
        syncVoiceOverlayCheckbox()
        cbVoiceOverlay.setOnCheckedChangeListener { _, isChecked ->
            if (syncingVoiceCb) return@setOnCheckedChangeListener
            if (isChecked) {
                requestMicPermissionIfNeeded()
            }
            getSharedPreferences("voice_overlay_prefs", MODE_PRIVATE)
                .edit().putBoolean("enabled", isChecked).apply()
            AgentAccessibilityService.getInstance()?.setVoiceOverlayEnabled(isChecked)
            refreshUi()
        }

        if (intent?.getBooleanExtra(EXTRA_REQUEST_MIC, false) == true) {
            requestMicPermissionIfNeeded()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMicPermissionIfNeeded()
        }
    }

    private fun showPreferredAppsDialog() {
        val orch = AgentApp.instance.orchestrator
        val store = orch.preferredApps
        val view = layoutInflater.inflate(R.layout.dialog_preferred_apps, null)

        val spNav = view.findViewById<Spinner>(R.id.spNavApp)
        val spMusic = view.findViewById<Spinner>(R.id.spMusicApp)
        val spMessaging = view.findViewById<Spinner>(R.id.spMessagingApp)
        val cbDraft = view.findViewById<CheckBox>(R.id.cbMessagingDraftOnly)

        fun bindSpinner(spinner: Spinner, category: PreferredAppsStore.AppCategory): List<PreferredAppsStore.AppOption> {
            val items = listOf(PreferredAppsStore.AppOption("", "— Non impostata —")) +
                store.discoverInstalledApps(category)
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
            spinner.adapter = adapter
            val savedPkg = store.getPackage(category).orEmpty()
            val idx = items.indexOfFirst { it.packageName == savedPkg }.coerceAtLeast(0)
            spinner.setSelection(idx)
            return items
        }

        val navItems = bindSpinner(spNav, PreferredAppsStore.AppCategory.NAV)
        val musicItems = bindSpinner(spMusic, PreferredAppsStore.AppCategory.MUSIC)
        val msgItems = bindSpinner(spMessaging, PreferredAppsStore.AppCategory.MESSAGING)
        cbDraft.isChecked = store.isMessagingDraftOnly()

        AlertDialog.Builder(this)
            .setTitle("App predefinite")
            .setView(view)
            .setPositiveButton("Salva") { _, _ ->
                store.setPackage(PreferredAppsStore.AppCategory.NAV, navItems[spNav.selectedItemPosition].packageName)
                store.setPackage(PreferredAppsStore.AppCategory.MUSIC, musicItems[spMusic.selectedItemPosition].packageName)
                store.setPackage(PreferredAppsStore.AppCategory.MESSAGING, msgItems[spMessaging.selectedItemPosition].packageName)
                store.setMessagingDraftOnly(cbDraft.isChecked)
                orch.appendLog("Aggiornate ${store.summaryLine()}")
                refreshUi()
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        syncVoiceOverlayCheckbox()
        val orch = AgentApp.instance.orchestrator
        orch.addStateListener(stateListener)
        orch.addLogListener(logListener)
        refreshUi()
    }

    private fun syncVoiceOverlayCheckbox() {
        if (!::cbVoiceOverlay.isInitialized) return
        val enabled = getSharedPreferences("voice_overlay_prefs", MODE_PRIVATE)
            .getBoolean("enabled", true)
        syncingVoiceCb = true
        cbVoiceOverlay.isChecked = enabled
        syncingVoiceCb = false
    }

    override fun onStop() {
        val orch = AgentApp.instance.orchestrator
        orch.removeStateListener(stateListener)
        orch.removeLogListener(logListener)
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        super.onDestroy()
    }

    private fun refreshUi() {
        val orch = AgentApp.instance.orchestrator
        tvStatus.text = orch.statusReport()
        tvLog.text = orch.recentLogs().ifEmpty { "Log pronto." }
        val busy = KillSwitch.isTaskActive()
        btnRun.isEnabled = !busy
        btnRun.text = if (busy) "In esecuzione..." else "Esegui Goal"
    }

    private fun refreshLogOnly() {
        tvLog.text = AgentApp.instance.orchestrator.recentLogs().ifEmpty { "Log pronto." }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1002)
            }
        }
    }

    private fun requestMicPermissionIfNeeded() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1003)
        }
    }

    companion object {
        const val EXTRA_REQUEST_MIC = "request_mic"
    }
}
