package com.aiandroid.agent.analyzer

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppAnalyzerTest {

    @Test
    fun antiDamageStopListBlocksSensitiveNodesAndAllowsSafeOnes() {
        assertNotNull(AppCrawler.checkAntiDamageNode("Invia", "", ""))
        assertNotNull(AppCrawler.checkAntiDamageNode("Delete account", "", ""))
        assertNotNull(AppCrawler.checkAntiDamageNode("Paga ora", "", ""))
        assertNotNull(AppCrawler.checkAntiDamageNode("Log out", "", ""))
        assertNotNull(AppCrawler.checkAntiDamageNode("Allow", "", ""))
        assertNotNull(AppCrawler.checkAntiDamageNode("Cancella dati", "", ""))
        assertNotNull(AppCrawler.checkAntiDamageNode("", "", "com.example:id/btnDeleteItem"))
        assertNotNull(AppCrawler.checkAntiDamageNode("secret", "", "", password = true))

        assertNull(AppCrawler.checkAntiDamageNode("Search", "", "com.example:id/search_bar"))
        assertNull(AppCrawler.checkAntiDamageNode("Home", "", "com.example:id/tab_home"))
        assertNull(AppCrawler.checkAntiDamageNode("Categories", "", "com.example:id/nav_categories"))
        assertNull(AppCrawler.checkAntiDamageNode("Settings", "", "com.example:id/settings"))
        // Nessun falso positivo su sottostringa ("locally" contiene "call")
        assertNull(AppCrawler.checkAntiDamageNode("Stored locally", "", ""))
    }

    @Test
    fun computesAppIndexStatusCorrectly() {
        assertEquals("NEW", AppScanner.computeAppStatus(100L, 1000L, null, null))
        assertEquals("UP_TO_DATE", AppScanner.computeAppStatus(100L, 1000L, 100L, 1000L))
        assertEquals("UPDATED", AppScanner.computeAppStatus(101L, 1000L, 100L, 1000L))
        assertEquals("UPDATED", AppScanner.computeAppStatus(100L, 2000L, 100L, 1000L))
    }

    @Test
    fun normalizesBoundsRelWithinUnitInterval() {
        val b = AppCrawler.normalizeBoundsRel(-20, 240, 1120, 1200, 1080, 2400)
        assertEquals(0.0, b[0], 1e-4)
        assertEquals(0.1, b[1], 1e-4)
        assertEquals(1.0, b[2], 1e-4)
        assertEquals(0.5, b[3], 1e-4)
    }

    @Test
    fun buildsValidAppMapJsonEnvelope() {
        val obj = JSONObject().apply {
            put("schema_version", 1)
            put("package_name", "org.fdroid.fdroid")
            put("app_label", "F-Droid")
            put("version_code", 1020000L)
            put("last_update_time", 1700000000000L)
            put("captured_at", AppMapRepository.isoUtcNow())
            put("screen_size", JSONArray(listOf(1080, 2400)))
            put("l0_capabilities", AppScanner.L0Capabilities(listOf(".views.main.MainActivity"), emptyList(), listOf("android.intent.action.VIEW")).toJson())
            put("screens", JSONObject())
            put("edges", JSONArray())
            put("blocked_nodes", JSONArray())
            put("notes", JSONArray())
        }
        assertEquals(1, obj.getInt("schema_version"))
        assertTrue(obj.getString("captured_at").endsWith("Z"))
        assertEquals(2, obj.getJSONArray("screen_size").length())
    }
}
