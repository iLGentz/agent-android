package com.aiandroid.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardrailsTest {

    @Test
    fun blocksMagiskBankingAndSecurityScreens() {
        assertFalse(Guardrails.checkPackageAndWindow("com.topjohnwu.magisk").allowed)
        assertFalse(Guardrails.checkPackageAndWindow("com.intesasanpaolo.mobile").allowed)
        assertFalse(Guardrails.checkPackageAndWindow("com.revolut.revolut").allowed)
        assertFalse(Guardrails.checkPackageAndWindow("com.android.settings", "com.android.settings.password.ChooseLockGeneric").allowed)

        assertTrue(Guardrails.checkPackageAndWindow("com.spotify.music").allowed)
        assertTrue(Guardrails.checkPackageAndWindow("com.here.app.maps").allowed)
        assertTrue(Guardrails.checkPackageAndWindow("com.android.settings", "com.android.settings.Settings").allowed)
    }

    @Test
    fun blocksDestructiveAndInjectedShellCommands() {
        assertFalse(Guardrails.validateShellCommand("rm -rf /sdcard/Download").allowed)
        assertFalse(Guardrails.validateShellCommand("pm uninstall com.spotify.music").allowed)
        assertFalse(Guardrails.validateShellCommand("cmd wifi set-wifi-enabled enabled; rm -f /data/x").allowed)
        assertFalse(Guardrails.validateShellCommand("settings put global airplane_mode_on 1 && reboot").allowed)
        assertFalse(Guardrails.validateShellCommand("curl http://example.com").allowed)

        assertTrue(Guardrails.validateShellCommand("cmd wifi set-wifi-enabled enabled").allowed)
        assertTrue(Guardrails.validateShellCommand("cmd bluetooth_manager enable").allowed)
        assertTrue(Guardrails.validateShellCommand("settings get global airplane_mode_on").allowed)
    }

    @Test
    fun detectsConfirmationRequirementsForSendAndCall() {
        assertTrue(Guardrails.requiresManualConfirmationForGoal("Invia messaggio a Marco su WhatsApp"))
        assertFalse(Guardrails.requiresManualConfirmationForGoal("Scrivi un messaggio a Teresa che arrivo", messagingDraftOnly = true))
        assertTrue(Guardrails.requiresManualConfirmationForGoal("Scrivi un messaggio a Teresa che arrivo", messagingDraftOnly = false))
        assertTrue(Guardrails.requiresManualConfirmationForGoal("Chiama mamma"))
        assertTrue(Guardrails.requiresManualConfirmationForGoal("Chiama Teresa", messagingDraftOnly = true))
        assertTrue(Guardrails.requiresManualConfirmationForGoal("tel:+39123456"))
        assertFalse(Guardrails.requiresManualConfirmationForGoal("Metti Bohemian Rhapsody su Spotify"))
        assertFalse(Guardrails.requiresManualConfirmationForGoal("Naviga verso Milano"))

        assertTrue(Guardrails.isSendButtonLabel("Invia"))
        assertTrue(Guardrails.isSendButtonLabel("Send"))
        assertTrue(Guardrails.isSendButtonLabel("Inoltra"))
        assertFalse(Guardrails.isSendButtonLabel("Chiama"))
        assertTrue(Guardrails.requiresManualConfirmationForTap("Invia"))
        assertTrue(Guardrails.requiresManualConfirmationForTap("Send"))
        assertFalse(Guardrails.requiresManualConfirmationForTap("Search"))
    }

    @Test
    fun detectsExplicitAppOverridesInGoal() {
        val installed = setOf(
            "com.here.app.maps",
            "net.osmand.plus",
            "org.thunderdog.challegram",
            "com.spotify.music",
        )
        val check: (String) -> Boolean = { it in installed }

        assertEquals(
            PreferredAppsStore.AppCategory.NAV to "com.here.app.maps",
            PreferredAppsStore.detectExplicitAppInGoal("Avvia navigazione verso casa usando heree we go", check),
        )
        assertEquals(
            PreferredAppsStore.AppCategory.NAV to "net.osmand.plus",
            PreferredAppsStore.detectExplicitAppInGoal("Portami a Milano con OsmAnd", check),
        )
        assertEquals(
            PreferredAppsStore.AppCategory.MESSAGING to "org.thunderdog.challegram",
            PreferredAppsStore.detectExplicitAppInGoal("Scrivi a Teresa su Telegram", check),
        )
        assertEquals(
            PreferredAppsStore.AppCategory.MUSIC to "com.spotify.music",
            PreferredAppsStore.detectExplicitAppInGoal("Metti Queen su Spotify", check),
        )
        assertEquals(
            PreferredAppsStore.AppCategory.MUSIC to "com.spotify.music",
            PreferredAppsStore.detectExplicitAppInGoal("riprodcuci Queen su spotifi", check),
        )
        assertEquals(
            PreferredAppsStore.AppCategory.MESSAGING to "org.thunderdog.challegram",
            PreferredAppsStore.detectExplicitAppInGoal("manda messagio a Luca su telegrma", check),
        )
        assertNull(PreferredAppsStore.detectExplicitAppInGoal("Portami a casa", check))
    }

    @Test
    fun detectsUiHashAndActionLoops() {
        val ld = Guardrails.LoopDetector()
        assertNull(ld.recordAndCheck("aaaa1111", "tap:1"))
        assertNull(ld.recordAndCheck("aaaa1111", "tap:2"))
        // 3rd consecutive identical uiHash triggers loop
        assertNotNull(ld.recordAndCheck("aaaa1111", "tap:3"))

        ld.reset()
        assertNull(ld.recordAndCheck("h1", "tap:1"))
        assertNull(ld.recordAndCheck("h2", "tap:2"))
        // Repeating same action on same uiHash triggers loop on 2nd occurrence
        assertNotNull(ld.recordAndCheck("h1", "tap:1"))
    }
}
