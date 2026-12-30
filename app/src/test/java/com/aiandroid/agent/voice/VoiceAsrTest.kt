package com.aiandroid.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class VoiceAsrTest {

    @Test
    fun parsesValidAndErrorAsrJson() {
        val okJson = """{"ok":true,"text":"Portami a casa.","audio_ms":1860,"load_ms":120,"asr_ms":950,"total_ms":1080,"rss_kb":124000,"hwm_kb":131000}"""
        val res = OfflineAsrEngine.parseAsrJson(okJson)
        assertTrue(res.ok)
        assertEquals("Portami a casa", res.text)
        assertEquals(1860L, res.audioMs)
        assertEquals(950L, res.asrMs)
        assertEquals(124000L, res.rssKb)

        val errJson = """{"ok":false,"error_code":"WAV_ERROR","error":"bad header"}"""
        val err = OfflineAsrEngine.parseAsrJson(errJson)
        assertFalse(err.ok)
        assertEquals("WAV_ERROR", err.errorCode)
    }

    @Test
    fun cleansNoiseMarkersAndTrailingPunctuation() {
        assertEquals("apri Wi-Fi", OfflineAsrEngine.cleanTranscript(" [BLANK_AUDIO] apri   Wi-Fi. "))
        assertEquals("metti \"samurai\"", OfflineAsrEngine.cleanTranscript("(musica) metti \"samurai\"!"))
        assertEquals("", OfflineAsrEngine.cleanTranscript("[SILENCE]"))
        assertEquals("", OfflineAsrEngine.cleanTranscript(" (silenzio)  "))
        assertEquals("Apri i repository di F-Droid", OfflineAsrEngine.cleanTranscript("  Apri   i repository di F-Droid!. "))
        assertEquals("Scrivi a Teresita ciao", OfflineAsrEngine.cleanTranscript("[music] Scrivi a Teresita ciao,,,"))
    }

    @Test
    fun computesRmsAndWritesValidWavHeader() {
        val samples = ShortArray(4) { 1000 }
        assertEquals(1000.0, VoiceRecorder.computeRms(samples, samples.size), 1e-4)

        val tmp = File.createTempFile("voice_hdr_test", ".wav")
        try {
            RandomAccessFile(tmp, "rw").use { raf ->
                raf.write(ByteArray(44 + 320))
                VoiceRecorder.writeWavHeader(raf, 320, 16000)
            }
            val bytes = tmp.readBytes()
            assertEquals("RIFF", String(bytes, 0, 4))
            assertEquals("WAVE", String(bytes, 8, 4))
            assertEquals("fmt ", String(bytes, 12, 4))
            assertEquals("data", String(bytes, 36, 4))
            assertEquals(364, bytes.size)
        } finally {
            tmp.delete()
        }
    }
}
