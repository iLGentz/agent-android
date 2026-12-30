package com.aiandroid.agent.l2

import com.aiandroid.agent.perception.SnapshotRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class UdsIpcClientTest {

    @Test
    fun parsesCanonicalInferOkResponse() {
        val raw = JSONObject(
            """
            {"v":1,"req_id":"r-7","snapshot_id":42,"status":"ok","action":"tap","target_id":3,"text":null,"reason_code":"MATCH_GOAL",
             "metrics":{"load_ms":500,"prefill_ms":10115,"decode_ms":3247,"prompt_tokens":154,"gen_tokens":22,"prefix_cache_hit":true,"prefix_cache_source":"disk","domain":"nav","threads":8,"rss_kb":760228,"hwm_kb":770360}}
            """.trimIndent()
        )
        val resp = UdsIpcClient.parseInferResponse(raw, "fallback", 0L)
        assertTrue(resp.ok)
        assertEquals("r-7", resp.reqId)
        assertEquals(42L, resp.snapshotId)
        assertEquals("tap", resp.action)
        assertEquals(3, resp.targetId)
        assertNull(resp.text)
        assertEquals("MATCH_GOAL", resp.reasonCode)
        assertTrue(resp.metrics.prefixCacheHit)
        assertEquals("disk", resp.metrics.prefixCacheSource)
        assertEquals("nav", resp.metrics.domain)
        assertEquals(10115L, resp.metrics.prefillMs)
        assertEquals(8, resp.metrics.threads)
        assertEquals("nav", L2AgentLoop.inferDomainForPackage("com.here.app.maps"))
        assertEquals("music", L2AgentLoop.inferDomainForPackage("com.spotify.music"))
        assertEquals("settings", L2AgentLoop.inferDomainForPackage("com.android.settings"))
        assertEquals("messaging", L2AgentLoop.inferDomainForPackage("org.thunderdog.challegram"))
        assertEquals("messaging", L2AgentLoop.inferDomainForPackage("com.android.messaging"))
        assertEquals("general", L2AgentLoop.inferDomainForPackage("com.example.other"))
    }

    @Test
    fun parsesErrorResponseCodes() {
        val raw = JSONObject(
            """{"v":1,"req_id":"r-8","snapshot_id":43,"status":"error","error_code":"ERR_CANCELLED","message":"Cancelled during prefill"}"""
        )
        val resp = UdsIpcClient.parseInferResponse(raw, "r-8", 43L)
        assertFalse(resp.ok)
        assertEquals("ERR_CANCELLED", resp.errorCode)
        assertEquals("Cancelled during prefill", resp.errorMessage)
    }

    @Test
    fun snapshotRegistryNotifiesListenersOnWindowChange() {
        val fired = AtomicBoolean(false)
        val listener: (Long, String, String) -> Unit = { _, pkg, _ ->
            if (pkg == "com.here.app.maps") fired.set(true)
        }
        SnapshotRegistry.addWindowChangeListener(listener)
        try {
            SnapshotRegistry.onWindowChanged("com.spotify.music", "com.spotify.MainActivity")
            val epochBefore = SnapshotRegistry.currentWindowEpoch()
            // SystemUI, IME e FrameLayout interni non devono invalidare lo snapshot
            SnapshotRegistry.onWindowChanged("com.android.systemui", "android.widget.FrameLayout")
            SnapshotRegistry.onWindowChanged("com.android.inputmethod.latin", "android.inputmethodservice.SoftInputWindow")
            SnapshotRegistry.onWindowChanged("com.spotify.music", "android.widget.FrameLayout")
            assertEquals(epochBefore, SnapshotRegistry.currentWindowEpoch())
            assertFalse(fired.get())

            // Cambio package reale -> notifica e incrementa epoch
            SnapshotRegistry.onWindowChanged("com.here.app.maps", "com.here.app.maps.MainActivity")
            assertTrue(fired.get())
            assertTrue(SnapshotRegistry.currentWindowEpoch() > epochBefore)
        } finally {
            SnapshotRegistry.removeWindowChangeListener(listener)
        }
    }
}
