#!/usr/bin/env python3
"""
Runner OpenCode v2.2.0 locale (nessuna API key nel repo, zero --auto).
- Risolve `opencode` via shutil.which (Windows: opencode.CMD).
- Esegue sempre con `stdin=subprocess.DEVNULL` per evitare hang CLI su Windows.
- Parsa lo stream NDJSON (`type == "text"` / `type == "error"`).
- Integra validator.py con fino a 2 retry re-iniettando gli errori esatti.
"""

from __future__ import annotations

import json
import pathlib
import re
import shutil
import subprocess
from dataclasses import dataclass

from validator import DEFAULT_PB_SCHEMA_PATH, ValidationResult, load_json, validate_candidate

HERE = pathlib.Path(__file__).resolve().parent
DEFAULT_PROMPT_PATH = HERE / "prompts" / "synthesize_playbook.md"


@dataclass
class GenerationOutcome:
    ok: bool
    candidates: list[dict]
    validations: list[ValidationResult]
    raw_responses: list[str]
    errors: list[str]
    exported_prompt_path: pathlib.Path | None = None


def extract_json_object(raw_text: str) -> dict:
    s = raw_text.strip()
    if not s:
        raise ValueError("Risposta OpenCode vuota")
    # 1. Prova fence ```json ... ```
    fence = re.search(r"```(?:json)?\s*(\{.*\})\s*```", s, re.DOTALL)
    if fence:
        s = fence.group(1).strip()
    # 2. Prova parse diretto o slice tra prima '{' e ultima '}'
    try:
        obj = json.loads(s)
        if isinstance(obj, dict):
            return obj
    except json.JSONDecodeError:
        pass
    first = s.find("{")
    last = s.rfind("}")
    if first >= 0 and last > first:
        obj = json.loads(s[first : last + 1])
        if isinstance(obj, dict):
            return obj
    raise ValueError(f"Impossibile estrarre un oggetto JSON valido dalla risposta (len={len(raw_text)})")


def parse_opencode_ndjson(stdout: str) -> tuple[str, list[str]]:
    chunks: list[str] = []
    errors: list[str] = []
    for line in stdout.splitlines():
        s = line.strip()
        if not s:
            continue
        try:
            ev = json.loads(s)
        except json.JSONDecodeError:
            continue
        etype = ev.get("type")
        if etype == "text":
            part = ev.get("part") or {}
            txt = part.get("text")
            if isinstance(txt, str):
                chunks.append(txt)
        elif etype == "error":
            err = ev.get("error") or {}
            msg = err.get("message") if isinstance(err, dict) else str(err)
            errors.append(msg or json.dumps(ev, ensure_ascii=False))
    return "".join(chunks).strip(), errors


def build_prompt_text(
    app_map: dict,
    feedback_errors: list[str] | None = None,
    compact_retry: bool = False,
) -> str:
    base_instructions = DEFAULT_PROMPT_PATH.read_text(encoding="utf-8").strip()
    parts = [
        base_instructions,
        "",
        f"Target package: {app_map.get('package_name')} ({app_map.get('app_label')})",
        f"L0 capabilities: {json.dumps(app_map.get('l0_capabilities', {}), ensure_ascii=False)}",
        f"Screen count: {len(app_map.get('screens', {}))} | Blocked nodes: {len(app_map.get('blocked_nodes', []))}",
    ]
    if feedback_errors:
        parts.append("")
        parts.append("CORREGGE I SEGUENTI ERRORI DEL VALIDATORE DETERMINISTICO DAL TENTATIVO PRECEDENTE:")
        for e in feedback_errors:
            parts.append(f"- {e}")
        if compact_retry:
            parts.append("Restituisci 1 solo playbook semplice, valido e completamente grounded sull'app_map allegato.")
    return "\n".join(parts)


def resolve_opencode_executable(opencode_exe: str) -> str:
    found = shutil.which(opencode_exe) or opencode_exe
    p = pathlib.Path(found)
    # Su Windows evita il wrapper opencode.CMD (che tronca/blocca argomenti multilinea in cmd.exe)
    if p.suffix.lower() in (".cmd", ".bat", ".ps1"):
        direct = p.parent / "node_modules" / "@opencode" / "cli" / "bin" / "opencode.exe"
        if direct.is_file():
            return str(direct)
    return str(found)


def build_compact_app_map(app_map: dict) -> dict:
    return {
        "package_name": app_map.get("package_name"),
        "app_label": app_map.get("app_label"),
        "l0_capabilities": app_map.get("l0_capabilities", {}),
        "blocked_nodes": app_map.get("blocked_nodes", []),
        "notes": app_map.get("notes", []),
        "screens": {
            h: {
                "class_name": s.get("class_name", ""),
                "nodes": [
                    {
                        k: v for k, v in n.items()
                        if k in ("role", "res_id", "text", "content_desc", "clickable", "editable", "bounds_rel")
                        and v not in ("", False)
                    }
                    for n in s.get("nodes", [])
                    if n.get("res_id") or n.get("text") or n.get("content_desc") or n.get("editable")
                ],
            }
            for h, s in app_map.get("screens", {}).items()
        },
        "edges": app_map.get("edges", []),
    }


def run_opencode_once(
    opencode_exe: str,
    model: str | None,
    attachments: list[pathlib.Path],
    prompt_text: str,
    timeout_s: int = 90,
) -> tuple[str, list[str]]:
    resolved = resolve_opencode_executable(opencode_exe)
    cmd = [resolved, "run", "--standalone", "--format", "json"]
    if model:
        cmd.extend(["-m", model])
    for att in attachments:
        cmd.extend(["--file", str(att)])
    cmd.append(prompt_text)

    proc = subprocess.run(
        cmd,
        stdin=subprocess.DEVNULL,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout_s,
    )
    text, nd_errors = parse_opencode_ndjson(proc.stdout)
    if proc.returncode != 0:
        err_msg = "; ".join(nd_errors) if nd_errors else (proc.stderr.strip()[-400:] or f"exit={proc.returncode}")
        return text, [f"opencode exit {proc.returncode}: {err_msg}"]
    return text, nd_errors


def synthesize_and_validate(
    app_map_path: pathlib.Path,
    out_dir: pathlib.Path,
    opencode_exe: str = "opencode",
    model: str | None = None,
    schema_path: pathlib.Path = DEFAULT_PB_SCHEMA_PATH,
    max_retries: int = 2,
    export_prompt_only: bool = False,
) -> GenerationOutcome:
    out_dir.mkdir(parents=True, exist_ok=True)
    app_map = load_json(app_map_path)
    schema = load_json(schema_path)

    if export_prompt_only:
        task_md = out_dir / "task.md"
        task_text = (
            build_prompt_text(app_map)
            + "\n\n## app_map allegato\n```json\n"
            + json.dumps(app_map, ensure_ascii=False, indent=2)
            + "\n```\n"
        )
        task_md.write_text(task_text, encoding="utf-8")
        return GenerationOutcome(
            ok=True,
            candidates=[],
            validations=[],
            raw_responses=[],
            errors=[],
            exported_prompt_path=task_md,
        )

    compact_path = out_dir / "compact_map.json"
    compact_path.write_text(
        json.dumps(build_compact_app_map(app_map), ensure_ascii=False, separators=(",", ":")),
        encoding="utf-8",
    )
    feedback_errors: list[str] = []
    raw_responses: list[str] = []

    for attempt in range(max_retries + 1):
        prompt = build_prompt_text(app_map, feedback_errors or None, compact_retry=(attempt >= 1))
        instructions_path = out_dir / f"instructions_attempt_{attempt + 1}.md"
        instructions_path.write_text(prompt, encoding="utf-8")
        attachments = [instructions_path, compact_path, schema_path]
        one_line_msg = (
            "Follow instructions_attempt file strictly using compact_map.json and playbook_l1.schema.json. "
            "Do NOT call tools. Reply ONLY with the valid JSON object {\"playbooks\":[...]}."
        )
        print(f"  [OPENCODE] Tentativo {attempt + 1}/{max_retries + 1} (model={model or 'default'})...")
        raw_text, run_errors = run_opencode_once(opencode_exe, model, attachments, one_line_msg)
        raw_responses.append(raw_text)
        (out_dir / f"raw_attempt_{attempt + 1}.txt").write_text(raw_text, encoding="utf-8")

        if run_errors and not raw_text:
            feedback_errors = run_errors
            print(f"  [OPENCODE ERROR] {'; '.join(run_errors)}")
            continue

        try:
            payload = extract_json_object(raw_text)
        except Exception as exc:
            feedback_errors = [f"JSON parse error: {exc}"]
            print(f"  [PARSE ERROR] {exc}")
            continue

        items = payload.get("playbooks")
        if not isinstance(items, list) or not items:
            feedback_errors = ["Root JSON must contain non-empty 'playbooks' array"]
            print(f"  [SCHEMA ERROR] {feedback_errors[0]}")
            continue

        valid_candidates: list[dict] = []
        validations: list[ValidationResult] = []
        all_errs: list[str] = []
        for idx, item in enumerate(items):
            if not isinstance(item, dict) or not isinstance(item.get("playbook"), dict):
                all_errs.append(f"playbooks[{idx}] must contain object 'playbook'")
                continue
            pb = item["playbook"]
            pos = item.get("positive_examples") if isinstance(item.get("positive_examples"), list) else []
            neg = item.get("negative_examples") if isinstance(item.get("negative_examples"), list) else []
            vr = validate_candidate(pb, pos, neg, app_map=app_map, schema=schema)
            validations.append(vr)
            if vr.ok and vr.safety_adjusted_playbook is not None:
                valid_candidates.append({
                    "playbook": vr.safety_adjusted_playbook,
                    "positive_examples": pos,
                    "negative_examples": neg,
                    "warnings": vr.warnings,
                })
            else:
                all_errs.extend(f"[{pb.get('id', f'#{idx}')}] {e}" for e in vr.errors)

        if valid_candidates and not all_errs:
            saved_bundle = {
                "package_name": app_map.get("package_name"),
                "model": model or "default",
                "candidates": valid_candidates,
            }
            (out_dir / "candidates.json").write_text(
                json.dumps(saved_bundle, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            for c in valid_candidates:
                pb_id = c["playbook"]["id"]
                (out_dir / f"{pb_id}.json").write_text(
                    json.dumps(c["playbook"], ensure_ascii=False, indent=2) + "\n",
                    encoding="utf-8",
                )
            return GenerationOutcome(
                ok=True,
                candidates=valid_candidates,
                validations=validations,
                raw_responses=raw_responses,
                errors=[],
            )

        feedback_errors = all_errs
        print(f"  [VALIDATOR REJECT] {len(all_errs)} errori:")
        for e in all_errs[:10]:
            print(f"    - {e}")

    return GenerationOutcome(
        ok=False,
        candidates=[],
        validations=[],
        raw_responses=raw_responses,
        errors=feedback_errors or ["Generation failed"],
    )
