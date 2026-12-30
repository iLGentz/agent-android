package com.aiandroid.agent.l0

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import com.aiandroid.agent.core.Guardrails
import com.aiandroid.agent.core.PreferredAppsStore
import com.aiandroid.agent.shell.PrivilegedExecutor

/**
 * Livello L0 — System / Root / Intent (priorità massima, salta il Perception Layer).
 * Rispetta la priorità: app esplicita nel comando > app predefinita in PreferredAppsStore > fallback categoria.
 */
class L0SystemRouter(
    private val context: Context,
    private val privileged: PrivilegedExecutor,
    private val preferredApps: PreferredAppsStore,
) {
    data class L0Result(
        val handled: Boolean,
        val ok: Boolean,
        val action: String,
        val detail: String = "",
    )

    private val navPackagesPriority = listOf(
        "com.here.app.maps",
        "app.organicmaps",
        "net.osmand.plus",
        "net.osmand",
        "com.generalmagic.magicearth",
    )

    private val musicPackagesPriority = listOf(
        "com.spotify.music",
    )

    fun tryHandleGoal(rawGoal: String): L0Result {
        val goal = rawGoal.trim()
        val low = goal.lowercase()

        // Guardia negazioni: impedisce a L0 di eseguire comandi negati (preserva "non disturbare")
        val normNoAcc = com.aiandroid.agent.l15.IntentClassifier.normalizeText(goal)
        val isDndPhrase = normNoAcc.contains("non disturbare") || normNoAcc.contains("do not disturb")
        if (!isDndPhrase && NEGATION_GUARD_RE.containsMatchIn(normNoAcc)) {
            return L0Result(handled = false, ok = false, action = "negation_guard")
        }

        // 1. Toggle Wi-Fi (cmd wifi via privileged, fallback Settings UI)
        if (Regex("""\b(accendi|attiva|abilita|enable|turn\s+on)\s+(il\s+)?wi-?fi\b""").containsMatchIn(low)) {
            return toggleWifi(enable = true)
        }
        if (Regex("""\b(spegni|disattiva|disabilita|disable|turn\s+off)\s+(il\s+)?wi-?fi\b""").containsMatchIn(low)) {
            return toggleWifi(enable = false)
        }

        // 2. Toggle Bluetooth
        if (Regex("""\b(accendi|attiva|abilita|enable|turn\s+on)\s+(il\s+)?bluetooth\b""").containsMatchIn(low)) {
            return toggleBluetooth(enable = true)
        }
        if (Regex("""\b(spegni|disattiva|disabilita|disable|turn\s+off)\s+(il\s+)?bluetooth\b""").containsMatchIn(low)) {
            return toggleBluetooth(enable = false)
        }

        // 3. Controlli Media diretti (AudioManager MediaKey — zero privilegi)
        if (Regex("""^(?:metti\s+in\s+pausa|pausa|ferma\s+(?:la\s+)?musica|pause(?:\s+music)?|stop\s+music)$""").matches(low)) {
            return dispatchMediaKey("pause")
        }
        if (Regex("""^(?:riprendi(?:\s+(?:la\s+)?musica)?|premi\s+play|avvia\s+(?:la\s+)?musica|play(?:\s+music)?|resume)$""").matches(low)) {
            return dispatchMediaKey("play")
        }
        if (Regex("""^(?:brano\s+successivo|prossimo\s+brano|canzone\s+successiva|traccia\s+successiva|next(?:\s+track)?|salta\s+brano)$""").matches(low)) {
            return dispatchMediaKey("next")
        }
        if (Regex("""^(?:brano\s+precedente|canzone\s+precedente|traccia\s+precedente|previous(?:\s+track)?|prev)$""").matches(low)) {
            return dispatchMediaKey("prev")
        }
        if (Regex("""^(?:alza|aumenta)\s+(?:il\s+)?volume$""").matches(low)) {
            return adjustMusicVolume(AudioManager.ADJUST_RAISE)
        }
        if (Regex("""^(?:abbassa|diminuisci)\s+(?:il\s+)?volume$""").matches(low)) {
            return adjustMusicVolume(AudioManager.ADJUST_LOWER)
        }
        if (Regex("""^(?:silenzia|muta|mute)\s+(?:il\s+)?volume$""").matches(low)) {
            return adjustMusicVolume(AudioManager.ADJUST_MUTE)
        }

        // 4. Aperture rapide impostazioni di sistema
        val openSettingsMatch = Regex("""^(?:apri|vai\s+a|mostra|open)\s+(?:le\s+)?(?:impostazioni|settings)(?:\s+(?:di\s+|del\s+|della\s+)?(.+))?$""").find(low)
        if (openSettingsMatch != null) {
            val sub = openSettingsMatch.groupValues.getOrNull(1)?.trim().orEmpty()
            val key = mapSettingsKeyword(sub)
            return executeIntentUri("settings:$key")
        }
        if (Regex("""^(?:apri|open)\s+(?:il\s+)?wi-?fi$""").matches(low)) {
            return executeIntentUri("settings:wifi")
        }
        if (Regex("""^(?:apri|open)\s+(?:il\s+)?bluetooth$""").matches(low)) {
            return executeIntentUri("settings:bluetooth")
        }

        // 5. Aperture rapide app target (override esplicito > app predefinita)
        if (Regex("""^(?:apri|lancia|avvia|open)\s+spotify$""").matches(low)) {
            return launchPackage("com.spotify.music")
        }
        if (Regex("""^(?:apri|lancia|avvia|open)\s+(?:musica|music)$""").matches(low)) {
            return executeIntentUri("app:music")
        }
        if (Regex("""^(?:apri|lancia|avvia|open)\s+(?:here+(?:\s*we\s*go)?|organic\s+maps|osmand|magic\s+earth|google\s+maps|waze)$""").matches(low)) {
            val pkg = resolveNavPackage(goal) ?: "com.here.app.maps"
            return launchPackage(pkg)
        }
        if (Regex("""^(?:apri|lancia|avvia|open)\s+(?:navigatore|mappe)$""").matches(low)) {
            return executeIntentUri("app:nav")
        }
        if (Regex("""^(?:apri|lancia|avvia|open)\s+(?:telegram|whatsapp|signal|sms|messaggi)$""").matches(low)) {
            val msgPkg = resolveMessagingPackage(goal)
                ?: return L0Result(
                    handled = true,
                    ok = false,
                    action = "no_default_messaging_app",
                    detail = "Nessuna app Messaggi predefinita: sceglila in 'App predefinite' o specifica l'app (es. su Telegram)",
                )
            return launchPackage(msgPkg)
        }

        // 6. Messaggi: se manca sia app esplicita che predefinita, blocca subito a L0 con messaggio chiaro
        if (Guardrails.isMessageGoal(goal) && !Guardrails.isCallGoal(goal)) {
            if (resolveMessagingPackage(goal) == null) {
                return L0Result(
                    handled = true,
                    ok = false,
                    action = "no_default_messaging_app",
                    detail = "Nessuna app Messaggi predefinita: sceglila in 'App predefinite' o specifica l'app (es. su Telegram)",
                )
            }
            // Se risolta, delega al playbook L1 o a L2 (Orchestrator apre l'app scelta in modalità bozza)
            return L0Result(handled = false, ok = false, action = "none")
        }

        // 7. Navigazione: se l'app risolta è HERE WeGo delega a L1 saved-first (here_wego_navigate);
        // altrimenti apre direttamente geo:0,0?q=... sull'app scelta/esplicita.
        val resolvedNav = resolveNavPackage(goal)
        if (resolvedNav != "com.here.app.maps") {
            val navMatch = Regex(
                """^(?:naviga|portami|vai|indicazioni|fammi\s+arrivare|avvia\s+(?:la\s+)?navigazi\w*)(?:\s+(?:verso|a|alla|allo|al|per|fino\s+a|da))?\s+(.+)$""",
                RegexOption.IGNORE_CASE,
            ).find(goal) ?: Regex("""^(?:navigate|directions)(?:\s+to)?\s+(.+)$""", RegexOption.IGNORE_CASE).find(goal)
            if (navMatch != null) {
                val cleanedDest = cleanNavigationDestination(navMatch.groupValues[1])
                if (cleanedDest.isNotEmpty()) {
                    return launchViewUri("geo:0,0?q=$cleanedDest", targetPackage = resolvedNav)
                }
            }
        }

        return L0Result(handled = false, ok = false, action = "none")
    }

    /**
     * Esegue URI allowlistate (stesse schede della grammatica action.gbnf: nav:, geo:, settings:, media:, app:).
     */
    fun executeIntentUri(uriString: String): L0Result {
        val raw = uriString.trim()
        return when {
            raw.startsWith("nav:") -> {
                val dest = cleanNavigationDestination(raw.removePrefix("nav:"))
                if (dest.isEmpty()) L0Result(handled = true, ok = false, action = "nav_empty", detail = raw)
                else launchGeoUri("geo:0,0?q=$dest")
            }
            raw.startsWith("geo:") -> launchGeoUri(raw)
            raw.startsWith("settings:") -> openSettingsScreen(raw.removePrefix("settings:"))
            raw.startsWith("media:") -> dispatchMediaKey(raw.removePrefix("media:"))
            raw.startsWith("app:") -> launchAppAlias(raw.removePrefix("app:"))
            else -> L0Result(handled = true, ok = false, action = "intent_denied", detail = "URI non allowlistata: $raw")
        }
    }

    fun launchPackage(packageName: String): L0Result {
        val check = Guardrails.checkPackageAndWindow(packageName)
        if (!check.allowed) {
            return L0Result(handled = true, ok = false, action = "guardrail_blocked", detail = check.reason)
        }
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(intent)
                L0Result(handled = true, ok = true, action = "launch_package", detail = packageName)
            }.getOrElse {
                L0Result(handled = true, ok = false, action = "launch_package_err", detail = it.message ?: "err")
            }
        }
        // Fallback via privileged shell `monkey` solo se package consentito
        val res = privileged.exec("monkey -p $packageName -c android.intent.category.LAUNCHER 1")
        return L0Result(handled = true, ok = res.exitCode == 0, action = "launch_package_shell", detail = "${res.backend}:${res.exitCode}")
    }

    fun launchComponent(componentFlattened: String): L0Result {
        val comp = ComponentName.unflattenFromString(componentFlattened)
            ?: return L0Result(handled = true, ok = false, action = "bad_component", detail = componentFlattened)
        val check = Guardrails.checkPackageAndWindow(comp.packageName, comp.className)
        if (!check.allowed) {
            return L0Result(handled = true, ok = false, action = "guardrail_blocked", detail = check.reason)
        }
        val intent = Intent().apply {
            component = comp
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            L0Result(handled = true, ok = true, action = "launch_component", detail = componentFlattened)
        }.getOrElse {
            L0Result(handled = true, ok = false, action = "launch_component_err", detail = it.message ?: "err")
        }
    }

    fun launchViewUri(uriString: String, targetPackage: String? = null): L0Result {
        if (!targetPackage.isNullOrBlank()) {
            val check = Guardrails.checkPackageAndWindow(targetPackage)
            if (!check.allowed) {
                return L0Result(handled = true, ok = false, action = "guardrail_blocked", detail = check.reason)
            }
        }
        val safeUri = encodeGeoQueryIfNeeded(uriString)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank() && isPackageInstalled(targetPackage)) {
                setPackage(targetPackage)
            }
        }
        return runCatching {
            context.startActivity(intent)
            L0Result(handled = true, ok = true, action = "view_uri", detail = "$safeUri pkg=${intent.`package` ?: "default"}")
        }.getOrElse {
            L0Result(handled = true, ok = false, action = "view_uri_err", detail = it.message ?: "err")
        }
    }

    fun resolveNavPackage(goalHint: String = ""): String? {
        if (goalHint.isNotBlank()) {
            val exp = PreferredAppsStore.detectExplicitAppInGoal(goalHint, ::isPackageInstalled)
            if (exp != null && exp.first == PreferredAppsStore.AppCategory.NAV && isPackageInstalled(exp.second)) {
                return exp.second
            }
        }
        preferredApps.getPackage(PreferredAppsStore.AppCategory.NAV)?.let { pref ->
            if (isPackageInstalled(pref)) return pref
        }
        return navPackagesPriority.firstOrNull { isPackageInstalled(it) }
    }

    fun resolveMusicPackage(goalHint: String = ""): String? {
        if (goalHint.isNotBlank()) {
            val exp = PreferredAppsStore.detectExplicitAppInGoal(goalHint, ::isPackageInstalled)
            if (exp != null && exp.first == PreferredAppsStore.AppCategory.MUSIC && isPackageInstalled(exp.second)) {
                return exp.second
            }
        }
        preferredApps.getPackage(PreferredAppsStore.AppCategory.MUSIC)?.let { pref ->
            if (isPackageInstalled(pref)) return pref
        }
        return musicPackagesPriority.firstOrNull { isPackageInstalled(it) }
    }

    fun resolveMessagingPackage(goalHint: String = ""): String? {
        if (goalHint.isNotBlank()) {
            val exp = PreferredAppsStore.detectExplicitAppInGoal(goalHint, ::isPackageInstalled)
            if (exp != null && exp.first == PreferredAppsStore.AppCategory.MESSAGING && isPackageInstalled(exp.second)) {
                return exp.second
            }
        }
        preferredApps.getPackage(PreferredAppsStore.AppCategory.MESSAGING)?.let { pref ->
            if (isPackageInstalled(pref)) return pref
        }
        return null
    }

    private fun launchGeoUri(rawGeo: String): L0Result {
        val navPkg = resolveNavPackage()
        return launchViewUri(rawGeo, targetPackage = navPkg)
    }

    private fun encodeGeoQueryIfNeeded(uri: String): String {
        if (!uri.startsWith("geo:")) return uri
        val qIdx = uri.indexOf("?q=")
        if (qIdx < 0) return uri
        val prefix = uri.substring(0, qIdx + 3)
        val query = uri.substring(qIdx + 3)
        // Se contiene già %20 non ri-codificare
        val encoded = if (query.contains('%')) query else Uri.encode(query)
        return prefix + encoded
    }

    private fun openSettingsScreen(key: String): L0Result {
        val action = when (key.lowercase().trim()) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "location", "posizione", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "sound", "suono", "audio", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "display", "schermo", "luminosita" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery", "batteria" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "airplane", "aereo" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "dnd", "non disturbare" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "apps", "app" -> Settings.ACTION_APPLICATION_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            L0Result(handled = true, ok = true, action = "settings_intent", detail = action)
        }.getOrElse {
            L0Result(handled = true, ok = false, action = "settings_intent_err", detail = it.message ?: "err")
        }
    }

    private fun launchAppAlias(alias: String): L0Result {
        return when (alias.lowercase().trim()) {
            "music" -> {
                val pkg = resolveMusicPackage() ?: return L0Result(
                    handled = true,
                    ok = false,
                    action = "no_default_music_app",
                    detail = "Nessuna app Musica predefinita o installata",
                )
                launchPackage(pkg)
            }
            "nav" -> {
                val pkg = resolveNavPackage() ?: return L0Result(
                    handled = true,
                    ok = false,
                    action = "no_default_nav_app",
                    detail = "Nessuna app Navigazione predefinita o installata",
                )
                launchPackage(pkg)
            }
            "messaging" -> {
                val pkg = resolveMessagingPackage() ?: return L0Result(
                    handled = true,
                    ok = false,
                    action = "no_default_messaging_app",
                    detail = "Nessuna app Messaggi predefinita: sceglila in 'App predefinite' o specifica l'app (es. su Telegram)",
                )
                launchPackage(pkg)
            }
            "settings" -> openSettingsScreen("main")
            else -> L0Result(handled = true, ok = false, action = "unknown_app_alias", detail = alias)
        }
    }

    fun dispatchMediaKey(key: String): L0Result {
        val keyCode = when (key.lowercase().trim()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return L0Result(handled = true, ok = false, action = "unknown_media_key", detail = key)
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return L0Result(handled = true, ok = false, action = "no_audio_manager")
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now + 10, KeyEvent.ACTION_UP, keyCode, 0))
        return L0Result(handled = true, ok = true, action = "media_key", detail = key)
    }

    fun adjustVolumeByName(dir: String): L0Result = when (dir.lowercase().trim()) {
        "up" -> adjustMusicVolume(AudioManager.ADJUST_RAISE)
        "down" -> adjustMusicVolume(AudioManager.ADJUST_LOWER)
        "mute" -> adjustMusicVolume(AudioManager.ADJUST_MUTE)
        else -> L0Result(handled = true, ok = false, action = "unknown_volume_dir", detail = dir)
    }

    private fun adjustMusicVolume(direction: Int): L0Result {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return L0Result(handled = true, ok = false, action = "no_audio_manager")
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        return L0Result(handled = true, ok = true, action = "volume_adjust", detail = "dir=$direction")
    }

    fun toggleWifi(enable: Boolean): L0Result {
        val arg = if (enable) "enabled" else "disabled"
        val res = privileged.exec("cmd wifi set-wifi-enabled $arg")
        if (res.exitCode == 0) {
            return L0Result(handled = true, ok = true, action = "l0_wifi_$arg", detail = "via ${res.backend}")
        }
        // Fallback non privilegiato: apre pannello Wi-Fi
        val fb = openSettingsScreen("wifi")
        return L0Result(
            handled = true,
            ok = fb.ok,
            action = "l0_wifi_settings_fallback",
            detail = "shell=${res.output}; opened=${fb.detail}",
        )
    }

    fun toggleBluetooth(enable: Boolean): L0Result {
        val cmd = if (enable) "cmd bluetooth_manager enable" else "cmd bluetooth_manager disable"
        val res = privileged.exec(cmd)
        if (res.exitCode == 0) {
            return L0Result(handled = true, ok = true, action = "l0_bt_${if (enable) "on" else "off"}", detail = "via ${res.backend}")
        }
        val fb = openSettingsScreen("bluetooth")
        return L0Result(
            handled = true,
            ok = fb.ok,
            action = "l0_bt_settings_fallback",
            detail = "shell=${res.output}; opened=${fb.detail}",
        )
    }

    private fun mapSettingsKeyword(sub: String): String = when {
        sub.contains("wi-fi") || sub.contains("wifi") -> "wifi"
        sub.contains("bluetooth") -> "bluetooth"
        sub.contains("posizion") || sub.contains("gps") || sub.contains("location") -> "location"
        sub.contains("suon") || sub.contains("audio") || sub.contains("volume") || sub.contains("sound") -> "sound"
        sub.contains("scherm") || sub.contains("display") || sub.contains("luminos") -> "display"
        sub.contains("batter") -> "battery"
        sub.contains("aere") || sub.contains("airplane") -> "airplane"
        sub.contains("app") -> "apps"
        else -> "main"
    }

    fun isPackageInstalled(pkg: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    companion object {
        private val NEGATION_GUARD_RE = Regex("""\b(non|smetti|evita|annulla|senza|do\s+not|dont|cancel)\b""")

        fun cleanNavigationDestination(raw: String): String = raw
            .replace(
                Regex(
                    """\s+(?:usando|con|su|da|via|in)\s+(?:here+\s*we\s*go|here|organic\s*maps|osmand|magic\s*earth|google\s*maps|waze|mappe|navigatore)\s*$""",
                    RegexOption.IGNORE_CASE,
                ),
                "",
            )
            .trim()
    }
}
