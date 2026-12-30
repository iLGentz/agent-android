#!/usr/bin/env python3
"""
Pruner deterministico per dump XML di Android `uiautomator dump`.
Implementa specs/ui_tree_format.md (v1.1 — calibrata su Exynos 9611 / SM-A515F)
usando esclusivamente la stdlib Python 3.
Supporta ranking goal-aware con espansione bilingue IT<->EN per tenere L2 <= 1024 B / 24 nodi.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from typing import Dict, List, Optional, Set, Tuple

BOUNDS_RE = re.compile(r"^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$")
TIME_RE = re.compile(r"\b\d{1,2}:\d{2}(?::\d{2})?\b")
PCT_RE = re.compile(r"\b\d{1,3}%")
WS_RE = re.compile(r"\s+")
PUA_RE = re.compile(r"[\uE000-\uF8FF\uFFFD]")
WORD_RE = re.compile(r"[a-zA-Z0-9\u00C0-\u024F]{2,}")

DEFAULT_MAX_BYTES_UTF8 = 1024
DEFAULT_MAX_INTERACTIVE_NODES = 24
DEFAULT_MAX_CONTEXT_NODES = 6
MAX_LABEL_CHARS = 64
MAX_OPAQUE_MARKERS = 2
OPAQUE_MIN_COVERAGE = 0.35
OPAQUE_MAX_INTERACTIVE_CHILDREN = 2
READING_BAND_PX = 24

# Mini-dizionario bilingue IT <-> EN per dispositivi con UI inglese e goal in italiano
BILINGUAL_SYNONYMS: Dict[str, Tuple[str, ...]] = {
    "cerca": ("search", "find", "query", "ricerca"),
    "ricerca": ("search", "find", "query", "cerca"),
    "search": ("cerca", "ricerca", "find"),
    "riproduci": ("play", "resume", "start"),
    "avvia": ("play", "start", "launch", "open"),
    "suona": ("play", "music"),
    "musica": ("music", "play", "track", "song", "audio"),
    "brano": ("track", "song", "play"),
    "traccia": ("track", "song", "play"),
    "pausa": ("pause", "stop", "play"),
    "ferma": ("pause", "stop"),
    "impostazioni": ("settings", "preferences", "options", "config"),
    "sistema": ("system", "settings"),
    "indietro": ("back", "navigate", "up"),
    "libreria": ("library", "saved", "favorites"),
    "preferiti": ("liked", "favorites", "library"),
    "naviga": ("navigate", "directions", "route", "search", "start", "where"),
    "portami": ("navigate", "directions", "route", "search", "where"),
    "mappa": ("map", "search", "directions"),
    "wifi": ("wi-fi", "wifi", "network", "internet"),
    "bluetooth": ("bluetooth", "connected", "devices"),
    "volume": ("volume", "sound", "audio", "mute", "unmute"),
    "suono": ("sound", "audio", "volume"),
    "luminosita": ("brightness", "display", "screen"),
    "schermo": ("display", "screen", "brightness"),
    "batteria": ("battery", "power"),
    "aereo": ("airplane", "flight"),
    "invia": ("send", "submit"),
    "chiama": ("call", "dial", "phone"),
    "chiudi": ("close", "dismiss", "cancel"),
    "cancella": ("clear", "delete", "remove"),
    "apri": ("open", "tab", "launch"),
    "scheda": ("tab",),
}

GLOBAL_CONTROL_HINTS = (
    "search", "cerca", "play", "pause", "tab", "back", "navigate",
    "settings", "submit", "send", "next", "prev", "close", "clear",
    "start", "directions", "where", "switch", "toggle",
)

EDITABLE_CLASSES = (
    "EditText",
    "AutoCompleteTextView",
    "SearchAutoComplete",
    "MultiAutoCompleteTextView",
)

SCROLLABLE_CLASSES = (
    "RecyclerView",
    "ListView",
    "ScrollView",
    "NestedScrollView",
    "HorizontalScrollView",
    "ViewPager",
    "ViewPager2",
    "GridView",
)

BUTTON_CLASSES = (
    "Button",
    "ImageButton",
    "FloatingActionButton",
    "MaterialButton",
    "AppCompatButton",
    "AppCompatImageButton",
)

SWITCH_CLASSES = (
    "Switch",
    "SwitchCompat",
    "MaterialSwitch",
    "ToggleButton",
)

CHECK_CLASSES = (
    "CheckBox",
    "CheckedTextView",
    "RadioButton",
    "AppCompatCheckBox",
    "AppCompatRadioButton",
)

CONTAINER_CLASSES = (
    "ViewGroup",
    "LinearLayout",
    "FrameLayout",
    "RelativeLayout",
    "ConstraintLayout",
    "CardView",
    "MaterialCardView",
    "CoordinatorLayout",
    "TableRow",
)


@dataclass
class Bounds:
    x1: int
    y1: int
    x2: int
    y2: int

    @property
    def width(self) -> int:
        return max(0, self.x2 - self.x1)

    @property
    def height(self) -> int:
        return max(0, self.y2 - self.y1)

    @property
    def area(self) -> int:
        return self.width * self.height

    @property
    def cx(self) -> int:
        return (self.x1 + self.x2) // 2

    @property
    def cy(self) -> int:
        return (self.y1 + self.y2) // 2


@dataclass
class PrunedNode:
    interactive: bool
    role: str
    label: str
    res_id: str
    flags: List[str]
    bounds: Bounds
    class_name: str
    raw_res_id: str
    score: int = 0


def parse_bool(val: Optional[str], default: bool = False) -> bool:
    if val is None:
        return default
    return val.strip().lower() == "true"


def parse_bounds(raw: Optional[str]) -> Optional[Bounds]:
    if not raw:
        return None
    m = BOUNDS_RE.match(raw.strip())
    if not m:
        return None
    return Bounds(int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4)))


def sanitize_text(raw: str, max_len: int = MAX_LABEL_CHARS) -> str:
    cleaned = PUA_RE.sub("", raw)
    cleaned = WS_RE.sub(" ", cleaned.replace('"', "'")).strip()
    if len(cleaned) > max_len:
        return cleaned[: max_len - 1].rstrip() + "~"
    return cleaned


def short_res_id(raw: str) -> str:
    if not raw:
        return ""
    part = raw.split(":id/", 1)[1] if ":id/" in raw else raw
    part = part.strip()
    if len(part) <= 2 or part.isdigit():
        return ""
    if len(part) > 24:
        return part[:24]
    return part


def simple_class(full_class: str) -> str:
    if not full_class:
        return ""
    return full_class.rsplit(".", 1)[-1]


def is_editable(elem: ET.Element) -> bool:
    if parse_bool(elem.attrib.get("editable"), False):
        return True
    cls = simple_class(elem.attrib.get("class", ""))
    return any(cls.endswith(c) for c in EDITABLE_CLASSES)


def is_interactive_actionable(elem: ET.Element) -> bool:
    return (
        parse_bool(elem.attrib.get("clickable"))
        or parse_bool(elem.attrib.get("long-clickable"))
        or parse_bool(elem.attrib.get("checkable"))
        or is_editable(elem)
    )


def is_scrollable_container(elem: ET.Element) -> bool:
    if not parse_bool(elem.attrib.get("scrollable")):
        return False
    cls = simple_class(elem.attrib.get("class", ""))
    return any(s in cls for s in SCROLLABLE_CLASSES) or cls in CONTAINER_CLASSES


def classify_opaque(full_class: str) -> Optional[str]:
    cls = full_class or ""
    if "WebView" in cls:
        return "WEB"
    if "MapView" in cls or "MapFragment" in cls or "MapGL" in cls or "MapSurface" in cls:
        return "MAP"
    if "GLSurfaceView" in cls or "SurfaceView" in cls or "TextureView" in cls:
        return "CANVAS"
    return None


def classify_role(elem: ET.Element, interactive: bool, absorbed: bool) -> str:
    cls = simple_class(elem.attrib.get("class", ""))
    if is_editable(elem):
        return "INP"
    if any(cls.endswith(c) for c in SWITCH_CLASSES):
        return "SWT"
    if any(cls.endswith(c) for c in CHECK_CLASSES):
        return "CHK"
    if "Tab" in cls or "NavigationBarItemView" in cls or "BottomNavigationItemView" in cls:
        return "TAB"
    if any(cls.endswith(c) for c in BUTTON_CLASSES):
        return "BTN"
    if "WebView" in cls:
        return "WEB"
    if parse_bool(elem.attrib.get("scrollable")) and any(s in cls for s in SCROLLABLE_CLASSES):
        return "SCR"
    if "ImageView" in cls:
        return "IMG"
    if interactive:
        if absorbed or cls in CONTAINER_CLASSES:
            return "ROW"
        return "ITM"
    return "TXT"


def visible_in_viewport(b: Optional[Bounds], sw: int, sh: int) -> bool:
    if b is None or b.width <= 0 or b.height <= 0:
        return False
    if b.x2 <= 0 or b.y2 <= 0 or b.x1 >= sw or b.y1 >= sh:
        return False
    return True


def infer_foreground_package(root: ET.Element) -> str:
    counts: Dict[str, int] = {}
    for elem in root.iter("node"):
        pkg = (elem.attrib.get("package") or "").strip()
        if not pkg:
            continue
        counts[pkg] = counts.get(pkg, 0) + 1
    non_sys = {k: v for k, v in counts.items() if k != "com.android.systemui"}
    if non_sys:
        return max(non_sys.items(), key=lambda kv: kv[1])[0]
    if counts:
        return max(counts.items(), key=lambda kv: kv[1])[0]
    return "unknown"


def infer_screen_size(root: ET.Element, fallback: Tuple[int, int]) -> Tuple[int, int]:
    """Usa i bounds dei nodi root diretti sotto <hierarchy> (mai i discendenti off-screen di RecyclerView)."""
    max_x, max_y = 0, 0
    for child in root:
        if child.tag != "node":
            continue
        b = parse_bounds(child.attrib.get("bounds"))
        if b:
            if b.x2 > max_x:
                max_x = b.x2
            if b.y2 > max_y:
                max_y = b.y2
    if max_x >= 320 and max_y >= 480:
        return max_x, max_y
    return fallback


def count_interactive_descendants(elem: ET.Element) -> int:
    total = 0
    for child in elem:
        if child.tag != "node":
            continue
        if is_interactive_actionable(child):
            total += 1
        total += count_interactive_descendants(child)
    return total


def collect_non_interactive_texts(elem: ET.Element, out: List[str]) -> None:
    """Raccoglie text/content-desc dei discendenti non interattivi per Text Absorption."""
    for child in elem:
        if child.tag != "node":
            continue
        if not parse_bool(child.attrib.get("visible-to-user"), True):
            continue
        if is_interactive_actionable(child):
            continue
        if parse_bool(child.attrib.get("password")):
            if "***" not in out:
                out.append("***")
            continue
        t = sanitize_text(child.attrib.get("text", ""), MAX_LABEL_CHARS)
        d = sanitize_text(child.attrib.get("content-desc", ""), MAX_LABEL_CHARS)
        for val in (t, d):
            if val and val not in out:
                out.append(val)
        collect_non_interactive_texts(child, out)


def expand_goal_keywords(goal: str) -> Set[str]:
    if not goal:
        return set()
    stopwords = {
        "il", "lo", "la", "le", "gli", "un", "una", "di", "da", "in", "su",
        "con", "per", "tra", "fra", "del", "della", "delle", "dei", "nel",
        "nella", "nelle", "nei", "al", "alla", "alle", "the", "to", "on", "of",
    }
    kws: Set[str] = set()
    for w in WORD_RE.findall(goal.lower()):
        if w in stopwords:
            continue
        kws.add(w)
        if w in BILINGUAL_SYNONYMS:
            kws.update(BILINGUAL_SYNONYMS[w])
    return kws


def score_node(node: PrunedNode, goal_keywords: Set[str]) -> int:
    s = 0
    haystack = f"{node.label} {node.res_id}".lower()
    if goal_keywords:
        for kw in goal_keywords:
            if kw in haystack:
                s += 50
                break
    if node.role in ("INP", "BTN", "SWT", "CHK", "TAB"):
        s += 30
    elif node.role == "SCR":
        s += 10
    if any(h in haystack for h in GLOBAL_CONTROL_HINTS):
        s += 20
    return s


def format_node_line(node: PrunedNode, node_id: Optional[int], include_id_attr: bool) -> str:
    prefix = f"[{node_id}]" if node_id is not None else "-"
    parts = [prefix, node.role]
    if node.label:
        parts.append(f'"{node.label}"')
    if include_id_attr and node.res_id:
        parts.append(f"id={node.res_id}")
    if node.flags:
        parts.extend(node.flags)
    return " ".join(parts)


def compute_ui_hash(pruned_text: str) -> str:
    norm = TIME_RE.sub("<T>", pruned_text)
    norm = PCT_RE.sub("<P>", norm)
    return hashlib.sha256(norm.encode("utf-8")).hexdigest()[:16]


def prune_xml(
    xml_text: str,
    screen_override: Optional[Tuple[int, int]] = None,
    goal: str = "",
    max_bytes: int = DEFAULT_MAX_BYTES_UTF8,
    max_nodes: int = DEFAULT_MAX_INTERACTIVE_NODES,
    max_context: int = DEFAULT_MAX_CONTEXT_NODES,
) -> dict:
    raw_bytes = len(xml_text.encode("utf-8"))
    root = ET.fromstring(xml_text)

    sw, sh = screen_override if screen_override else infer_screen_size(root, (1080, 2400))
    screen_area = float(sw * sh)
    fg_pkg = infer_foreground_package(root)
    keep_systemui = fg_pkg == "com.android.systemui"
    goal_kws = expand_goal_keywords(goal)

    opaque_markers: List[str] = []
    interactive_nodes: List[PrunedNode] = []
    context_nodes: List[PrunedNode] = []

    def walk(elem: ET.Element, absorbed_by_ancestor: bool) -> None:
        if elem.tag != "node":
            for child in elem:
                walk(child, absorbed_by_ancestor)
            return

        if not parse_bool(elem.attrib.get("visible-to-user"), True):
            return

        pkg = (elem.attrib.get("package") or "").strip()
        if pkg == "com.android.systemui" and not keep_systemui:
            return

        b = parse_bounds(elem.attrib.get("bounds"))
        if not visible_in_viewport(b, sw, sh):
            return
        assert b is not None

        full_class = elem.attrib.get("class", "")
        opaque_kind = classify_opaque(full_class)
        if opaque_kind and len(opaque_markers) < MAX_OPAQUE_MARKERS:
            cov = b.area / screen_area if screen_area > 0 else 0.0
            if cov >= OPAQUE_MIN_COVERAGE and count_interactive_descendants(elem) <= OPAQUE_MAX_INTERACTIVE_CHILDREN:
                opaque_markers.append(f"!OPAQUE {opaque_kind} ({b.cx},{b.cy}) cov={int(round(cov * 100))}%")

        enabled = parse_bool(elem.attrib.get("enabled"), True)
        actionable = is_interactive_actionable(elem)
        scrollable = is_scrollable_container(elem)
        is_pw = parse_bool(elem.attrib.get("password"), False)
        checkable = parse_bool(elem.attrib.get("checkable"), False)
        checked = parse_bool(elem.attrib.get("checked"), False)
        selected = parse_bool(elem.attrib.get("selected"), False)

        raw_res = elem.attrib.get("resource-id", "")
        res = short_res_id(raw_res)

        own_texts: List[str] = []
        if is_pw:
            own_texts.append("***")
        else:
            t = sanitize_text(elem.attrib.get("text", ""), MAX_LABEL_CHARS)
            d = sanitize_text(elem.attrib.get("content-desc", ""), MAX_LABEL_CHARS)
            if t:
                own_texts.append(t)
            if d and d not in own_texts:
                own_texts.append(d)

        did_absorb = False
        if actionable:
            collected = list(own_texts)
            collect_non_interactive_texts(elem, collected)
            if len(collected) > len(own_texts):
                did_absorb = True
            label = sanitize_text(" | ".join(collected), MAX_LABEL_CHARS)

            flags: List[str] = []
            if checkable:
                flags.append("on" if checked else "off")
            if selected:
                flags.append("sel")
            if is_pw:
                flags.append("pw")
            if not enabled:
                flags.append("dis")
            role = classify_role(elem, interactive=True, absorbed=did_absorb)
            if parse_bool(elem.attrib.get("scrollable")) and role != "SCR":
                flags.append("scr")

            if enabled:
                if label or res or role in ("INP", "SWT", "CHK", "SCR"):
                    interactive_nodes.append(
                        PrunedNode(
                            interactive=True,
                            role=role,
                            label=label,
                            res_id=res,
                            flags=flags,
                            bounds=b,
                            class_name=full_class,
                            raw_res_id=raw_res,
                        )
                    )
            elif label or res:
                context_nodes.append(
                    PrunedNode(
                        interactive=False,
                        role=role,
                        label=label,
                        res_id=res,
                        flags=flags,
                        bounds=b,
                        class_name=full_class,
                        raw_res_id=raw_res,
                    )
                )

            for child in elem:
                walk(child, absorbed_by_ancestor=True)
            return

        if scrollable and enabled:
            role = "SCR"
            label = sanitize_text(" | ".join(own_texts), MAX_LABEL_CHARS)
            interactive_nodes.append(
                PrunedNode(
                    interactive=True,
                    role=role,
                    label=label,
                    res_id=res,
                    flags=[],
                    bounds=b,
                    class_name=full_class,
                    raw_res_id=raw_res,
                )
            )
            for child in elem:
                walk(child, absorbed_by_ancestor=False)
            return

        if not absorbed_by_ancestor and own_texts:
            label = sanitize_text(" | ".join(own_texts), MAX_LABEL_CHARS)
            role = classify_role(elem, interactive=False, absorbed=False)
            flags = []
            if is_pw:
                flags.append("pw")
            context_nodes.append(
                PrunedNode(
                    interactive=False,
                    role=role,
                    label=label,
                    res_id=res,
                    flags=flags,
                    bounds=b,
                    class_name=full_class,
                    raw_res_id=raw_res,
                )
            )

        for child in elem:
            walk(child, absorbed_by_ancestor=absorbed_by_ancestor)

    walk(root, absorbed_by_ancestor=False)

    def dedup(nodes: List[PrunedNode]) -> List[PrunedNode]:
        seen = set()
        unique: List[PrunedNode] = []
        for n in nodes:
            key = (n.role, n.label, n.bounds.x1, n.bounds.y1, n.bounds.x2, n.bounds.y2)
            if key in seen:
                continue
            seen.add(key)
            unique.append(n)
        return unique

    def reading_key(n: PrunedNode) -> Tuple[int, int]:
        return (n.bounds.y1 // READING_BAND_PX, n.bounds.x1)

    interactive_nodes = dedup(interactive_nodes)
    for n in interactive_nodes:
        n.score = score_node(n, goal_kws)

    truncated_by_nodes = False
    if len(interactive_nodes) > max_nodes:
        truncated_by_nodes = True
        # Seleziona i top max_nodes per score (a parità, ordine visivo), poi riordina in reading order
        selected_nodes = sorted(
            interactive_nodes,
            key=lambda n: (-n.score, n.bounds.y1 // READING_BAND_PX, n.bounds.x1),
        )[:max_nodes]
        selected_nodes.sort(key=reading_key)
    else:
        selected_nodes = sorted(interactive_nodes, key=reading_key)

    context_nodes = sorted(dedup(context_nodes), key=reading_key)[:max_context]
    header = f"APP {fg_pkg} SCR {sw}x{sh}"

    def render(
        nodes_subset: List[PrunedNode],
        inc_ctx: bool,
        inc_row_id: bool,
        truncated: bool = False,
    ) -> Tuple[str, Dict[str, dict]]:
        lines = [header] + opaque_markers
        id_map: Dict[str, dict] = {}
        for idx, node in enumerate(nodes_subset, start=1):
            show_id = inc_row_id or (not node.label) or node.role in ("INP", "SCR", "SWT", "CHK")
            lines.append(format_node_line(node, idx, show_id))
            id_map[str(idx)] = {
                "role": node.role,
                "label": node.label,
                "resource_id": node.raw_res_id,
                "class": node.class_name,
                "bounds": [node.bounds.x1, node.bounds.y1, node.bounds.x2, node.bounds.y2],
                "center": [node.bounds.cx, node.bounds.cy],
                "score": node.score,
            }
        if inc_ctx:
            for node in context_nodes:
                lines.append(format_node_line(node, None, False))
        if truncated:
            lines.append("...TRUNCATED")
        return "\n".join(lines), id_map

    # Applicazione budget <= max_bytes UTF-8 preservando i nodi a score più alto
    text_out, id_map = render(selected_nodes, inc_ctx=True, inc_row_id=True, truncated=truncated_by_nodes)
    if len(text_out.encode("utf-8")) > max_bytes:
        text_out, id_map = render(selected_nodes, inc_ctx=False, inc_row_id=True, truncated=truncated_by_nodes)
    if len(text_out.encode("utf-8")) > max_bytes:
        text_out, id_map = render(selected_nodes, inc_ctx=False, inc_row_id=False, truncated=truncated_by_nodes)
    if len(text_out.encode("utf-8")) > max_bytes:
        # Scarta iterativamente il nodo a score più basso (a parità, il più in basso)
        ranked = sorted(
            selected_nodes,
            key=lambda n: (-n.score, n.bounds.y1 // READING_BAND_PX, n.bounds.x1),
        )
        limit = len(ranked)
        while limit > 1:
            limit -= 1
            subset = sorted(ranked[:limit], key=reading_key)
            cand, cmap = render(subset, inc_ctx=False, inc_row_id=False, truncated=True)
            if len(cand.encode("utf-8")) <= max_bytes:
                text_out, id_map = cand, cmap
                break

    pruned_bytes = len(text_out.encode("utf-8"))
    reduction = (1.0 - (pruned_bytes / raw_bytes)) * 100.0 if raw_bytes > 0 else 0.0

    return {
        "package": fg_pkg,
        "screen": f"{sw}x{sh}",
        "raw_bytes": raw_bytes,
        "pruned_bytes": pruned_bytes,
        "reduction_pct": round(reduction, 2),
        "interactive_count": len(id_map),
        "context_count": len(context_nodes),
        "opaque_count": len(opaque_markers),
        "ui_hash": compute_ui_hash(text_out),
        "pruned_ui": text_out,
        "id_map": id_map,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Pruner XML uiautomator -> formato compatto v1.1 (goal-aware)")
    parser.add_argument("input", nargs="?", default="-", help="Path file XML dump (oppure '-' per stdin)")
    parser.add_argument("--screen", default="", help="Override risoluzione WxH (es. 1080x2400)")
    parser.add_argument("--goal", default="", help="Goal utente per ranking goal-aware IT<->EN")
    parser.add_argument("--max-bytes", type=int, default=DEFAULT_MAX_BYTES_UTF8, help="Budget max byte UTF-8 (default: 1024)")
    parser.add_argument("--max-nodes", type=int, default=DEFAULT_MAX_INTERACTIVE_NODES, help="Max nodi interattivi (default: 24)")
    parser.add_argument("--format", choices=("text", "json"), default="text", help="Formato output")
    args = parser.parse_args()

    screen_override = None
    if args.screen:
        parts = args.screen.lower().split("x")
        if len(parts) != 2:
            print("ERRORE: --screen deve essere nel formato WxH (es. 1080x2400)", file=sys.stderr)
            return 2
        screen_override = (int(parts[0]), int(parts[1]))

    if args.input == "-":
        xml_text = sys.stdin.read()
    else:
        with open(args.input, "r", encoding="utf-8") as fh:
            xml_text = fh.read()

    result = prune_xml(
        xml_text,
        screen_override=screen_override,
        goal=args.goal,
        max_bytes=args.max_bytes,
        max_nodes=args.max_nodes,
    )
    if args.format == "json":
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print(result["pruned_ui"])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
