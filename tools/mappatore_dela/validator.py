#!/usr/bin/env python3
"""
Validatore deterministico (solo Python stdlib, zero jsonschema esterno) per Mappatore_dela:
1. Schema completo `specs/playbook_l1.schema.json`.
2. Selector Grounding reale contro `app_map_<pkg>.json`.
3. Compilazione e test regex su `positive_examples` e `negative_examples`.
4. Integrità branching `goto:` e assenza di cicli statici (`DFS` 3-colori).
5. Safety Audit (blocklist `Guardrails.kt` + forza `requires_confirmation: true` se sensibile).
"""

from __future__ import annotations

import copy
import json
import pathlib
import re
import unicodedata
from dataclasses import dataclass, field

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
DEFAULT_PB_SCHEMA_PATH = REPO_ROOT / "specs" / "playbook_l1.schema.json"
DEFAULT_AM_SCHEMA_PATH = REPO_ROOT / "specs" / "app_map_v1.schema.json"

BLOCKED_PACKAGE_EXACT = {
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
}

BLOCKED_PACKAGE_SUBSTRINGS = (
    "magisk", "kernelsu", "bank", "banca", "intesasanpaolo", "unicredit",
    "postepay", "posteitaliane", "fineco", "mediolanum", "bper",
    "wallet", "billing", "authenticator", "password", "keyguard",
)

SENSITIVE_GOAL_RE = re.compile(
    r"\b(invia|manda|scrivi\s+a|scrivi\s+un\s+messaggio|chiama|telefona|call|sms|email|bonifico|paga|pay|delete|elimina|uninstall|disinstalla)\b",
    re.IGNORECASE,
)

SENSITIVE_SELECTOR_WORDS = {
    "invia", "send", "chiama", "call", "dial", "elimina", "delete",
    "paga", "pay", "buy", "acquista", "abbonati", "subscribe",
    "disinstalla", "uninstall", "inoltra", "forward",
}

MESSAGING_PKG_HINTS = (
    "telegram", "challegram", "whatsapp", "securesms", "messaging", "messenger", "sms",
)

FUZZY_STOP_WORDS = {
    "di", "da", "del", "della", "dello", "dei", "degli", "delle",
    "a", "al", "alla", "allo", "ai", "agli", "alle",
    "in", "nel", "nella", "per", "verso", "su",
    "il", "lo", "la", "i", "gli", "le", "un", "uno", "una",
    "mia", "mio", "the", "to", "of", "my", "at",
}

SINGLE_TOKEN_SYNONYMS = {
    "casa": {"casa", "home"},
    "home": {"casa", "home"},
    "lavoro": {"lavoro", "work", "ufficio", "office"},
    "work": {"lavoro", "work", "ufficio", "office"},
    "ufficio": {"lavoro", "work", "ufficio", "office"},
}

SLOT_RE = re.compile(r"\{\{[^}]+\}\}")


@dataclass
class ValidationResult:
    ok: bool
    errors: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    safety_adjusted_playbook: dict | None = None


def load_json(path: pathlib.Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _is_int(v: object) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _is_num(v: object) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _normalize_tokens(raw: str) -> list[str]:
    no_acc = "".join(
        ch for ch in unicodedata.normalize("NFD", raw.lower())
        if unicodedata.category(ch) != "Mn"
    )
    all_tok = re.findall(r"[a-z0-9]+", no_acc)
    filt = [t for t in all_tok if t not in FUZZY_STOP_WORDS]
    return filt if filt else all_tok


def matches_fuzzy_tokens(actual: str, needle: str) -> bool:
    nt = _normalize_tokens(needle)
    at = _normalize_tokens(actual)
    if not nt or not at:
        return False
    if len(nt) == 1 and nt[0] in SINGLE_TOKEN_SYNONYMS:
        return len(at) == 1 and at[0] in SINGLE_TOKEN_SYNONYMS[nt[0]]
    return all(
        any(a == n or (len(n) >= 4 and a.startswith(n)) or (len(a) >= 4 and n.startswith(a)) for a in at)
        for n in nt
    )


def _is_package_blocked(pkg: str) -> str | None:
    low = pkg.strip().lower()
    if low in BLOCKED_PACKAGE_EXACT:
        return f"BLOCKED_PACKAGE:{low}"
    for sub in BLOCKED_PACKAGE_SUBSTRINGS:
        if sub in low:
            return f"BLOCKED_PACKAGE_MATCH:{low}({sub})"
    return None


def _check_schema(pb: dict, schema: dict) -> list[str]:
    errors: list[str] = []
    if not isinstance(pb, dict):
        return ["Playbook root must be a JSON object"]

    for req in schema.get("required", []):
        if req not in pb:
            errors.append(f"Missing required root field: {req}")

    allowed_root = set(schema.get("properties", {}).keys())
    extra_root = set(pb.keys()) - allowed_root
    if extra_root:
        errors.append(f"Unexpected root fields: {sorted(extra_root)}")

    if pb.get("schema_version") != 1:
        errors.append(f"schema_version must be 1, got {pb.get('schema_version')!r}")

    pb_id = pb.get("id")
    if not isinstance(pb_id, str) or not re.fullmatch(r"[a-z0-9_]{3,64}", pb_id):
        errors.append(f"Invalid id: {pb_id!r}")

    name = pb.get("name")
    if not isinstance(name, str) or not (1 <= len(name) <= 80):
        errors.append(f"Invalid name length: {name!r}")

    if "description" in pb and (not isinstance(pb["description"], str) or len(pb["description"]) > 240):
        errors.append("Invalid description (must be string <= 240 chars)")

    if "priority" in pb and (not _is_int(pb["priority"]) or not (0 <= pb["priority"] <= 1000)):
        errors.append(f"Invalid priority: {pb['priority']!r}")

    pkgs = pb.get("target_packages")
    if not isinstance(pkgs, list) or not pkgs:
        errors.append("target_packages must be a non-empty list")
    else:
        for p in pkgs:
            if not isinstance(p, str) or not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+", p):
                errors.append(f"Invalid package name: {p!r}")

    triggers = pb.get("triggers")
    if not isinstance(triggers, list) or not triggers:
        errors.append("triggers must be a non-empty list")
    else:
        for i, trig in enumerate(triggers):
            if not isinstance(trig, dict):
                errors.append(f"triggers[{i}] must be object")
                continue
            extra_t = set(trig.keys()) - {"regex", "slots"}
            if extra_t:
                errors.append(f"triggers[{i}] extra keys: {sorted(extra_t)}")
            rx = trig.get("regex")
            if not isinstance(rx, str) or not rx:
                errors.append(f"triggers[{i}].regex must be non-empty string")
            if "slots" in trig:
                if not isinstance(trig["slots"], dict):
                    errors.append(f"triggers[{i}].slots must be object")
                else:
                    for sk, sv in trig["slots"].items():
                        if not isinstance(sk, str) or not _is_int(sv) or sv < 1:
                            errors.append(f"triggers[{i}].slots[{sk!r}] must be int >= 1")

    if not isinstance(pb.get("requires_confirmation"), bool):
        errors.append("requires_confirmation must be boolean")

    max_steps = pb.get("max_steps")
    if not _is_int(max_steps) or not (1 <= max_steps <= 8):
        errors.append(f"max_steps must be int in 1..8, got {max_steps!r}")

    if "launch" in pb:
        ln = pb["launch"]
        if not isinstance(ln, dict):
            errors.append("launch must be object")
        else:
            extra_l = set(ln.keys()) - {"type", "package", "uri_template", "component", "wait_ready_ms"}
            if extra_l:
                errors.append(f"launch extra keys: {sorted(extra_l)}")
            if ln.get("type") not in ("none", "package", "view_uri", "component"):
                errors.append(f"Invalid launch.type: {ln.get('type')!r}")
            if "wait_ready_ms" in ln and (not _is_int(ln["wait_ready_ms"]) or not (200 <= ln["wait_ready_ms"] <= 5000)):
                errors.append(f"Invalid launch.wait_ready_ms: {ln['wait_ready_ms']!r}")

    max_step_items = schema.get("properties", {}).get("steps", {}).get("maxItems", 16)
    steps = pb.get("steps")
    if not isinstance(steps, list) or not (1 <= len(steps) <= max_step_items):
        errors.append(f"steps must be list with 1..{max_step_items} items")
        return errors

    step_props = schema["$defs"]["step"]["properties"]
    max_wait = step_props["wait_event_ms"]["maximum"]
    on_ok_re = re.compile(step_props["on_ok"]["pattern"])
    on_fail_re = re.compile(step_props["on_fail"]["pattern"])
    allowed_step_keys = set(step_props.keys())
    valid_actions = set(step_props["action"]["enum"])

    seen_ids: set[str] = set()
    for i, st in enumerate(steps):
        if not isinstance(st, dict):
            errors.append(f"steps[{i}] must be object")
            continue
        sid = st.get("id")
        if not isinstance(sid, str) or not re.fullmatch(r"[a-z0-9_]{2,48}", sid):
            errors.append(f"steps[{i}].id invalid: {sid!r}")
        elif sid in seen_ids:
            errors.append(f"Duplicate step id: {sid}")
        else:
            seen_ids.add(sid)

        extra_s = set(st.keys()) - allowed_step_keys
        if extra_s:
            errors.append(f"step {sid} extra keys: {sorted(extra_s)}")

        act = st.get("action")
        if act not in valid_actions:
            errors.append(f"step {sid} invalid action: {act!r}")

        if "wait_event_ms" in st and (not _is_int(st["wait_event_ms"]) or not (200 <= st["wait_event_ms"] <= max_wait)):
            errors.append(f"step {sid} wait_event_ms out of range 200..{max_wait}")

        if "text_template" in st and (not isinstance(st["text_template"], str) or len(st["text_template"]) > 200):
            errors.append(f"step {sid} invalid text_template")

        if "submit_enter" in st and not isinstance(st["submit_enter"], bool):
            errors.append(f"step {sid} submit_enter must be bool")

        if "optional" in st and not isinstance(st["optional"], bool):
            errors.append(f"step {sid} optional must be bool")

        if "scroll_dir" in st and st["scroll_dir"] not in ("down", "up", "left", "right"):
            errors.append(f"step {sid} invalid scroll_dir")

        if "media_key" in st and st["media_key"] not in ("play", "pause", "toggle", "next", "prev", "stop"):
            errors.append(f"step {sid} invalid media_key")

        if "on_ok" in st and (not isinstance(st["on_ok"], str) or not on_ok_re.match(st["on_ok"])):
            errors.append(f"step {sid} invalid on_ok: {st['on_ok']!r}")

        if "on_fail" in st and (not isinstance(st["on_fail"], str) or not on_fail_re.match(st["on_fail"])):
            errors.append(f"step {sid} invalid on_fail: {st['on_fail']!r}")

        if "selectors" in st:
            sels = st["selectors"]
            if not isinstance(sels, list) or not (1 <= len(sels) <= 6):
                errors.append(f"step {sid} selectors must have 1..6 items")
            else:
                for j, sel in enumerate(sels):
                    errors.extend(_check_selector(sid, j, sel))

    return errors


def _check_selector(sid: str, idx: int, sel: object) -> list[str]:
    errs: list[str] = []
    if not isinstance(sel, dict):
        return [f"step {sid}.selectors[{idx}] must be object"]
    strat = sel.get("strategy")
    if strat == "resource_id":
        extra = set(sel.keys()) - {"strategy", "value", "match"}
        if extra:
            errs.append(f"step {sid}.selectors[{idx}] extra keys: {sorted(extra)}")
        if not isinstance(sel.get("value"), str) or not sel["value"]:
            errs.append(f"step {sid}.selectors[{idx}].value must be non-empty string")
        if sel.get("match", "suffix") not in ("exact", "suffix", "prefix"):
            errs.append(f"step {sid}.selectors[{idx}].match invalid")
    elif strat == "desc_or_text":
        allowed = {"strategy", "text", "desc", "match", "ignore_case", "resource_id_prefix", "exclude_texts", "min_y_frac", "max_y_frac"}
        extra = set(sel.keys()) - allowed
        if extra:
            errs.append(f"step {sid}.selectors[{idx}] extra keys: {sorted(extra)}")
        if not (isinstance(sel.get("text"), str) and sel["text"]) and not (isinstance(sel.get("desc"), str) and sel["desc"]):
            errs.append(f"step {sid}.selectors[{idx}] requires text or desc")
        if sel.get("match", "contains") not in ("exact", "contains", "regex", "fuzzy_tokens"):
            errs.append(f"step {sid}.selectors[{idx}].match invalid")
        if "ignore_case" in sel and not isinstance(sel["ignore_case"], bool):
            errs.append(f"step {sid}.selectors[{idx}].ignore_case must be bool")
        if "resource_id_prefix" in sel and (not isinstance(sel["resource_id_prefix"], str) or not sel["resource_id_prefix"]):
            errs.append(f"step {sid}.selectors[{idx}].resource_id_prefix invalid")
        if "exclude_texts" in sel and (not isinstance(sel["exclude_texts"], list) or not all(isinstance(x, str) and x for x in sel["exclude_texts"])):
            errs.append(f"step {sid}.selectors[{idx}].exclude_texts invalid")
        for bk in ("min_y_frac", "max_y_frac"):
            if bk in sel and (not _is_num(sel[bk]) or not (0.0 <= float(sel[bk]) <= 1.0)):
                errs.append(f"step {sid}.selectors[{idx}].{bk} must be 0..1")
    elif strat == "class_context":
        allowed = {
            "strategy", "class_name", "clickable", "editable", "checkable", "checked",
            "selected", "scrollable", "parent_resource_id", "parent_class_name",
            "sibling_text_contains", "index_in_parent",
        }
        extra = set(sel.keys()) - allowed
        if extra:
            errs.append(f"step {sid}.selectors[{idx}] extra keys: {sorted(extra)}")
        if not isinstance(sel.get("class_name"), str) or not sel["class_name"]:
            errs.append(f"step {sid}.selectors[{idx}].class_name required")
        if "index_in_parent" in sel and (not _is_int(sel["index_in_parent"]) or sel["index_in_parent"] < 0):
            errs.append(f"step {sid}.selectors[{idx}].index_in_parent invalid")
    elif strat == "relative_bounds":
        extra = set(sel.keys()) - {"strategy", "x_frac", "y_frac", "tolerance"}
        if extra:
            errs.append(f"step {sid}.selectors[{idx}] extra keys: {sorted(extra)}")
        for bk in ("x_frac", "y_frac"):
            if not _is_num(sel.get(bk)) or not (0.0 <= float(sel[bk]) <= 1.0):
                errs.append(f"step {sid}.selectors[{idx}].{bk} must be 0..1")
        if "tolerance" in sel and (not _is_num(sel["tolerance"]) or not (0.01 <= float(sel["tolerance"]) <= 0.25)):
            errs.append(f"step {sid}.selectors[{idx}].tolerance must be 0.01..0.25")
    else:
        errs.append(f"step {sid}.selectors[{idx}] unknown strategy: {strat!r}")
    return errs


def _collect_map_nodes(app_map: dict) -> list[dict]:
    nodes: list[dict] = []
    for screen in app_map.get("screens", {}).values():
        nodes.extend(screen.get("nodes", []))
    return nodes


def _check_selector_grounding(pb: dict, app_map: dict) -> tuple[list[str], list[str]]:
    errors: list[str] = []
    warnings: list[str] = []
    nodes = _collect_map_nodes(app_map)
    if not nodes:
        warnings.append("app_map has zero captured nodes; selector grounding skipped")
        return errors, warnings

    for st in pb.get("steps", []):
        sid = st.get("id", "?")
        is_optional = bool(st.get("optional", False))
        for j, sel in enumerate(st.get("selectors", [])):
            strat = sel.get("strategy")
            if strat == "resource_id":
                val = sel.get("value", "")
                if SLOT_RE.search(val):
                    continue
                mode = sel.get("match", "suffix")
                matched = False
                for n in nodes:
                    rid = n.get("res_id", "")
                    if not rid:
                        continue
                    short_rid = rid.split(":id/", 1)[-1] if ":id/" in rid else rid
                    if mode == "exact" and (rid == val or short_rid == val):
                        matched = True
                        break
                    if mode == "prefix" and (rid.startswith(val) or short_rid.startswith(val)):
                        matched = True
                        break
                    if mode == "suffix" and (rid == val or rid.endswith(f":id/{val}") or rid.endswith(f"/{val}")):
                        matched = True
                        break
                if not matched:
                    msg = f"Selector grounding FAILED: step {sid}.selectors[{j}] resource_id '{val}' ({mode}) not found in app_map"
                    if is_optional:
                        warnings.append(msg + " (optional step)")
                    else:
                        errors.append(msg)
            elif strat == "desc_or_text":
                mode = sel.get("match", "contains")
                ig = bool(sel.get("ignore_case", True))
                t_needle = sel.get("text")
                d_needle = sel.get("desc")
                if (t_needle and SLOT_RE.search(t_needle)) or (d_needle and SLOT_RE.search(d_needle)):
                    continue

                def _str_match(actual: str, needle: str) -> bool:
                    if not actual or not needle:
                        return False
                    if mode == "exact":
                        return actual.strip().lower() == needle.strip().lower() if ig else actual.strip() == needle.strip()
                    if mode == "regex":
                        flags = re.IGNORECASE if ig else 0
                        try:
                            return re.search(needle, actual, flags) is not None
                        except re.error:
                            return False
                    if mode == "fuzzy_tokens":
                        return matches_fuzzy_tokens(actual, needle)
                    return (needle.lower() in actual.lower()) if ig else (needle in actual)

                matched = False
                for n in nodes:
                    nt = n.get("text", "")
                    nd = n.get("content_desc", "")
                    if (t_needle and (_str_match(nt, t_needle) or _str_match(nd, t_needle))) or (
                        d_needle and _str_match(nd, d_needle)
                    ):
                        matched = True
                        break
                if not matched:
                    # Per step opzionali (es. dismiss modal) solo warning; per obbligatori error bloccante
                    msg = f"Selector grounding FAILED: step {sid}.selectors[{j}] text={t_needle!r} desc={d_needle!r} ({mode}) not found in app_map"
                    if is_optional:
                        warnings.append(msg + " (optional step)")
                    else:
                        errors.append(msg)
    return errors, warnings


def _check_triggers_and_examples(
    pb: dict,
    positive_examples: list[str],
    negative_examples: list[str],
) -> list[str]:
    errors: list[str] = []
    compiled: list[tuple[re.Pattern[str], dict[str, int]]] = []
    for i, trig in enumerate(pb.get("triggers", [])):
        rx = trig.get("regex", "")
        try:
            compiled.append((re.compile(rx, re.IGNORECASE), trig.get("slots", {})))
        except re.error as exc:
            errors.append(f"triggers[{i}].regex failed to compile: {exc}")
    if not compiled:
        return errors

    for pos in positive_examples:
        matched_any = False
        for pat, slots in compiled:
            m = pat.search(pos.strip())
            if m:
                if all(idx <= (m.lastindex or 0) and (m.group(idx) or "").strip() for idx in slots.values()):
                    matched_any = True
                    break
        if not matched_any:
            errors.append(f"Positive example did not match any trigger: {pos!r}")

    for neg in negative_examples:
        for pat, _ in compiled:
            if pat.search(neg.strip()):
                errors.append(f"Negative example unexpectedly matched trigger '{pat.pattern}': {neg!r}")
                break
    return errors


def _check_branching_and_cycles(pb: dict) -> list[str]:
    errors: list[str] = []
    steps = pb.get("steps", [])
    ids = [s.get("id") for s in steps if isinstance(s, dict) and isinstance(s.get("id"), str)]
    id_to_idx = {sid: i for i, sid in enumerate(ids)}

    adj: dict[str, list[str]] = {sid: [] for sid in ids}
    for i, st in enumerate(steps):
        sid = st.get("id")
        if sid not in id_to_idx:
            continue
        on_ok = st.get("on_ok", "next")
        on_fail = st.get("on_fail", "fallback_l2")

        if on_ok == "next":
            if i + 1 < len(ids):
                adj[sid].append(ids[i + 1])
        elif on_ok.startswith("goto:"):
            tgt = on_ok[5:]
            if tgt not in id_to_idx:
                errors.append(f"step {sid} on_ok target '{tgt}' does not exist")
            else:
                adj[sid].append(tgt)

        if on_fail == "skip":
            if i + 1 < len(ids):
                adj[sid].append(ids[i + 1])
        elif on_fail.startswith("goto:"):
            tgt = on_fail[5:]
            if tgt not in id_to_idx:
                errors.append(f"step {sid} on_fail target '{tgt}' does not exist")
            else:
                adj[sid].append(tgt)

    # 3-color DFS cycle detection: 0=unvisited, 1=visiting, 2=done
    state = {sid: 0 for sid in ids}

    def dfs(u: str) -> bool:
        state[u] = 1
        for v in adj[u]:
            if state[v] == 1:
                errors.append(f"Branching cycle detected involving step '{u}' -> '{v}'")
                return True
            if state[v] == 0 and dfs(v):
                return True
        state[u] = 2
        return False

    for sid in ids:
        if state[sid] == 0:
            dfs(sid)
    return errors


def _safety_audit(pb: dict, app_map: dict | None) -> tuple[list[str], list[str], dict]:
    errors: list[str] = []
    warnings: list[str] = []
    adjusted = copy.deepcopy(pb)

    target_pkgs = [p.lower() for p in adjusted.get("target_packages", [])]
    for p in target_pkgs:
        reason = _is_package_blocked(p)
        if reason:
            errors.append(f"Safety block: {reason}")

    must_confirm_reasons: list[str] = []
    if any(any(h in p for h in MESSAGING_PKG_HINTS) for p in target_pkgs):
        must_confirm_reasons.append("messaging_package")

    if SENSITIVE_GOAL_RE.search(adjusted.get("name", "")) or SENSITIVE_GOAL_RE.search(adjusted.get("description", "")):
        must_confirm_reasons.append("sensitive_metadata")

    blocked_rids = set()
    blocked_labels = set()
    if app_map:
        for bn in app_map.get("blocked_nodes", []):
            if bn.get("res_id"):
                blocked_rids.add(bn["res_id"].lower())
                blocked_rids.add(bn["res_id"].split(":id/", 1)[-1].lower())
            if bn.get("text"):
                blocked_labels.add(bn["text"].strip().lower())
            if bn.get("content_desc"):
                blocked_labels.add(bn["content_desc"].strip().lower())

    for st in adjusted.get("steps", []):
        if st.get("action") == "tap":
            for sel in st.get("selectors", []):
                if sel.get("strategy") == "resource_id":
                    val = sel.get("value", "").lower()
                    if val in blocked_rids:
                        must_confirm_reasons.append(f"blocked_node_rid:{val}")
                if sel.get("strategy") == "desc_or_text":
                    for k in ("text", "desc"):
                        val = (sel.get(k) or "").strip().lower()
                        if not val or SLOT_RE.search(val):
                            continue
                        if val in blocked_labels or val in SENSITIVE_SELECTOR_WORDS:
                            must_confirm_reasons.append(f"sensitive_tap:{val}")

    if must_confirm_reasons and not adjusted.get("requires_confirmation", False):
        adjusted["requires_confirmation"] = True
        warnings.append(
            f"Safety audit forced requires_confirmation=true ({', '.join(sorted(set(must_confirm_reasons)))})"
        )

    return errors, warnings, adjusted


def validate_candidate(
    playbook: dict,
    positive_examples: list[str] | None = None,
    negative_examples: list[str] | None = None,
    app_map: dict | None = None,
    schema: dict | None = None,
) -> ValidationResult:
    pb_schema = schema or load_json(DEFAULT_PB_SCHEMA_PATH)
    errors: list[str] = []
    warnings: list[str] = []

    errors.extend(_check_schema(playbook, pb_schema))
    if not errors:
        errors.extend(_check_triggers_and_examples(playbook, positive_examples or [], negative_examples or []))
        errors.extend(_check_branching_and_cycles(playbook))
        if app_map is not None:
            g_errs, g_warns = _check_selector_grounding(playbook, app_map)
            errors.extend(g_errs)
            warnings.extend(g_warns)

    s_errs, s_warns, adjusted = _safety_audit(playbook, app_map)
    errors.extend(s_errs)
    warnings.extend(s_warns)

    return ValidationResult(
        ok=(len(errors) == 0),
        errors=errors,
        warnings=warnings,
        safety_adjusted_playbook=adjusted,
    )


def validate_app_map(app_map: dict, schema: dict | None = None) -> list[str]:
    am_schema = schema or load_json(DEFAULT_AM_SCHEMA_PATH)
    errs: list[str] = []
    if not isinstance(app_map, dict):
        return ["app_map must be object"]
    for req in am_schema["required"]:
        if req not in app_map:
            errs.append(f"Missing required field: {req}")
    if app_map.get("schema_version") != 1:
        errs.append("schema_version must be 1")
    ss = app_map.get("screen_size")
    if not isinstance(ss, list) or len(ss) != 2 or not all(_is_int(x) and x > 0 for x in ss):
        errs.append("screen_size must be [int>0, int>0]")
    caps = app_map.get("l0_capabilities")
    if not isinstance(caps, dict):
        errs.append("l0_capabilities must be object")
    else:
        for k in ("exported_activities", "uri_schemes", "intent_actions"):
            if not isinstance(caps.get(k), list):
                errs.append(f"l0_capabilities.{k} must be list")
    if not isinstance(app_map.get("screens"), dict):
        errs.append("screens must be object")
    for k in ("edges", "blocked_nodes", "notes"):
        if not isinstance(app_map.get(k), list):
            errs.append(f"{k} must be list")
    allowed_notes = set(am_schema["properties"]["notes"]["items"]["enum"])
    for note in app_map.get("notes", []):
        if note not in allowed_notes:
            errs.append(f"Invalid note code: {note!r}")
    return errs
