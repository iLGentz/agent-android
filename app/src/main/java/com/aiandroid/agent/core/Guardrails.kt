package com.aiandroid.agent.core

/**
 * Guardrails di sicurezza, conferma manuale, blocklist e loop detection.
 */
object Guardrails {

    const val MAX_STEPS = 8

    private val BLOCKED_PACKAGE_EXACT = setOf(
        "com.topjohnwu.magisk",
        "io.github.vvb2060.magisk",
        "me.weishu.kernelsu",
        "moe.shizuku.privileged.api",
        "com.android.vending.billing",
        "com.google.android.gms.wallet",
        "com.samsung.android.spay",
        "com.paypal.android.p2pmobile",
        "com.revolut.revolut",
        "com.satispay.customer",
        "de.number26.android",
        "com.nexi.nexipay",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "com.agilebits.onepassword",
        "com.google.android.apps.authenticator2",
    )

    private val BLOCKED_PACKAGE_SUBSTRINGS = listOf(
        "magisk", "kernelsu", "bank", "banca", "intesasanpaolo", "unicredit",
        "postepay", "posteitaliane", "fineco", "mediolanum", "bper",
        "wallet", "billing", "authenticator", "password", "keyguard",
    )

    private val BLOCKED_WINDOW_SUBSTRINGS = listOf(
        "ChooseLock", "ConfirmLock", "Biometric", "Fingerprint",
        "DeviceAdmin", "SecuritySettings", "CredentialStorage",
        "FactoryReset", "MasterClear", "GrantPermissions", "ManageOverlay",
    )

    private val BLOCKED_SHELL_PATTERNS = listOf(
        Regex("""(^|\s)rm(\s|$)"""),
        Regex("""(^|\s)rmdir(\s|$)"""),
        Regex("""(^|\s)dd(\s|$)"""),
        Regex("""(^|\s)mkfs"""),
        Regex("""(^|\s)(reboot|shutdown|poweroff|fastboot)(\s|$)"""),
        Regex("""pm\s+(uninstall|clear|disable|disable-user|hide|revoke|grant)"""),
        Regex("""(^|\s)(magisk|su|iptables|ip6tables|curl|wget|nc|ncat)(\s|$)"""),
        Regex("""chmod\s+777"""),
        Regex("""setprop\s+persist\."""),
        Regex("""[;&|`$]"""),
        Regex(""">\s*/(dev|system|vendor|product|data)/"""),
    )

    private val CALL_GOAL_RE = Regex(
        """\b(chiama|telefona|call)\b|^tel:""",
        RegexOption.IGNORE_CASE,
    )

    private val MESSAGE_GOAL_RE = Regex(
        """\b(invia|manda|scrivi\s+(?:un\s+)?messaggio|messaggio\s+a|scrivi\s+a|sms|whatsapp|telegram|send\s+message)\b|^(smsto:|sms:)""",
        RegexOption.IGNORE_CASE,
    )

    private val SEND_ACTION_LABELS = setOf(
        "invia", "send", "inoltra", "forward",
    )

    private val CALL_ACTION_LABELS = setOf(
        "chiama", "call", "dial",
    )

    data class CheckResult(val allowed: Boolean, val reason: String = "")

    fun checkPackageAndWindow(packageName: String?, windowClass: String? = null): CheckResult {
        val pkg = packageName?.lowercase()?.trim().orEmpty()
        if (pkg.isNotEmpty()) {
            if (pkg in BLOCKED_PACKAGE_EXACT) {
                return CheckResult(false, "BLOCKED_PACKAGE:$pkg")
            }
            for (sub in BLOCKED_PACKAGE_SUBSTRINGS) {
                if (sub in pkg) {
                    return CheckResult(false, "BLOCKED_PACKAGE_MATCH:$pkg($sub)")
                }
            }
        }
        val win = windowClass?.trim().orEmpty()
        if (win.isNotEmpty()) {
            for (sub in BLOCKED_WINDOW_SUBSTRINGS) {
                if (win.contains(sub, ignoreCase = true)) {
                    return CheckResult(false, "BLOCKED_SECURITY_SCREEN:$win")
                }
            }
        }
        return CheckResult(true)
    }

    fun validateShellCommand(command: String): CheckResult {
        val cmd = command.trim()
        if (cmd.isEmpty()) return CheckResult(false, "EMPTY_COMMAND")
        if (cmd.length > 512) return CheckResult(false, "COMMAND_TOO_LONG")
        if ('\n' in cmd || '\r' in cmd) return CheckResult(false, "MULTILINE_SHELL_BLOCKED")
        for (re in BLOCKED_SHELL_PATTERNS) {
            if (re.containsMatchIn(cmd)) {
                return CheckResult(false, "BLOCKED_SHELL_PATTERN:${re.pattern}")
            }
        }
        return CheckResult(true)
    }

    fun isCallGoal(goal: String): Boolean =
        CALL_GOAL_RE.containsMatchIn(goal.trim())

    fun isMessageGoal(goal: String): Boolean =
        MESSAGE_GOAL_RE.containsMatchIn(goal.trim())

    fun isSendButtonLabel(label: String): Boolean =
        label.trim().lowercase() in SEND_ACTION_LABELS

    fun requiresManualConfirmationForGoal(goal: String, messagingDraftOnly: Boolean = false): Boolean {
        if (isCallGoal(goal)) return true
        if (isMessageGoal(goal)) return !messagingDraftOnly
        return false
    }

    fun requiresManualConfirmationForTap(label: String): Boolean {
        val norm = label.trim().lowercase()
        return norm in SEND_ACTION_LABELS || norm in CALL_ACTION_LABELS
    }

    class LoopDetector {
        private val uiHashes = ArrayDeque<String>()
        private val actionPairs = HashMap<String, Int>()
        private var lastHash = ""
        private var consecutiveSameHash = 0

        /**
         * Ritorna motivo di loop se:
         * - stesso uiHash si ripete >= 3 volte di fila, oppure
         * - stessa coppia (actionSignature, uiHash) si ripete >= 2 volte nella sessione.
         */
        fun recordAndCheck(uiHash: String, actionSignature: String): String? {
            if (uiHash.isNotEmpty()) {
                if (uiHash == lastHash) {
                    consecutiveSameHash++
                } else {
                    lastHash = uiHash
                    consecutiveSameHash = 1
                }
                uiHashes.addLast(uiHash)
                if (consecutiveSameHash >= 3) {
                    return "LOOP_SAME_UI_HASH:$uiHash(x$consecutiveSameHash)"
                }
            }
            val pairKey = "$actionSignature@$uiHash"
            val count = (actionPairs[pairKey] ?: 0) + 1
            actionPairs[pairKey] = count
            if (count >= 2) {
                return "LOOP_REPEATED_ACTION:$actionSignature(x$count)"
            }
            return null
        }

        fun reset() {
            uiHashes.clear()
            actionPairs.clear()
            lastHash = ""
            consecutiveSameHash = 0
        }
    }
}
