package com.aiandroid.agent.perception

import android.graphics.Rect
import android.util.Xml
import android.view.accessibility.AccessibilityNodeInfo
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Pruner deterministico v1.1 (specs/ui_tree_format.md) calibrato per Exynos 9611 / SM-A515F:
 * - Target L2: <= 1024 B UTF-8, max 24 nodi interattivi con Goal-Aware Priority Ranking bilingue IT<->EN.
 * - Supporta sia AccessibilityNodeInfo (primaria) sia dump XML uiautomator (fallback).
 */
object UiPruner {

    const val DEFAULT_MAX_BYTES_L2 = 1024
    const val DEFAULT_MAX_NODES_L2 = 24
    const val DEFAULT_MAX_CONTEXT_L2 = 6
    private const val MAX_LABEL_CHARS = 64
    private const val MAX_OPAQUE_MARKERS = 2
    private const val OPAQUE_MIN_COVERAGE = 0.35
    private const val OPAQUE_MAX_INTERACTIVE_CHILDREN = 2
    private const val READING_BAND_PX = 24

    private val BOUNDS_RE = Regex("""^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$""")
    private val TIME_RE = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
    private val PCT_RE = Regex("""\b\d{1,3}%""")
    private val WS_RE = Regex("""\s+""")
    private val PUA_RE = Regex("""[\uE000-\uF8FF\uFFFD]""")
    private val WORD_RE = Regex("""[a-zA-Z0-9\u00C0-\u024F]{2,}""")

    private val STOPWORDS = setOf(
        "il", "lo", "la", "le", "gli", "un", "una", "di", "da", "in", "su",
        "con", "per", "tra", "fra", "del", "della", "delle", "dei", "nel",
        "nella", "nelle", "nei", "al", "alla", "alle", "the", "to", "on", "of",
    )

    private val BILINGUAL_SYNONYMS: Map<String, List<String>> = mapOf(
        "cerca" to listOf("search", "find", "query", "ricerca"),
        "ricerca" to listOf("search", "find", "query", "cerca"),
        "search" to listOf("cerca", "ricerca", "find"),
        "riproduci" to listOf("play", "resume", "start"),
        "avvia" to listOf("play", "start", "launch", "open"),
        "suona" to listOf("play", "music"),
        "musica" to listOf("music", "play", "track", "song", "audio"),
        "brano" to listOf("track", "song", "play"),
        "traccia" to listOf("track", "song", "play"),
        "pausa" to listOf("pause", "stop", "play"),
        "ferma" to listOf("pause", "stop"),
        "impostazioni" to listOf("settings", "preferences", "options", "config"),
        "sistema" to listOf("system", "settings"),
        "indietro" to listOf("back", "navigate", "up"),
        "libreria" to listOf("library", "saved", "favorites"),
        "preferiti" to listOf("liked", "favorites", "library"),
        "naviga" to listOf("navigate", "directions", "route", "search", "start", "where"),
        "portami" to listOf("navigate", "directions", "route", "search", "where"),
        "mappa" to listOf("map", "search", "directions"),
        "wifi" to listOf("wi-fi", "wifi", "network", "internet"),
        "bluetooth" to listOf("bluetooth", "connected", "devices"),
        "volume" to listOf("volume", "sound", "audio", "mute", "unmute"),
        "suono" to listOf("sound", "audio", "volume"),
        "luminosita" to listOf("brightness", "display", "screen"),
        "schermo" to listOf("display", "screen", "brightness"),
        "batteria" to listOf("battery", "power"),
        "aereo" to listOf("airplane", "flight"),
        "invia" to listOf("send", "submit"),
        "chiama" to listOf("call", "dial", "phone"),
        "chiudi" to listOf("close", "dismiss", "cancel"),
        "cancella" to listOf("clear", "delete", "remove"),
        "apri" to listOf("open", "tab", "launch"),
        "scheda" to listOf("tab"),
    )

    private val GLOBAL_CONTROL_HINTS = listOf(
        "search", "cerca", "play", "pause", "tab", "back", "navigate",
        "settings", "submit", "send", "next", "prev", "close", "clear",
        "start", "directions", "where", "switch", "toggle",
    )

    private val EDITABLE_CLASSES = listOf(
        "EditText", "AutoCompleteTextView", "SearchAutoComplete", "MultiAutoCompleteTextView"
    )
    private val SCROLLABLE_CLASSES = listOf(
        "RecyclerView", "ListView", "ScrollView", "NestedScrollView",
        "HorizontalScrollView", "ViewPager", "ViewPager2", "GridView"
    )
    private val BUTTON_CLASSES = listOf(
        "Button", "ImageButton", "FloatingActionButton", "MaterialButton",
        "AppCompatButton", "AppCompatImageButton"
    )
    private val SWITCH_CLASSES = listOf("Switch", "SwitchCompat", "MaterialSwitch", "ToggleButton")
    private val CHECK_CLASSES = listOf(
        "CheckBox", "CheckedTextView", "RadioButton", "AppCompatCheckBox", "AppCompatRadioButton"
    )
    private val CONTAINER_CLASSES = setOf(
        "ViewGroup", "LinearLayout", "FrameLayout", "RelativeLayout",
        "ConstraintLayout", "CardView", "MaterialCardView", "CoordinatorLayout", "TableRow"
    )

    private data class CandidateNode(
        val interactive: Boolean,
        val role: String,
        val label: String,
        val shortResId: String,
        val rawResId: String,
        val className: String,
        val flags: List<String>,
        val bounds: Rect,
        val enabled: Boolean,
        val clickable: Boolean,
        val editable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val scrollable: Boolean,
        val handle: AccessibilityNodeInfo?,
        var score: Int = 0,
    )

    fun fromAccessibilityRoot(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        windowTitle: String = "",
        goal: String = "",
        maxBytes: Int = DEFAULT_MAX_BYTES_L2,
        maxNodes: Int = DEFAULT_MAX_NODES_L2,
    ): UiSnapshot {
        val rawRoot = convertAccessibilityTree(root, parent = null, indexInParent = 0, depth = 0)
        return buildSnapshot(
            rawRoots = listOf(rawRoot),
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            windowTitle = windowTitle,
            goal = goal,
            maxBytes = maxBytes,
            maxNodes = maxNodes,
            source = UiSnapshot.Source.ACCESSIBILITY,
        )
    }

    fun fromUiAutomatorXml(
        xmlContent: String,
        screenWidth: Int,
        screenHeight: Int,
        goal: String = "",
        maxBytes: Int = DEFAULT_MAX_BYTES_L2,
        maxNodes: Int = DEFAULT_MAX_NODES_L2,
    ): UiSnapshot {
        val roots = parseUiAutomatorXml(xmlContent)
        return buildSnapshot(
            rawRoots = roots,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            windowTitle = "",
            goal = goal,
            maxBytes = maxBytes,
            maxNodes = maxNodes,
            source = UiSnapshot.Source.UIAUTOMATOR_FALLBACK,
        )
    }

    private fun convertAccessibilityTree(
        node: AccessibilityNodeInfo,
        parent: RawUiNode?,
        indexInParent: Int,
        depth: Int,
    ): RawUiNode {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val cls = node.className?.toString() ?: ""
        val editable = node.isEditable || isEditableClass(cls)
        val raw = RawUiNode(
            packageName = node.packageName?.toString() ?: "",
            className = cls,
            text = node.text?.toString() ?: "",
            contentDesc = node.contentDescription?.toString() ?: "",
            resourceId = node.viewIdResourceName ?: "",
            bounds = bounds,
            visibleToUser = node.isVisibleToUser,
            enabled = node.isEnabled,
            clickable = node.isClickable,
            longClickable = node.isLongClickable,
            checkable = node.isCheckable,
            checked = node.isChecked,
            selected = node.isSelected,
            scrollable = node.isScrollable,
            editable = editable,
            password = node.isPassword,
            parent = parent,
            indexInParent = indexInParent,
            handle = node,
        )
        if (depth < 40) {
            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                raw.children.add(convertAccessibilityTree(child, raw, i, depth + 1))
            }
        }
        return raw
    }

    fun parseUiAutomatorXml(xmlContent: String): List<RawUiNode> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xmlContent))

        val roots = mutableListOf<RawUiNode>()
        val stack = ArrayDeque<RawUiNode>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "node") {
                        val parent = stack.lastOrNull()
                        val cls = parser.getAttributeValue(null, "class") ?: ""
                        val bounds = parseBounds(parser.getAttributeValue(null, "bounds")) ?: Rect()
                        val raw = RawUiNode(
                            packageName = parser.getAttributeValue(null, "package") ?: "",
                            className = cls,
                            text = parser.getAttributeValue(null, "text") ?: "",
                            contentDesc = parser.getAttributeValue(null, "content-desc") ?: "",
                            resourceId = parser.getAttributeValue(null, "resource-id") ?: "",
                            bounds = bounds,
                            visibleToUser = parser.getAttributeValue(null, "visible-to-user")?.equals("false", true) != true,
                            enabled = parser.getAttributeValue(null, "enabled")?.equals("false", true) != true,
                            clickable = parser.getAttributeValue(null, "clickable").equals("true", true),
                            longClickable = parser.getAttributeValue(null, "long-clickable").equals("true", true),
                            checkable = parser.getAttributeValue(null, "checkable").equals("true", true),
                            checked = parser.getAttributeValue(null, "checked").equals("true", true),
                            selected = parser.getAttributeValue(null, "selected").equals("true", true),
                            scrollable = parser.getAttributeValue(null, "scrollable").equals("true", true),
                            editable = parser.getAttributeValue(null, "editable").equals("true", true) || isEditableClass(cls),
                            password = parser.getAttributeValue(null, "password").equals("true", true),
                            parent = parent,
                            indexInParent = parent?.children?.size ?: roots.size,
                            handle = null,
                        )
                        if (parent != null) {
                            parent.children.add(raw)
                        } else {
                            roots.add(raw)
                        }
                        stack.addLast(raw)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "node" && stack.isNotEmpty()) {
                        stack.removeLast()
                    }
                }
            }
            event = parser.next()
        }
        return roots
    }

    internal fun buildSnapshot(
        rawRoots: List<RawUiNode>,
        screenWidth: Int,
        screenHeight: Int,
        windowTitle: String,
        goal: String,
        maxBytes: Int,
        maxNodes: Int,
        source: UiSnapshot.Source,
    ): UiSnapshot {
        val sw = if (screenWidth >= 320) screenWidth else inferScreenSize(rawRoots).first
        val sh = if (screenHeight >= 480) screenHeight else inferScreenSize(rawRoots).second
        val screenArea = sw.toDouble() * sh.toDouble()
        val fgPkg = inferForegroundPackage(rawRoots)
        val keepSystemUi = fgPkg == "com.android.systemui"
        val goalKeywords = expandGoalKeywords(goal)

        val opaqueMarkers = mutableListOf<String>()
        val interactive = mutableListOf<CandidateNode>()
        val context = mutableListOf<CandidateNode>()

        fun walk(node: RawUiNode, absorbedByAncestor: Boolean) {
            if (!node.visibleToUser) return
            if (node.packageName == "com.android.systemui" && !keepSystemUi) return
            if (!isVisibleInViewport(node.bounds, sw, sh)) return

            val opaqueKind = classifyOpaque(node.className)
            if (opaqueKind != null && opaqueMarkers.size < MAX_OPAQUE_MARKERS && screenArea > 0.0) {
                val area = node.bounds.width().toDouble() * node.bounds.height().toDouble()
                val cov = area / screenArea
                if (cov >= OPAQUE_MIN_COVERAGE && countInteractiveDescendants(node) <= OPAQUE_MAX_INTERACTIVE_CHILDREN) {
                    val pct = Math.round(cov * 100.0).toInt()
                    opaqueMarkers.add("!OPAQUE $opaqueKind (${node.bounds.centerX()},${node.bounds.centerY()}) cov=$pct%")
                }
            }

            val actionable = isActionable(node)
            val scrollableContainer = isScrollableContainer(node)
            val shortRes = shortResId(node.resourceId)

            val ownTexts = mutableListOf<String>()
            if (node.password) {
                ownTexts.add("***")
            } else {
                val t = sanitizeText(node.text)
                val d = sanitizeText(node.contentDesc)
                if (t.isNotEmpty()) ownTexts.add(t)
                if (d.isNotEmpty() && !ownTexts.contains(d)) ownTexts.add(d)
            }

            if (actionable) {
                val collected = ownTexts.toMutableList()
                collectNonInteractiveTexts(node, collected)
                val absorbed = collected.size > ownTexts.size
                val label = sanitizeText(collected.joinToString(" | "))

                val flags = mutableListOf<String>()
                if (node.checkable) flags.add(if (node.checked) "on" else "off")
                if (node.selected) flags.add("sel")
                if (node.password) flags.add("pw")
                if (!node.enabled) flags.add("dis")
                val role = classifyRole(node, interactive = true, absorbed = absorbed)
                if (node.scrollable && role != "SCR") flags.add("scr")

                val cand = CandidateNode(
                    interactive = node.enabled,
                    role = role,
                    label = label,
                    shortResId = shortRes,
                    rawResId = node.resourceId,
                    className = node.className,
                    flags = flags,
                    bounds = Rect(node.bounds),
                    enabled = node.enabled,
                    clickable = node.clickable,
                    editable = node.editable,
                    checkable = node.checkable,
                    checked = node.checked,
                    selected = node.selected,
                    scrollable = node.scrollable,
                    handle = node.handle,
                )
                if (node.enabled) {
                    if (label.isNotEmpty() || shortRes.isNotEmpty() || role in setOf("INP", "SWT", "CHK", "SCR")) {
                        interactive.add(cand)
                    }
                } else if (label.isNotEmpty() || shortRes.isNotEmpty()) {
                    context.add(cand)
                }

                for (child in node.children) {
                    walk(child, absorbedByAncestor = true)
                }
                return
            }

            if (scrollableContainer && node.enabled) {
                val label = sanitizeText(ownTexts.joinToString(" | "))
                interactive.add(
                    CandidateNode(
                        interactive = true,
                        role = "SCR",
                        label = label,
                        shortResId = shortRes,
                        rawResId = node.resourceId,
                        className = node.className,
                        flags = emptyList(),
                        bounds = Rect(node.bounds),
                        enabled = true,
                        clickable = node.clickable,
                        editable = false,
                        checkable = false,
                        checked = false,
                        selected = false,
                        scrollable = true,
                        handle = node.handle,
                    )
                )
                for (child in node.children) {
                    walk(child, absorbedByAncestor = false)
                }
                return
            }

            if (!absorbedByAncestor && ownTexts.isNotEmpty()) {
                val label = sanitizeText(ownTexts.joinToString(" | "))
                val role = classifyRole(node, interactive = false, absorbed = false)
                val flags = if (node.password) listOf("pw") else emptyList()
                context.add(
                    CandidateNode(
                        interactive = false,
                        role = role,
                        label = label,
                        shortResId = shortRes,
                        rawResId = node.resourceId,
                        className = node.className,
                        flags = flags,
                        bounds = Rect(node.bounds),
                        enabled = node.enabled,
                        clickable = false,
                        editable = false,
                        checkable = false,
                        checked = false,
                        selected = false,
                        scrollable = false,
                        handle = null,
                    )
                )
            }

            for (child in node.children) {
                walk(child, absorbedByAncestor = absorbedByAncestor)
            }
        }

        for (r in rawRoots) walk(r, absorbedByAncestor = false)

        val uniqueInteractive = dedup(interactive)
        for (c in uniqueInteractive) {
            c.score = scoreCandidate(c, goalKeywords)
        }

        val readingComparator = compareBy<CandidateNode>({ it.bounds.top / READING_BAND_PX }, { it.bounds.left })
        val priorityComparator = compareBy<CandidateNode>({ -it.score }, { it.bounds.top / READING_BAND_PX }, { it.bounds.left })

        val truncatedByNodes = uniqueInteractive.size > maxNodes
        val selected = if (truncatedByNodes) {
            uniqueInteractive.sortedWith(priorityComparator).take(maxNodes).sortedWith(readingComparator)
        } else {
            uniqueInteractive.sortedWith(readingComparator)
        }
        val selectedContext = dedup(context).sortedWith(readingComparator).take(DEFAULT_MAX_CONTEXT_L2)

        val winSuffix = sanitizeText(windowTitle, 32).takeIf { it.isNotEmpty() }?.let { " WIN $it" } ?: ""
        val header = "APP $fgPkg SCR ${sw}x${sh}$winSuffix"

        fun render(
            nodesSubset: List<CandidateNode>,
            incCtx: Boolean,
            incRowId: Boolean,
            truncated: Boolean,
        ): Pair<String, ConcurrentHashMap<Int, SnapshotNodeEntry>> {
            val lines = ArrayList<String>(nodesSubset.size + 8)
            lines.add(header)
            lines.addAll(opaqueMarkers)
            val map = ConcurrentHashMap<Int, SnapshotNodeEntry>()
            nodesSubset.forEachIndexed { i, c ->
                val id = i + 1
                val showId = incRowId || c.label.isEmpty() || c.role in setOf("INP", "SCR", "SWT", "CHK")
                lines.add(formatLine(c, id, showId))
                map[id] = SnapshotNodeEntry(
                    id = id,
                    role = c.role,
                    label = c.label,
                    resourceId = c.rawResId,
                    className = c.className,
                    bounds = c.bounds,
                    enabled = c.enabled,
                    clickable = c.clickable,
                    editable = c.editable,
                    checkable = c.checkable,
                    checked = c.checked,
                    selected = c.selected,
                    scrollable = c.scrollable,
                    score = c.score,
                    handle = c.handle,
                )
            }
            if (incCtx) {
                for (c in selectedContext) {
                    lines.add(formatLine(c, null, false))
                }
            }
            if (truncated) lines.add("...TRUNCATED")
            return lines.joinToString("\n") to map
        }

        var (textOut, mapOut) = render(selected, incCtx = true, incRowId = true, truncated = truncatedByNodes)
        if (textOut.toByteArray(Charsets.UTF_8).size > maxBytes) {
            val p = render(selected, incCtx = false, incRowId = true, truncated = truncatedByNodes)
            textOut = p.first; mapOut = p.second
        }
        if (textOut.toByteArray(Charsets.UTF_8).size > maxBytes) {
            val p = render(selected, incCtx = false, incRowId = false, truncated = truncatedByNodes)
            textOut = p.first; mapOut = p.second
        }
        if (textOut.toByteArray(Charsets.UTF_8).size > maxBytes) {
            val ranked = selected.sortedWith(priorityComparator)
            var limit = ranked.size
            while (limit > 1) {
                limit--
                val subset = ranked.take(limit).sortedWith(readingComparator)
                val p = render(subset, incCtx = false, incRowId = false, truncated = true)
                if (p.first.toByteArray(Charsets.UTF_8).size <= maxBytes) {
                    textOut = p.first; mapOut = p.second
                    break
                }
            }
        }

        return UiSnapshot(
            snapshotId = SnapshotRegistry.allocateSnapshotId(),
            windowEpoch = SnapshotRegistry.currentWindowEpoch(),
            timestampMs = System.currentTimeMillis(),
            packageName = fgPkg,
            windowTitle = windowTitle,
            screenWidth = sw,
            screenHeight = sh,
            prunedText = textOut,
            uiHash = computeUiHash(textOut),
            opaqueMarkers = opaqueMarkers,
            source = source,
            nodeMap = mapOut,
            rawRoots = rawRoots,
        )
    }

    fun computeUiHash(prunedText: String): String {
        val norm = PCT_RE.replace(TIME_RE.replace(prunedText, "<T>"), "<P>")
        val digest = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun sanitizeText(raw: String, maxLen: Int = MAX_LABEL_CHARS): String {
        val noPua = PUA_RE.replace(raw, "")
        val cleaned = WS_RE.replace(noPua.replace('"', '\''), " ").trim()
        return if (cleaned.length > maxLen) cleaned.take(maxLen - 1).trimEnd() + "~" else cleaned
    }

    fun expandGoalKeywords(goal: String): Set<String> {
        if (goal.isBlank()) return emptySet()
        val kws = LinkedHashSet<String>()
        for (m in WORD_RE.findAll(goal.lowercase())) {
            val w = m.value
            if (w in STOPWORDS) continue
            kws.add(w)
            BILINGUAL_SYNONYMS[w]?.let { kws.addAll(it) }
        }
        return kws
    }

    private fun scoreCandidate(c: CandidateNode, goalKeywords: Set<String>): Int {
        var score = 0
        val haystack = "${c.label} ${c.shortResId}".lowercase()
        if (goalKeywords.isNotEmpty() && goalKeywords.any { it in haystack }) score += 50
        if (c.role in setOf("INP", "BTN", "SWT", "CHK", "TAB")) score += 30
        else if (c.role == "SCR") score += 10
        if (GLOBAL_CONTROL_HINTS.any { it in haystack }) score += 20
        return score
    }

    private fun formatLine(c: CandidateNode, id: Int?, includeResId: Boolean): String {
        val sb = StringBuilder(64)
        sb.append(if (id != null) "[$id]" else "-").append(' ').append(c.role)
        if (c.label.isNotEmpty()) sb.append(" \"").append(c.label).append('"')
        if (includeResId && c.shortResId.isNotEmpty()) sb.append(" id=").append(c.shortResId)
        for (f in c.flags) sb.append(' ').append(f)
        return sb.toString()
    }

    private fun dedup(list: List<CandidateNode>): List<CandidateNode> {
        val seen = HashSet<String>(list.size)
        val out = ArrayList<CandidateNode>(list.size)
        for (c in list) {
            val key = "${c.role}|${c.label}|${c.bounds.left},${c.bounds.top},${c.bounds.right},${c.bounds.bottom}"
            if (seen.add(key)) out.add(c)
        }
        return out
    }

    private fun shortResId(raw: String): String {
        if (raw.isBlank()) return ""
        val idx = raw.indexOf(":id/")
        val part = (if (idx >= 0) raw.substring(idx + 4) else raw).trim()
        if (part.length <= 2 || part.all { it.isDigit() }) return ""
        return if (part.length > 24) part.substring(0, 24) else part
    }

    private fun simpleClass(full: String): String = full.substringAfterLast('.')

    private fun isEditableClass(full: String): Boolean {
        val s = simpleClass(full)
        return EDITABLE_CLASSES.any { s.endsWith(it) }
    }

    private fun isActionable(n: RawUiNode): Boolean =
        n.clickable || n.longClickable || n.checkable || n.editable

    private fun isScrollableContainer(n: RawUiNode): Boolean {
        if (!n.scrollable) return false
        val s = simpleClass(n.className)
        return SCROLLABLE_CLASSES.any { it in s } || s in CONTAINER_CLASSES
    }

    private fun classifyOpaque(fullClass: String): String? = when {
        "WebView" in fullClass -> "WEB"
        "MapView" in fullClass || "MapFragment" in fullClass || "MapGL" in fullClass || "MapSurface" in fullClass -> "MAP"
        "GLSurfaceView" in fullClass || "SurfaceView" in fullClass || "TextureView" in fullClass -> "CANVAS"
        else -> null
    }

    private fun classifyRole(n: RawUiNode, interactive: Boolean, absorbed: Boolean): String {
        val s = simpleClass(n.className)
        return when {
            n.editable -> "INP"
            SWITCH_CLASSES.any { s.endsWith(it) } -> "SWT"
            CHECK_CLASSES.any { s.endsWith(it) } -> "CHK"
            "Tab" in s || "NavigationBarItemView" in s || "BottomNavigationItemView" in s -> "TAB"
            BUTTON_CLASSES.any { s.endsWith(it) } -> "BTN"
            "WebView" in s -> "WEB"
            n.scrollable && SCROLLABLE_CLASSES.any { it in s } -> "SCR"
            "ImageView" in s -> "IMG"
            interactive -> if (absorbed || s in CONTAINER_CLASSES) "ROW" else "ITM"
            else -> "TXT"
        }
    }

    private fun isVisibleInViewport(b: Rect, sw: Int, sh: Int): Boolean =
        b.width() > 0 && b.height() > 0 && b.right > 0 && b.bottom > 0 && b.left < sw && b.top < sh

    private fun countInteractiveDescendants(node: RawUiNode): Int {
        var total = 0
        for (c in node.children) {
            if (isActionable(c)) total++
            total += countInteractiveDescendants(c)
        }
        return total
    }

    private fun collectNonInteractiveTexts(node: RawUiNode, out: MutableList<String>) {
        for (child in node.children) {
            if (!child.visibleToUser || isActionable(child)) continue
            if (child.password) {
                if (!out.contains("***")) out.add("***")
                continue
            }
            val t = sanitizeText(child.text)
            val d = sanitizeText(child.contentDesc)
            if (t.isNotEmpty() && !out.contains(t)) out.add(t)
            if (d.isNotEmpty() && !out.contains(d)) out.add(d)
            collectNonInteractiveTexts(child, out)
        }
    }

    private fun inferForegroundPackage(roots: List<RawUiNode>): String {
        val counts = HashMap<String, Int>()
        fun count(n: RawUiNode) {
            if (n.packageName.isNotBlank()) counts[n.packageName] = (counts[n.packageName] ?: 0) + 1
            for (c in n.children) count(c)
        }
        for (r in roots) count(r)
        val nonSys = counts.filterKeys { it != "com.android.systemui" }
        return nonSys.maxByOrNull { it.value }?.key
            ?: counts.maxByOrNull { it.value }?.key
            ?: "unknown"
    }

    private fun inferScreenSize(roots: List<RawUiNode>): Pair<Int, Int> {
        var mx = 0; var my = 0
        for (r in roots) {
            if (r.bounds.right > mx) mx = r.bounds.right
            if (r.bounds.bottom > my) my = r.bounds.bottom
        }
        return if (mx >= 320 && my >= 480) mx to my else 1080 to 2400
    }

    private fun parseBounds(raw: String?): Rect? {
        if (raw.isNullOrBlank()) return null
        val m = BOUNDS_RE.matchEntire(raw.trim()) ?: return null
        return Rect(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt(),
            m.groupValues[3].toInt(),
            m.groupValues[4].toInt(),
        )
    }
}
