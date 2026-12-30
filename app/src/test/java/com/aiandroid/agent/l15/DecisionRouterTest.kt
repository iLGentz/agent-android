package com.aiandroid.agent.l15

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class DecisionRouterTest {

    @Test
    fun goldenVectorsMatchPythonExactly() {
        val modelFile = File("src/main/assets/models/decision_router_v1.json")
        val goldenFile = File("src/test/resources/l15/golden_vectors.json")
        assertTrue("Missing ${modelFile.absolutePath}", modelFile.exists())
        assertTrue("Missing ${goldenFile.absolutePath}", goldenFile.exists())

        val bundle = DecisionModelParser.parse(modelFile.readText(Charsets.UTF_8))
        val goldenRoot = JSONObject(goldenFile.readText(Charsets.UTF_8))
        val vectors = goldenRoot.getJSONArray("vectors")
        assertTrue("Expected >= 25 golden vectors", vectors.length() >= 25)

        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val text = v.getString("text")
            val res = IntentClassifier.classify(bundle, text)

            assertEquals("norm mismatch for '$text'", v.getString("norm"), res.norm)
            assertEquals("top1 mismatch for '$text'", v.getString("expected_top1_label"), res.top1Label)
            assertEquals("finalLabel mismatch for '$text'", v.getString("expected_final_label"), res.finalLabel)
            assertEquals("accepted mismatch for '$text'", v.getBoolean("expected_accepted"), res.accepted)
            assertEquals("negation mismatch for '$text'", v.getBoolean("expected_negation_blocked"), res.negationBlocked)

            val expProbs = v.getJSONArray("expected_probs")
            assertEquals(expProbs.length(), res.probs.size)
            for (c in 0 until expProbs.length()) {
                val diff = abs(res.probs[c] - expProbs.getDouble(c))
                assertTrue(
                    "prob drift for '$text' class=${bundle.labels[c]}: kt=${res.probs[c]} py=${expProbs.getDouble(c)} diff=$diff",
                    diff < 1e-4,
                )
            }
        }
    }

    @Test
    fun slotExtractorPreservesShortAddressWordsAndExtractsAllIntents() {
        val installed = setOf(
            "com.here.app.maps",
            "com.spotify.music",
            "org.thunderdog.challegram",
        )
        val check: (String) -> Boolean = { it in installed }

        val viaRoma = SlotExtractor.extract("NAVIGATE", "portami a via Roma 10", check)
        assertTrue(viaRoma.valid)
        assertEquals("via Roma 10", viaRoma.slots["dest"])

        val alba = SlotExtractor.extract("NAVIGATE", "portami a Alba", check)
        assertTrue(alba.valid)
        assertEquals("Alba", alba.slots["dest"])

        val fano = SlotExtractor.extract("NAVIGATE", "portami a Fano", check)
        assertTrue(fano.valid)
        assertEquals("Fano", fano.slots["dest"])

        val bari = SlotExtractor.extract("NAVIGATE", "vai a Bari", check)
        assertTrue(bari.valid)
        assertEquals("Bari", bari.slots["dest"])

        val teresa = SlotExtractor.extract("NAVIGATE", "avvuia navigazione verso casa di teresa", check)
        assertTrue(teresa.valid)
        assertEquals("casa di teresa", teresa.slots["dest"])

        val homeHere = SlotExtractor.extract("NAVIGATE", "avvia navigaziome verso casa usando heree we go", check)
        assertTrue(homeHere.valid)
        assertEquals("casa", homeHere.slots["dest"])
        assertEquals("com.here.app.maps", homeHere.slots["app_override"])

        val emptyNav = SlotExtractor.extract("NAVIGATE", "avvia navigazione verso", check)
        assertFalse(emptyNav.valid)

        val music = SlotExtractor.extract("MUSIC_PLAY", "metti Bohemian Rhapsody su Spotify", check)
        assertTrue(music.valid)
        assertEquals("Bohemian Rhapsody", music.slots["query"])
        assertEquals("com.spotify.music", music.slots["app_override"])

        val btOff = SlotExtractor.extract("SETTINGS_TOGGLE", "spegnii bluetooth", check)
        assertTrue(btOff.valid)
        assertEquals("bluetooth", btOff.slots["target"])
        assertEquals("false", btOff.slots["enable"])

        val msg = SlotExtractor.extract("MSG_DRAFT", "scrivi un messaggio a Teresa che arrivo", check)
        assertTrue(msg.valid)
        assertEquals("Teresa", msg.slots["contact"])
        assertEquals("arrivo", msg.slots["body"])

        val viaggia = SlotExtractor.extract("NAVIGATE", "viaggia verso casa", check)
        assertTrue(viaggia.valid)
        assertEquals("casa", viaggia.slots["dest"])

        val avviaViaggio = SlotExtractor.extract("NAVIGATE", "avvia viaggio verso casa", check)
        assertTrue(avviaViaggio.valid)
        assertEquals("casa", avviaViaggio.slots["dest"])

        val mettiSamurai = SlotExtractor.extract("MUSIC_PLAY", "metti \"samurai\"", check)
        assertTrue(mettiSamurai.valid)
        assertEquals("samurai", mettiSamurai.slots["query"])

        val riproduciSamurai = SlotExtractor.extract("MUSIC_PLAY", "riproduci \"samurai\"", check)
        assertTrue(riproduciSamurai.valid)
        assertEquals("samurai", riproduciSamurai.slots["query"])

        val fammiSentire = SlotExtractor.extract("MUSIC_PLAY", "fammi sentire i samurai", check)
        assertTrue(fammiSentire.valid)
        assertEquals("samurai", fammiSentire.slots["query"])

        val timerInvalid = SlotExtractor.extract("MUSIC_PLAY", "metti un timer di 5 minuti", check)
        assertFalse(timerInvalid.valid)

        val dcrivi = SlotExtractor.extract("MSG_DRAFT", "dcrivi a teresita ti amo", check)
        assertTrue(dcrivi.valid)
        assertEquals("teresita", dcrivi.slots["contact"])
        assertEquals("ti amo", dcrivi.slots["body"])

        val msgRev = SlotExtractor.extract("MSG_DRAFT", "scrivi ti amo a teresita su telegram", check)
        assertTrue(msgRev.valid)
        assertEquals("teresita", msgRev.slots["contact"])
        assertEquals("ti amo", msgRev.slots["body"])
        assertEquals("org.thunderdog.challegram", msgRev.slots["app_override"])

        val msgQuoted = SlotExtractor.extract("MSG_DRAFT", "scrivi a teresita \"come stai?\"", check)
        assertTrue(msgQuoted.valid)
        assertEquals("teresita", msgQuoted.slots["contact"])
        assertEquals("come stai?", msgQuoted.slots["body"])

        // Fuzzy guard: parole corte non devono mai matchare fuzzy
        assertFalse(SlotExtractor.fuzzyMatchesKeyword("via", "vai"))
        assertFalse(SlotExtractor.fuzzyMatchesKeyword("alba", "alla"))
        assertFalse(SlotExtractor.fuzzyMatchesKeyword("fano", "fino"))
        assertTrue(SlotExtractor.fuzzyMatchesKeyword("avvuia", "avvia"))
        assertTrue(SlotExtractor.fuzzyMatchesKeyword("navigaziome", "navigazione"))
    }
}
