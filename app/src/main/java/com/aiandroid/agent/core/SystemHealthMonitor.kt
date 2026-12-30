package com.aiandroid.agent.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File

/**
 * Monitor termico e RAM calibrato su SM-A515F (Exynos 9611):
 * - Zone sysfs reali (0444 leggibili senza root): thermal_zone0=BIG, thermal_zone1=LITTLE, thermal_zone5=battery
 * - Fallback: BatteryManager.EXTRA_TEMPERATURE
 * - RAM gate L2: MemAvailable >= 450 MiB oppure (>= 320 MiB con SwapFree zram0 >= 768 MiB)
 */
class SystemHealthMonitor(private val context: Context) {

    enum class ThermalLevel { NORMAL, THROTTLE_A73_4T, SUSPEND_L2 }

    data class HealthSnapshot(
        val bigCpuTempC: Float?,
        val littleCpuTempC: Float?,
        val batteryTempC: Float?,
        val memTotalMb: Long,
        val memAvailableMb: Long,
        val swapFreeMb: Long,
        val thermalLevel: ThermalLevel,
        val l2MemoryOk: Boolean,
        val recommendedThreads: Int,
        val recommendedCpuMask: String,
    ) {
        fun canRunL2(): Boolean = l2MemoryOk && thermalLevel != ThermalLevel.SUSPEND_L2
    }

    private var cachedZonePaths: Map<String, File>? = null

    fun sample(): HealthSnapshot {
        val zones = resolveThermalZones()
        val bigC = zones["BIG"]?.let { readTempC(it) }
        val littleC = zones["LITTLE"]?.let { readTempC(it) }
        val batC = zones["battery"]?.let { readTempC(it) } ?: readBatteryManagerTempC()

        val mem = readMemInfoKb()
        val totalMb = (mem["MemTotal"] ?: 0L) / 1024L
        val availMb = (mem["MemAvailable"] ?: 0L) / 1024L
        val swapFreeMb = (mem["SwapFree"] ?: 0L) / 1024L

        val thermal = when {
            (bigC != null && bigC >= BIG_SUSPEND_C) || (batC != null && batC >= BAT_SUSPEND_C) -> ThermalLevel.SUSPEND_L2
            (bigC != null && bigC >= BIG_THROTTLE_C) || (batC != null && batC >= BAT_THROTTLE_C) -> ThermalLevel.THROTTLE_A73_4T
            else -> ThermalLevel.NORMAL
        }
        val (threads, mask) = when (thermal) {
            ThermalLevel.NORMAL -> 8 to "0xff"
            ThermalLevel.THROTTLE_A73_4T -> 4 to "0xf0"
            ThermalLevel.SUSPEND_L2 -> 4 to "0xf0"
        }

        return HealthSnapshot(
            bigCpuTempC = bigC,
            littleCpuTempC = littleC,
            batteryTempC = batC,
            memTotalMb = totalMb,
            memAvailableMb = availMb,
            swapFreeMb = swapFreeMb,
            thermalLevel = thermal,
            l2MemoryOk = (availMb >= L2_MIN_MEM_AVAILABLE_MB) ||
                (availMb >= L2_MIN_MEM_WITH_ZRAM_MB && swapFreeMb >= L2_MIN_SWAP_FREE_MB),
            recommendedThreads = threads,
            recommendedCpuMask = mask,
        )
    }

    private fun resolveThermalZones(): Map<String, File> {
        cachedZonePaths?.let { return it }
        val map = HashMap<String, File>()
        val base = File("/sys/class/thermal")
        val dirs = base.listFiles { f -> f.isDirectory && f.name.startsWith("thermal_zone") } ?: emptyArray()
        for (dir in dirs) {
            val typeFile = File(dir, "type")
            val tempFile = File(dir, "temp")
            if (typeFile.canRead() && tempFile.canRead()) {
                val type = runCatching { typeFile.readText().trim() }.getOrNull() ?: continue
                if (type in setOf("BIG", "LITTLE", "battery")) {
                    map[type] = tempFile
                }
            }
        }
        if (map.isNotEmpty()) cachedZonePaths = map
        return map
    }

    private fun readTempC(file: File): Float? = runCatching {
        val raw = file.readText().trim().toFloat()
        if (raw > 200f) raw / 1000f else raw
    }.getOrNull()

    private fun readBatteryManagerTempC(): Float? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths != Int.MIN_VALUE) tenths / 10f else null
    }

    private fun readMemInfoKb(): Map<String, Long> {
        val out = HashMap<String, Long>(4)
        runCatching {
            File("/proc/meminfo").forEachLine { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2) {
                    val key = parts[0].removeSuffix(":")
                    if (key == "MemTotal" || key == "MemAvailable" || key == "SwapFree") {
                        parts[1].toLongOrNull()?.let { out[key] = it }
                    }
                }
            }
        }
        return out
    }

    companion object {
        // Calibrato su SM-A515F (3569 MiB RAM + 1784 MiB zram0): con HERE/Spotify in RAM,
        // MemAvailable scende a 550-750 MiB pur con >1 GiB di zram libera e app cached riclamabili da lmkd.
        const val L2_MIN_MEM_AVAILABLE_MB = 450L
        const val L2_MIN_MEM_WITH_ZRAM_MB = 320L
        const val L2_MIN_SWAP_FREE_MB = 768L
        // Calibrato su SM-A515F: la giunzione BIG sale a 74-82°C nei burst brevi anche con batteria fredda (29°C)
        const val BIG_THROTTLE_C = 78.0f
        const val BIG_SUSPEND_C = 86.0f
        const val BAT_THROTTLE_C = 40.0f
        const val BAT_SUSPEND_C = 43.0f
    }
}
