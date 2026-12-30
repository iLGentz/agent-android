package com.aiandroid.agent.ui

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.aiandroid.agent.AgentApp
import com.aiandroid.agent.R
import com.aiandroid.agent.analyzer.AppCrawler
import com.aiandroid.agent.analyzer.AppScanner
import com.aiandroid.agent.core.KillSwitch

class AppAnalyzerActivity : AppCompatActivity() {

    private lateinit var etMaxScreens: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var lvApps: ListView

    private var apps: List<AppScanner.ScannedApp> = emptyList()

    private val logListener: () -> Unit = {
        runOnUiThread {
            tvLog.text = AgentApp.instance.orchestrator.recentLogs()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_analyzer)

        etMaxScreens = findViewById(R.id.etMaxScreens)
        tvStatus = findViewById(R.id.tvAnalyzerStatus)
        tvLog = findViewById(R.id.tvAnalyzerLog)
        lvApps = findViewById(R.id.lvApps)

        findViewById<Button>(R.id.btnRefreshApps).setOnClickListener {
            loadApps()
        }

        findViewById<Button>(R.id.btnStopCrawl).setOnClickListener {
            KillSwitch.trigger("ANALYZER_STOP")
            tvStatus.text = "Arresto crawl richiesto..."
        }

        lvApps.setOnItemClickListener { _, _, position, _ ->
            val app = apps.getOrNull(position) ?: return@setOnItemClickListener
            confirmAndStartCrawl(app)
        }

        loadApps()
    }

    private fun loadApps() {
        val orch = AgentApp.instance.orchestrator
        tvStatus.text = "Scansione app in corso..."
        orch.runAppListScan { scanned ->
            runOnUiThread {
                apps = scanned
                val labels = scanned.map { app ->
                    val badge = when (app.status) {
                        "UP_TO_DATE" -> "[OK]"
                        "UPDATED" -> "[UPDATED]"
                        else -> "[NEW]"
                    }
                    "$badge ${app.appLabel}\n${app.packageName} (v${app.versionCode})"
                }
                lvApps.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
                tvStatus.text = "Trovate ${scanned.size} app. Dir: ${orch.appMapRepo.appMapsDir().absolutePath}"
            }
        }
    }

    private fun confirmAndStartCrawl(app: AppScanner.ScannedApp) {
        val maxScreens = etMaxScreens.text?.toString()?.toIntOrNull()
            ?.coerceIn(AppCrawler.MIN_MAX_SCREENS, AppCrawler.MAX_MAX_SCREENS)
            ?: AppCrawler.DEFAULT_MAX_SCREENS
        etMaxScreens.setText(maxScreens.toString())

        AlertDialog.Builder(this)
            .setTitle("Analizza ${app.appLabel}")
            .setMessage(
                "Avviare la mappatura offline di:\n${app.packageName}\n\n" +
                    "Max schermate: $maxScreens\n" +
                    "Stop-list anti-danno attiva (nessun invio/pagamento/eliminazione, zero testo digitato)."
            )
            .setPositiveButton("Avvia") { _, _ ->
                tvStatus.text = "Crawl attivo su ${app.packageName}..."
                AgentApp.instance.orchestrator.submitAppAnalysis(app.packageName, maxScreens) { res ->
                    runOnUiThread {
                        tvStatus.text = "${res.status}: ${res.packageName} | sch=${res.screensCount} archi=${res.edgesCount} bloccati=${res.blockedCount}\n${res.mapPath}"
                        loadApps()
                    }
                }
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        AgentApp.instance.orchestrator.addLogListener(logListener)
        tvLog.text = AgentApp.instance.orchestrator.recentLogs()
    }

    override fun onStop() {
        AgentApp.instance.orchestrator.removeLogListener(logListener)
        super.onStop()
    }
}
