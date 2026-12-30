package com.aiandroid.agent.l15

import com.aiandroid.agent.core.PreferredAppsStore
import com.aiandroid.agent.l0.L0SystemRouter
import java.text.Normalizer
import java.util.Locale
import kotlin.math.min

/**
 * Estrattore di slot deterministico/fuzzy prudente per L1.5.
 *
 * Regola di sicurezza sui token corti (evita corruzione indirizzi come "via"<->"vai", "alba"<->"alla", "fano"<->"fino"):
 * - match esatto (`d=0`) per parole target con lunghezza < 5
 * - `levenshtein <= 1` solo per target di lunghezza 5..6 (es. "avvuia" -> "avvia")
 * - `levenshtein <= 2` solo per target di lunghezza >= 7 (es. "navigaziome" -> "navigazione")
 */
object SlotExtractor {

    data class ExtractedSlots(
        val slots: Map<String, String>,
        val valid: Boolean,
        val reason: String = "OK",
    )

    private val NAV_VERBS = setOf(
        "avvia", "naviga", "navigazione", "portami", "vai", "raggiungi", "raggiungere",
        "indicazioni", "stradali", "fammi", "arrivare", "strada", "percorso", "calcola",
        "traccia", "devo", "andare", "vorrei", "viaggia", "viaggio", "viaggiare",
        "guida", "guidami", "accompagnami", "navigate", "directions", "start",
        "navigation", "take", "me", "drive", "go",
    )
    private val NAV_DEST_PREPS = setOf(
        "verso", "a", "al", "alla", "allo", "ai", "alle", "per", "fino", "da", "in", "to",
    )
    private val NAV_TOPONYM_PREFIXES = setOf(
        "via", "piazza", "corso", "viale", "largo", "vicolo", "strada",
        "stazione", "aeroporto", "ospedale", "piazzale", "lungomare",
    )
    private val STOP_WORDS_ONLY = setOf(
        "a", "al", "alla", "allo", "di", "da", "del", "della", "il", "lo", "la", "le", "i", "gli", "un", "una", "verso", "per", "in", "su",
    )

    private val MUSIC_VERBS = setOf(
        "metti", "riproduci", "ascolta", "fammi", "ascoltare", "sentire", "suona",
        "cerca", "play", "listen", "to", "search", "put", "on",
    )
    private val MUSIC_FILLERS = setOf(
        "una", "un", "la", "il", "lo", "l", "i", "gli", "le", "qualcosa",
        "di", "dei", "degli", "delle", "del", "della", "dello",
        "canzone", "brano", "musica", "album", "playlist", "some",
    )
    private val NON_MUSIC_OBJECTS = setOf(
        "timer", "sveglia", "allarme", "promemoria", "cronometro", "silenzioso",
        "vibrazione", "aereo", "torcia", "hotspot", "wifi", "bluetooth", "muto", "pausa", "stop",
    )
    private val MUSIC_CONTEXT_WORDS = setOf(
        "canzone", "brano", "musica", "album", "playlist", "spotify", "spotifi", "vlc",
    )
    private val MSG_VERBS = setOf(
        "scrivi", "manda", "invia", "prepara", "rispondi", "send", "write", "draft", "text", "message",
    )
    private val MSG_NOUNS = setOf(
        "messaggio", "sms", "testo", "bozza", "risposta", "whatsapp", "telegram", "message",
    )
    private val MSG_ARTICLES = setOf("un", "una", "an", "il", "la")
    private val MSG_PREPS = setOf("a", "per", "to")

    private fun stripOuterQuotes(s: String): String =
        s.trim().trim('"', '\'', '«', '»', '“', '”').trim()

    private val ENABLE_VERBS = setOf("accendi", "attiva", "abilita", "metti", "enable", "turn", "on")
    private val DISABLE_VERBS = setOf("spegni", "spengi", "disattiva", "disabilita", "togli", "stacca", "disable", "off")

    private val PAUSE_WORDS = setOf("pausa", "ferma", "stoppa", "interrompi", "pause", "stop")
    private val PLAY_WORDS = setOf("riprendi", "play", "continua", "resume", "partire", "avvia")
    private val NEXT_WORDS = setOf("successivo", "successiva", "prossimo", "prossima", "salta", "cambia", "dopo", "next", "skip")
    private val PREV_WORDS = setOf("precedente", "prima", "previous", "prev")

    private val VOL_UP_WORDS = setOf("alza", "alzami", "aumenta", "su", "alto", "massimo", "up", "increase")
    private val VOL_DOWN_WORDS = setOf("abbassa", "abbassami", "diminuisci", "giu", "basso", "cala", "riduci", "down", "lower", "decrease")
    private val VOL_MUTE_WORDS = setOf("silenzia", "muta", "muto", "togli", "azzera", "mute")

    private val APP_SUFFIX_RE = Regex(
        """\s+(?:usando|con|su|da|via|in|on)\s+(?:here+\s*we\s*go|here|organic\s*maps?|osmand|magic\s*earth|google\s*maps|waze|spotify|spotifi|vlc|youtube\s*music|telegram|telegrma|whatsapp|signal|sms|mappe|navigatore)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in a.indices) {
            cur[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                cur[j + 1] = min(min(cur[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    fun fuzzyMatchesKeyword(token: String, target: String): Boolean {
        if (token == target) return true
        val tLen = target.length
        if (tLen < 5) return false
        val maxDist = if (tLen <= 6) 1 else 2
        if (kotlin.math.abs(token.length - tLen) > maxDist) return false
        return levenshtein(token, target) <= maxDist
    }

    private fun fuzzyInSet(token: String, vocab: Set<String>): Boolean =
        vocab.any { fuzzyMatchesKeyword(token, it) }

    private fun normalizeToken(raw: String): String {
        val nfd = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        for (i in nfd.indices) {
            val ch = nfd[i]
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt() && ch.isLetterOrDigit()) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun extract(
        intent: String,
        rawGoal: String,
        installedCheck: (String) -> Boolean = { false },
    ): ExtractedSlots = when (intent) {
        "NAVIGATE" -> extractNavigate(rawGoal, installedCheck)
        "APP_OPEN" -> extractAppOpen(rawGoal, installedCheck)
        "SETTINGS_OPEN" -> extractSettingsOpen(rawGoal)
        "SETTINGS_TOGGLE" -> extractSettingsToggle(rawGoal)
        "MEDIA_CTRL" -> extractMediaCtrl(rawGoal)
        "VOLUME_CTRL" -> extractVolumeCtrl(rawGoal)
        "MUSIC_PLAY" -> extractMusicPlay(rawGoal, installedCheck)
        "MSG_DRAFT" -> extractMsgDraft(rawGoal, installedCheck)
        else -> ExtractedSlots(emptyMap(), valid = false, reason = "UNSUPPORTED_INTENT:$intent")
    }

    private fun extractNavigate(rawGoal: String, installedCheck: (String) -> Boolean): ExtractedSlots {
        val slots = LinkedHashMap<String, String>()
        val explicit = PreferredAppsStore.detectExplicitAppInGoal(rawGoal, installedCheck)
        if (explicit != null && explicit.first == PreferredAppsStore.AppCategory.NAV) {
            slots["app_override"] = explicit.second
        }

        val cleaned = L0SystemRouter.cleanNavigationDestination(rawGoal)
            .replace(Regex("""\s+(?:usando|con|su|da|via|in)\s+(?:here+\s*we\s*go|here|organic\s*maps?|osmand|magic\s*earth|google\s*maps|waze|mappe|navigatore)\s*$""", RegexOption.IGNORE_CASE), "")
            .trim()

        val rawWords = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        var i = 0
        var sawVerb = false
        while (i < rawWords.size) {
            val tok = normalizeToken(rawWords[i])
            if (tok.isEmpty()) {
                i++
                continue
            }
            // Stop immediato su prefisso toponomastico (via, piazza, corso, viale, ecc.)
            if (tok in NAV_TOPONYM_PREFIXES) break

            // Preposizione esatta dopo un verbo -> consuma (incl. "fino a") e FERMA subito
            if (sawVerb && tok in NAV_DEST_PREPS) {
                if (tok == "fino" && i + 1 < rawWords.size && normalizeToken(rawWords[i + 1]) == "a") {
                    i += 2
                } else {
                    i++
                }
                break
            }

            // Verbo (exact per <5, fuzzy sicuro solo per >=5)
            if (fuzzyInSet(tok, NAV_VERBS)) {
                sawVerb = true
                i++
                continue
            }

            // Articolo esatto tra verbi (es. "avvia la navigazione verso Parma", "avvia un viaggio verso casa")
            if (sawVerb && tok in setOf("la", "il", "lo", "l", "un", "una")) {
                i++
                continue
            }

            break
        }

        val dest = stripOuterQuotes(rawWords.drop(i).joinToString(" "))
        val destTokens = dest.split(Regex("\\s+")).map(::normalizeToken).filter { it.isNotEmpty() }
        if (dest.length < 2 || destTokens.isEmpty() || destTokens.all { it in STOP_WORDS_ONLY }) {
            return ExtractedSlots(slots, valid = false, reason = "EMPTY_OR_STOPWORD_DEST")
        }
        slots["dest"] = dest
        return ExtractedSlots(slots, valid = true)
    }

    private fun extractAppOpen(rawGoal: String, installedCheck: (String) -> Boolean): ExtractedSlots {
        val slots = LinkedHashMap<String, String>()
        val norm = IntentClassifier.normalizeText(rawGoal)
        val explicit = PreferredAppsStore.detectExplicitAppInGoal(rawGoal, installedCheck)
        if (explicit != null) {
            slots["category"] = explicit.first.key
            slots["package"] = explicit.second
            return ExtractedSlots(slots, valid = true)
        }
        val alias = when {
            Regex("""\b(navigatore|mapp[ae])\b""").containsMatchIn(norm) -> "nav"
            Regex("""\b(musica|lettore|music)\b""").containsMatchIn(norm) -> "music"
            Regex("""\b(messagg?i|sms|messaging)\b""").containsMatchIn(norm) -> "messaging"
            else -> ""
        }
        if (alias.isEmpty()) {
            return ExtractedSlots(slots, valid = false, reason = "UNKNOWN_APP_ALIAS")
        }
        slots["app_alias"] = alias
        return ExtractedSlots(slots, valid = true)
    }

    private fun extractSettingsOpen(rawGoal: String): ExtractedSlots {
        val norm = IntentClassifier.normalizeText(rawGoal)
        val key = when {
            norm.contains("wifi") || norm.contains("wi fi") || norm.contains("rete") -> "wifi"
            norm.contains("bluetooth") || norm.contains("blutooth") -> "bluetooth"
            norm.contains("posizion") || norm.contains("gps") || norm.contains("location") -> "location"
            norm.contains("suon") || norm.contains("audio") || norm.contains("volume") || norm.contains("sound") -> "sound"
            norm.contains("scherm") || norm.contains("display") || norm.contains("luminosit") -> "display"
            norm.contains("batter") || norm.contains("baterri") -> "battery"
            norm.contains("aere") || norm.contains("airplane") -> "airplane"
            norm.contains("non disturbare") || norm.contains("dnd") -> "dnd"
            norm.contains("applicazion") || Regex("""\bapp\b""").containsMatchIn(norm) -> "apps"
            else -> "main"
        }
        return ExtractedSlots(mapOf("settings_key" to key), valid = true)
    }

    private fun extractSettingsToggle(rawGoal: String): ExtractedSlots {
        val norm = IntentClassifier.normalizeText(rawGoal)
        val tokens = norm.split(' ').filter { it.isNotEmpty() }

        val target = when {
            norm.contains("wi fi") || tokens.any { it == "wifi" || fuzzyMatchesKeyword(it, "wifi") } -> "wifi"
            tokens.any { fuzzyMatchesKeyword(it, "bluetooth") || fuzzyMatchesKeyword(it, "blutooth") } -> "bluetooth"
            else -> ""
        }
        if (target.isEmpty()) {
            return ExtractedSlots(emptyMap(), valid = false, reason = "MISSING_TOGGLE_TARGET")
        }

        val hasDisable = tokens.any { fuzzyInSet(it, DISABLE_VERBS) } || Regex("""\bturn\s+off\b""").containsMatchIn(norm)
        val hasEnable = !hasDisable && (tokens.any { fuzzyInSet(it, ENABLE_VERBS) } || Regex("""\bturn\s+on\b""").containsMatchIn(norm))
        if (!hasEnable && !hasDisable) {
            return ExtractedSlots(emptyMap(), valid = false, reason = "MISSING_TOGGLE_STATE")
        }

        return ExtractedSlots(
            mapOf("target" to target, "enable" to hasEnable.toString()),
            valid = true,
        )
    }

    private fun extractMediaCtrl(rawGoal: String): ExtractedSlots {
        val tokens = IntentClassifier.normalizeText(rawGoal).split(' ').filter { it.isNotEmpty() }
        val key = when {
            tokens.any { fuzzyInSet(it, NEXT_WORDS) } -> "next"
            tokens.any { fuzzyInSet(it, PREV_WORDS) } -> "prev"
            tokens.any { fuzzyInSet(it, PAUSE_WORDS) } -> "pause"
            tokens.any { fuzzyInSet(it, PLAY_WORDS) } -> "play"
            else -> ""
        }
        if (key.isEmpty()) {
            return ExtractedSlots(emptyMap(), valid = false, reason = "UNKNOWN_MEDIA_KEY")
        }
        return ExtractedSlots(mapOf("media_key" to key), valid = true)
    }

    private fun extractVolumeCtrl(rawGoal: String): ExtractedSlots {
        val tokens = IntentClassifier.normalizeText(rawGoal).split(' ').filter { it.isNotEmpty() }
        val dir = when {
            tokens.any { fuzzyInSet(it, VOL_MUTE_WORDS) } -> "mute"
            tokens.any { fuzzyInSet(it, VOL_DOWN_WORDS) } -> "down"
            tokens.any { fuzzyInSet(it, VOL_UP_WORDS) } -> "up"
            else -> ""
        }
        if (dir.isEmpty()) {
            return ExtractedSlots(emptyMap(), valid = false, reason = "UNKNOWN_VOLUME_DIR")
        }
        return ExtractedSlots(mapOf("dir" to dir), valid = true)
    }

    private fun extractMusicPlay(rawGoal: String, installedCheck: (String) -> Boolean): ExtractedSlots {
        val slots = LinkedHashMap<String, String>()
        val explicit = PreferredAppsStore.detectExplicitAppInGoal(rawGoal, installedCheck)
        if (explicit != null && explicit.first == PreferredAppsStore.AppCategory.MUSIC) {
            slots["app_override"] = explicit.second
        }
        val strippedApp = rawGoal.replace(APP_SUFFIX_RE, "").trim()
        val rawWords = strippedApp.split(Regex("\\s+")).filter { it.isNotBlank() }
        var i = 0
        var sawVerb = false
        while (i < rawWords.size) {
            val rawWord = rawWords[i]
            val tok = normalizeToken(rawWord)
            val startsWithQuote = rawWord.isNotEmpty() && rawWord[0] in setOf('"', '\'', '«', '“')
            if (!startsWithQuote && fuzzyInSet(tok, MUSIC_VERBS)) {
                sawVerb = true
                i++
                continue
            }
            if (sawVerb && !startsWithQuote && tok in MUSIC_FILLERS) {
                i++
                continue
            }
            break
        }
        val query = stripOuterQuotes(rawWords.drop(i).joinToString(" "))
        if (query.length < 2) {
            return ExtractedSlots(slots, valid = false, reason = "EMPTY_MUSIC_QUERY")
        }
        val goalNormTokens = IntentClassifier.normalizeText(rawGoal).split(' ').filter { it.isNotEmpty() }
        val queryNormTokens = IntentClassifier.normalizeText(query).split(' ').filter { it.isNotEmpty() }
        val hasMusicContext = goalNormTokens.any { it in MUSIC_CONTEXT_WORDS }
        if (!hasMusicContext && queryNormTokens.any { it in NON_MUSIC_OBJECTS }) {
            return ExtractedSlots(slots, valid = false, reason = "NON_MUSIC_OBJECT")
        }
        slots["query"] = query
        return ExtractedSlots(slots, valid = true)
    }

    private fun extractMsgDraft(rawGoal: String, installedCheck: (String) -> Boolean): ExtractedSlots {
        val slots = LinkedHashMap<String, String>()
        val explicit = PreferredAppsStore.detectExplicitAppInGoal(rawGoal, installedCheck)
        if (explicit != null && explicit.first == PreferredAppsStore.AppCategory.MESSAGING) {
            slots["app_override"] = explicit.second
        }

        // Rimuovi menzione esplicita app nel corpo/prefisso
        val cleaned = rawGoal
            .replace(Regex("""\b(?:su|con|via|in|on)\s+(?:telegr(?:am|ma)|whatsa+p+|signal|sms)\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        val rawWords = cleaned.split(' ').filter { it.isNotBlank() }
        var i = 0
        while (i < rawWords.size) {
            val tok = normalizeToken(rawWords[i])
            if (fuzzyInSet(tok, MSG_VERBS)) {
                i++
                continue
            }
            break
        }
        if (i < rawWords.size && normalizeToken(rawWords[i]) in MSG_ARTICLES) {
            if (i + 1 < rawWords.size && fuzzyInSet(normalizeToken(rawWords[i + 1]), MSG_NOUNS)) {
                i += 2
            }
        } else if (i < rawWords.size && fuzzyInSet(normalizeToken(rawWords[i]), MSG_NOUNS)) {
            i++
        }
        // Gestisci forme come "manda un messaggio telegram a Giacomo"
        if (i < rawWords.size && fuzzyInSet(normalizeToken(rawWords[i]), MSG_NOUNS)) {
            i++
        }

        var hasLeadingPrep = false
        if (i < rawWords.size && normalizeToken(rawWords[i]) in MSG_PREPS) {
            hasLeadingPrep = true
            i++
        }

        val tail = rawWords.drop(i).joinToString(" ").trim()
        if (tail.isEmpty()) {
            return ExtractedSlots(slots, valid = false, reason = "MISSING_MSG_CONTACT")
        }

        val contact: String
        val body: String
        val reversedMatch = if (!hasLeadingPrep) {
            Regex("""^(.+?)\s+(?:a|per|to)\s+([A-Za-zÀ-ÿ0-9_]+)$""", RegexOption.IGNORE_CASE).find(tail)
        } else {
            null
        }
        val splitChe = Regex("""^(.+?)\s+(?:che|:)\s+(.+)$""", RegexOption.IGNORE_CASE).find(tail)
        val splitQuoted = Regex("""^(.+?)\s+["'«“](.+?)["'»”]\s*$""").find(tail)

        when {
            reversedMatch != null -> {
                body = stripOuterQuotes(reversedMatch.groupValues[1])
                contact = reversedMatch.groupValues[2].trim().trimEnd(':', ',')
            }
            splitChe != null -> {
                contact = splitChe.groupValues[1].trim().trimEnd(':', ',')
                body = stripOuterQuotes(splitChe.groupValues[2])
            }
            splitQuoted != null -> {
                contact = splitQuoted.groupValues[1].trim().trimEnd(':', ',')
                body = splitQuoted.groupValues[2].trim()
            }
            else -> {
                val words = tail.split(' ')
                contact = words.firstOrNull().orEmpty().trimEnd(':', ',')
                body = stripOuterQuotes(words.drop(1).joinToString(" "))
            }
        }

        val contactNorm = normalizeToken(contact)
        if (contact.isBlank() || contactNorm.isEmpty() || contactNorm in STOP_WORDS_ONLY) {
            return ExtractedSlots(slots, valid = false, reason = "EMPTY_MSG_CONTACT")
        }
        slots["contact"] = contact
        if (body.isNotEmpty()) slots["body"] = body
        return ExtractedSlots(slots, valid = true)
    }
}
