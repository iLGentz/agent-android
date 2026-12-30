package com.aiandroid.agent.l2

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader

/**
 * Client NDJSON su Unix Domain Socket pathname (`AF_UNIX` `LocalSocketAddress.Namespace.FILESYSTEM`).
 * Non richiede `android.permission.INTERNET`.
 */
class UdsIpcClient(private val socketPath: String) {

    data class InferMetrics(
        val loadMs: Long = 0,
        val prefillMs: Long = 0,
        val decodeMs: Long = 0,
        val promptTokens: Int = 0,
        val genTokens: Int = 0,
        val prefixCacheHit: Boolean = false,
        val prefixCacheSource: String = "none",
        val domain: String = "general",
        val threads: Int = 0,
        val rssKb: Long = 0,
        val hwmKb: Long = 0,
    )

    data class InferResponse(
        val ok: Boolean,
        val reqId: String,
        val snapshotId: Long,
        val action: String = "",
        val targetId: Int? = null,
        val text: String? = null,
        val reasonCode: String = "",
        val errorCode: String = "",
        val errorMessage: String = "",
        val metrics: InferMetrics = InferMetrics(),
        val rawJson: String = "",
    )

    data class HealthResponse(
        val ok: Boolean,
        val state: String = "down",
        val modelId: String = "",
        val idleSec: Long = 0,
        val rssKb: Long = 0,
        val hwmKb: Long = 0,
        val memAvailKb: Long = 0,
    )

    fun health(timeoutMs: Int = 2000): HealthResponse {
        val req = JSONObject().apply {
            put("v", 1)
            put("op", "health")
            put("req_id", "h-${System.currentTimeMillis()}")
        }
        val resp = runCatching { sendAndReceive(req, timeoutMs) }.getOrNull()
            ?: return HealthResponse(ok = false, state = "down")
        if (resp.optString("status") != "ok") {
            return HealthResponse(ok = false, state = "error")
        }
        return HealthResponse(
            ok = true,
            state = resp.optString("state", "unknown"),
            modelId = resp.optString("model_id", ""),
            idleSec = resp.optLong("idle_sec", 0),
            rssKb = resp.optLong("rss_kb", 0),
            hwmKb = resp.optLong("hwm_kb", 0),
            memAvailKb = resp.optLong("mem_avail_kb", 0),
        )
    }

    fun infer(
        reqId: String,
        snapshotId: Long,
        mode: String,
        goal: String,
        uiTree: String,
        history: List<JSONObject>,
        threads: Int,
        cpuMask: String,
        timeoutMs: Int,
        domain: String = "",
    ): InferResponse {
        val histArr = JSONArray()
        for (h in history.takeLast(2)) histArr.put(h)

        val req = JSONObject().apply {
            put("v", 1)
            put("op", "infer")
            put("req_id", reqId)
            put("snapshot_id", snapshotId)
            put("mode", mode)
            if (domain.isNotEmpty()) put("domain", domain)
            put("goal", goal)
            put("ui_tree", uiTree)
            put("history", histArr)
            put("threads", threads)
            put("cpu_mask", cpuMask)
            put("timeout_ms", timeoutMs)
        }

        // Socket timeout leggermente più alto di timeoutMs (include eventuale cold load ~14s)
        val socketTimeout = (timeoutMs + 25_000).coerceAtMost(75_000)
        val resp = sendAndReceive(req, socketTimeout)
        return parseInferResponse(resp, reqId, snapshotId)
    }

    fun cancel(targetReqId: String, timeoutMs: Int = 2000): Boolean {
        val req = JSONObject().apply {
            put("v", 1)
            put("op", "cancel")
            put("req_id", "c-${System.currentTimeMillis()}")
            put("target_req_id", targetReqId)
        }
        return runCatching {
            val resp = sendAndReceive(req, timeoutMs)
            resp.optString("status") == "ok" && resp.optBoolean("cancelled", false)
        }.getOrDefault(false)
    }

    fun unload(timeoutMs: Int = 5000): Boolean {
        val req = JSONObject().apply {
            put("v", 1)
            put("op", "unload")
            put("req_id", "u-${System.currentTimeMillis()}")
        }
        return runCatching {
            val resp = sendAndReceive(req, timeoutMs)
            resp.optString("status") == "ok"
        }.getOrDefault(false)
    }

    fun shutdown(timeoutMs: Int = 2000): Boolean {
        val req = JSONObject().apply {
            put("v", 1)
            put("op", "shutdown")
            put("req_id", "s-${System.currentTimeMillis()}")
        }
        return runCatching {
            val resp = sendAndReceive(req, timeoutMs)
            resp.optString("status") == "ok"
        }.getOrDefault(false)
    }

    @Throws(IOException::class)
    private fun sendAndReceive(req: JSONObject, soTimeoutMs: Int): JSONObject {
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = soTimeoutMs

            val payload = (req.toString() + "\n").toByteArray(Charsets.UTF_8)
            socket.outputStream.write(payload)
            socket.outputStream.flush()

            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val line = reader.readLine()
                ?: throw IOException("EOF from Native Worker (process killed or crashed)")
            return JSONObject(line)
        } finally {
            runCatching { socket.close() }
        }
    }

    companion object {
        fun parseInferResponse(resp: JSONObject, fallbackReqId: String, fallbackSnapId: Long): InferResponse {
            val reqId = resp.optString("req_id", fallbackReqId)
            val snapId = resp.optLong("snapshot_id", fallbackSnapId)
            val raw = resp.toString()
            if (resp.optString("status") != "ok") {
                return InferResponse(
                    ok = false,
                    reqId = reqId,
                    snapshotId = snapId,
                    errorCode = resp.optString("error_code", "ERR_UNKNOWN"),
                    errorMessage = resp.optString("message", ""),
                    rawJson = raw,
                )
            }
            val m = resp.optJSONObject("metrics")
            val metrics = if (m != null) {
                InferMetrics(
                    loadMs = m.optLong("load_ms", 0),
                    prefillMs = m.optLong("prefill_ms", 0),
                    decodeMs = m.optLong("decode_ms", 0),
                    promptTokens = m.optInt("prompt_tokens", 0),
                    genTokens = m.optInt("gen_tokens", 0),
                    prefixCacheHit = m.optBoolean("prefix_cache_hit", false),
                    prefixCacheSource = m.optString("prefix_cache_source", "none"),
                    domain = m.optString("domain", "general"),
                    threads = m.optInt("threads", 0),
                    rssKb = m.optLong("rss_kb", 0),
                    hwmKb = m.optLong("hwm_kb", 0),
                )
            } else {
                InferMetrics()
            }
            val targetId = if (resp.has("target_id") && !resp.isNull("target_id")) resp.optInt("target_id") else null
            val text = if (resp.has("text") && !resp.isNull("text")) resp.optString("text") else null
            return InferResponse(
                ok = true,
                reqId = reqId,
                snapshotId = snapId,
                action = resp.optString("action", ""),
                targetId = targetId,
                text = text,
                reasonCode = resp.optString("reason_code", ""),
                metrics = metrics,
                rawJson = raw,
            )
        }
    }
}
