package com.aiandroid.agent.l1

import com.aiandroid.agent.perception.UiPruner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaybookAndPrunerTest {

    @Test
    fun parsesBundledSpotifyAndSmartHerePlaybooks() {
        val dir = File("src/main/assets/playbooks")
        val spotifyFile = File(dir, "spotify_search_and_play.json")
        val hereNavFile = File(dir, "here_wego_navigate.json")
        assertTrue("Missing ${spotifyFile.absolutePath}", spotifyFile.exists())
        assertTrue("Missing ${hereNavFile.absolutePath}", hereNavFile.exists())

        val sp = PlaybookParser.parse(spotifyFile.readText(Charsets.UTF_8))
        assertEquals("spotify_search_and_play", sp.id)
        assertFalse(sp.requiresConfirmation)
        assertEquals("view_uri", sp.launch?.type)
        assertEquals(1, sp.steps.size)
        assertTrue(sp.steps[0].selectors.first() is PlaybookSelector.DescOrText)
        assertTrue(sp.steps[0].selectors.last() is PlaybookSelector.RelativeBounds)

        val navPb = PlaybookParser.parse(hereNavFile.readText(Charsets.UTF_8))
        assertEquals("here_wego_navigate", navPb.id)
        assertEquals(120, navPb.priority)
        assertEquals("package", navPb.launch?.type)
        val savedStep = navPb.steps.first { it.id == "tap_saved_shortcut" }
        assertEquals("goto:fallback_geo_search", savedStep.onFail)
        val savedStart = navPb.steps.first { it.id == "tap_start_guidance_saved" }
        assertEquals("done", savedStart.onOk)

        fun matchDest(goal: String): String? {
            for (t in navPb.triggers) {
                val m = t.regex.find(goal) ?: continue
                return m.groupValues[t.slots.getValue("dest")].trim()
            }
            return null
        }

        assertEquals("casa", matchDest("avvia navigaziome verso  casa usando here we go"))
        assertEquals("casa", matchDest("avvia navigazione verso casa usando heree we go"))
        assertEquals("casa", matchDest("avvia la navigazione verso casa con here we go"))
        assertEquals("casa", matchDest("avvia viaggio verso casa"))
        assertEquals("casa", matchDest("viaggia verso casa"))
        assertEquals("casa", matchDest("guidami a casa"))
        assertEquals("casa", matchDest("portami a casa"))
        assertEquals("casa", matchDest("fammi arrivare a casa da here we go"))
        assertEquals("casa di teresa", matchDest("portami a casa di teresa"))
        assertEquals("casa di teresa", matchDest("portami a casa di teresa usando here we go"))
        assertEquals("stazione di Bologna", matchDest("vai alla stazione di Bologna"))
        assertEquals("Piazza Unita Trieste", matchDest("avvia navigazione verso Piazza Unita Trieste usando heree we go"))

        fun matchSpotify(goal: String): String? {
            for (t in sp.triggers) {
                val m = t.regex.find(goal) ?: continue
                return m.groupValues[t.slots.getValue("query")].trim().trim('"', '\'', '«', '»', '“', '”').trim()
            }
            return null
        }

        assertEquals("samurai", matchSpotify("metti \"samurai\""))
        assertEquals("samurai", matchSpotify("riproduci \"samurai\""))
        assertEquals("samurai", matchSpotify("fammi sentire i samurai"))
        assertEquals("Bohemian Rhapsody", matchSpotify("metti Bohemian Rhapsody su Spotify"))
        assertEquals(null, matchSpotify("metti un timer di 5 minuti"))
        assertEquals(null, matchSpotify("metti in pausa"))

        val tgFile = File(dir, "telegram_draft_message.json")
        assertTrue("Missing ${tgFile.absolutePath}", tgFile.exists())
        val tgPb = PlaybookParser.parse(tgFile.readText(Charsets.UTF_8))
        assertEquals("telegram_draft_message", tgPb.id)
        assertFalse(tgPb.requiresConfirmation)
        val draftStep = tgPb.steps.first { it.id == "type_draft_body" }
        assertFalse(draftStep.submitEnter)

        fun matchTg(goal: String): Map<String, String>? {
            for (t in tgPb.triggers) {
                val m = t.regex.find(goal) ?: continue
                return t.slots.mapNotNull { (k, idx) ->
                    val v = m.groupValues.getOrNull(idx)?.trim()?.trim('"', '\'', '«', '»', '“', '”')?.trim()
                    if (v.isNullOrEmpty()) null else k to v
                }.toMap()
            }
            return null
        }

        assertEquals(mapOf("contact" to "teresita", "body" to "test"), matchTg("scrivi a teresita test"))
        assertEquals(mapOf("contact" to "teresita", "body" to "come stai?"), matchTg("scrivi a teresita 'come stai?'"))
        assertEquals(mapOf("contact" to "teresita"), matchTg("scrivi a teresita"))
        assertEquals(mapOf("contact" to "teresita", "body" to "test"), matchTg("scrivi a teresita test su telegram"))
    }

    @Test
    fun fuzzyTokensMatchesSavedShortcutsWithoutFalsePositives() {
        assertTrue(PlaybookEngine.matchesFuzzyTokens("Home", "casa"))
        assertTrue(PlaybookEngine.matchesFuzzyTokens("Casa", "home"))
        assertFalse(PlaybookEngine.matchesFuzzyTokens("Casa Teresa", "casa"))
        assertFalse(PlaybookEngine.matchesFuzzyTokens("Home", "casa di teresa"))
        assertTrue(PlaybookEngine.matchesFuzzyTokens("Casa Teresa", "casa di teresa"))
        assertTrue(PlaybookEngine.matchesFuzzyTokens("Casa di Teresa", "casa teresa"))
        assertTrue(PlaybookEngine.matchesFuzzyTokens("Casa Teresa", "teresa"))
        assertTrue(
            PlaybookEngine.matchesFuzzyTokens(
                "Piazza Unità d'Italia\n27 km\nPasso di Piazza Antonio Fonda Savio, 34121 Trieste, Italy",
                "Piazza Unita Trieste",
            )
        )
    }

    @Test
    fun rendersSlotTemplates() {
        val out = PlaybookEngine.renderTemplate("Cerca {{query}}", mapOf("query" to "Bohemian Rhapsody"))
        assertEquals("Cerca Bohemian Rhapsody", out)
    }

    @Test
    fun prunerNormalizesHashAndExpandsBilingualKeywords() {
        val h1 = UiPruner.computeUiHash("APP com.spotify.music\n[1] ROW \"Track • 01:23\" 50%")
        val h2 = UiPruner.computeUiHash("APP com.spotify.music\n[1] ROW \"Track • 04:56\" 88%")
        assertEquals(h1, h2)

        val cleaned = UiPruner.sanitizeText("\uE123  Test  \"quoted\" \uFFFD text ")
        assertEquals("Test 'quoted' text", cleaned)

        val kws = UiPruner.expandGoalKeywords("Cerca nelle impostazioni di sistema")
        assertTrue("search" in kws)
        assertTrue("settings" in kws)
    }
}
