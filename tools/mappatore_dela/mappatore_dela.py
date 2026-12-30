#!/usr/bin/env python3
"""CLI principale di Mappatore_dela (Python 3.14 stdlib + ADB + opencode v2.2.0)."""

from __future__ import annotations

import argparse
import json
import pathlib
import sys

HERE = pathlib.Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from adb_bridge import AdbBridge
from diff_report import build_diff_report
from opencode_runner import synthesize_and_validate
from validator import load_json, validate_app_map, validate_candidate

STATE_DIR = HERE / "state"
CONFIG_PATH = HERE / "config.json"


def load_config() -> dict:
    return json.loads(CONFIG_PATH.read_text(encoding="utf-8"))


def make_bridge(cfg: dict) -> AdbBridge:
    return AdbBridge(cfg["adb_exe"], cfg["remote_base"])


def cmd_scan(cfg: dict) -> int:
    bridge = make_bridge(cfg)
    dev = bridge.check_device()
    print(f"Dispositivo ADB: {dev}")
    idx_path = STATE_DIR / "index.json"
    idx = bridge.pull_index(idx_path)
    excludes = set(cfg.get("exclude_packages", []))
    apps = [a for a in idx.get("apps", []) if a.get("package_name") not in excludes]
    print(f"\nApp trovate ({len(apps)}) -> {idx_path}")
    for i, a in enumerate(apps, 1):
        caps = a.get("l0_capabilities", {})
        schemes = ",".join(caps.get("uri_schemes", [])) or "-"
        print(f"  {i:2d}. [{a.get('status','?'):10s}] {a.get('app_label',''):24s} {a.get('package_name','')} (v{a.get('version_code',0)}, uri={schemes})")
    return 0


def cmd_map(cfg: dict, pkg: str, max_screens: int | None) -> int:
    bridge = make_bridge(cfg)
    bridge.check_device()
    ms = max_screens if max_screens is not None else int(cfg.get("default_max_screens", 12))
    print(f"Avvio analisi offline su {pkg} (max_screens={ms})...")
    bridge.trigger_analyze_app(pkg, ms)
    st = bridge.poll_status(pkg, timeout_s=180)
    print(f"Stato finale: {st.get('status')} | screens={st.get('screens_count')} | note={st.get('note')}")
    local_map = STATE_DIR / "maps" / f"{pkg}.json"
    am = bridge.pull_app_map(pkg, local_map)
    errs = validate_app_map(am)
    print(f"Mappa salvata: {local_map} | screens={len(am.get('screens', {}))} edges={len(am.get('edges', []))} blocked={len(am.get('blocked_nodes', []))}")
    if errs:
        print("ATTENZIONE errori schema app_map:")
        for e in errs:
            print(f"  - {e}")
        return 1
    return 0


def cmd_generate(cfg: dict, pkg: str, model: str | None, export_prompt: bool) -> int:
    local_map = STATE_DIR / "maps" / f"{pkg}.json"
    if not local_map.is_file():
        print(f"Mappa non trovata: {local_map}. Esegui prima 'map {pkg}'.")
        return 1
    out_dir = STATE_DIR / "candidates" / pkg
    eff_model = model if model is not None else (cfg.get("model") or None)
    outcome = synthesize_and_validate(
        app_map_path=local_map,
        out_dir=out_dir,
        opencode_exe=cfg.get("opencode_exe", "opencode"),
        model=eff_model,
        export_prompt_only=export_prompt,
    )
    if export_prompt:
        print(f"Prompt esportato in: {outcome.exported_prompt_path}")
        return 0
    if not outcome.ok:
        print("Generazione/validazione FALLITA:")
        for e in outcome.errors:
            print(f"  - {e}")
        return 1
    print(f"\nGenerati e validati {len(outcome.candidates)} playbook in {out_dir}:")
    for c in outcome.candidates:
        pb = c["playbook"]
        print(f"  - {pb['id']}.json (steps={len(pb['steps'])}, confirm={pb['requires_confirmation']})")
        for w in c.get("warnings", []):
            print(f"      WARN: {w}")
    return 0


def cmd_validate(cfg: dict, pkg: str) -> int:
    local_map = STATE_DIR / "maps" / f"{pkg}.json"
    bundle_path = STATE_DIR / "candidates" / pkg / "candidates.json"
    if not bundle_path.is_file():
        print(f"Bundle candidati non trovato: {bundle_path}")
        return 1
    app_map = load_json(local_map) if local_map.is_file() else None
    bundle = load_json(bundle_path)
    all_ok = True
    for c in bundle.get("candidates", []):
        pb = c["playbook"]
        vr = validate_candidate(
            pb,
            c.get("positive_examples", []),
            c.get("negative_examples", []),
            app_map=app_map,
        )
        print(f"[{pb.get('id')}] ok={vr.ok}")
        for w in vr.warnings:
            print(f"  WARN: {w}")
        for e in vr.errors:
            print(f"  ERR:  {e}")
        if not vr.ok:
            all_ok = False
    return 0 if all_ok else 1


def cmd_push(cfg: dict, pkg: str, assume_yes: bool) -> int:
    bundle_path = STATE_DIR / "candidates" / pkg / "candidates.json"
    if not bundle_path.is_file():
        print(f"Bundle candidati non trovato: {bundle_path}")
        return 1
    bundle = load_json(bundle_path)
    bridge = make_bridge(cfg)
    bridge.check_device()
    remote_dir = STATE_DIR / "remote_playbooks"
    bridge.pull_existing_playbooks(remote_dir)

    cand_dir = STATE_DIR / "candidates" / pkg
    to_push: list[pathlib.Path] = []
    for c in bundle.get("candidates", []):
        pb = c["playbook"]
        print()
        print(build_diff_report(pb, remote_dir, warnings=c.get("warnings")))
        pb_file = cand_dir / f"{pb['id']}.json"
        if not pb_file.is_file():
            pb_file.write_text(json.dumps(pb, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        to_push.append(pb_file)

    if not assume_yes:
        ans = input("\nConfermi il push di questi playbook sul telefono? [y/N]: ").strip().lower()
        if ans != "y":
            print("Push annullato.")
            return 0

    for f in to_push:
        rpath = bridge.push_playbook(f)
        print(f"  [PUSHED] {f.name} -> {rpath}")
    print("\nHot-reload attivo sul dispositivo. Stato attuale:")
    print(bridge.dump_status())
    return 0


def cmd_sync(cfg: dict, pkg: str | None, max_screens: int | None, model: str | None, assume_yes: bool) -> int:
    rc = cmd_scan(cfg)
    if rc != 0:
        return rc
    target = pkg
    if not target:
        idx = load_json(STATE_DIR / "index.json")
        excludes = set(cfg.get("exclude_packages", []))
        pending = [a for a in idx.get("apps", []) if a.get("package_name") not in excludes and a.get("status") in ("NEW", "UPDATED")]
        if not pending:
            print("\nTutte le app sono già UP_TO_DATE.")
            return 0
        choice = input("\nInserisci il package da mappare (Invio per annullare): ").strip()
        if not choice:
            return 0
        target = choice
    if cmd_map(cfg, target, max_screens) != 0:
        return 1
    if cmd_generate(cfg, target, model, export_prompt=False) != 0:
        return 1
    if cmd_validate(cfg, target) != 0:
        return 1
    return cmd_push(cfg, target, assume_yes=assume_yes)


def main() -> int:
    parser = argparse.ArgumentParser(prog="mappatore_dela", description="Generatore e validatore playbook L1 offline per com.aiandroid.agent")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("scan", help="Interroga le app launcher dal telefono via ADB")

    p_map = sub.add_parser("map", help="Esegue il crawl offline on-device e scarica app_map")
    p_map.add_argument("pkg")
    p_map.add_argument("--max-screens", type=int, default=None)

    p_gen = sub.add_parser("generate", help="Genera e valida playbook L1 tramite opencode locale")
    p_gen.add_argument("pkg")
    p_gen.add_argument("--model", default=None)
    p_gen.add_argument("--export-prompt", action="store_true")

    p_val = sub.add_parser("validate", help="Rivalida i candidati locali")
    p_val.add_argument("pkg")

    p_push = sub.add_parser("push", help="Mostra diff e carica i playbook sul telefono (hot-reload)")
    p_push.add_argument("pkg")
    p_push.add_argument("--yes", action="store_true")

    p_sync = sub.add_parser("sync", help="Flusso guidato end-to-end: scan -> map -> generate -> validate -> push")
    p_sync.add_argument("--pkg", default=None)
    p_sync.add_argument("--max-screens", type=int, default=None)
    p_sync.add_argument("--model", default=None)
    p_sync.add_argument("--yes", action="store_true")

    args = parser.parse_args()
    cfg = load_config()
    if args.cmd == "scan":
        return cmd_scan(cfg)
    if args.cmd == "map":
        return cmd_map(cfg, args.pkg, args.max_screens)
    if args.cmd == "generate":
        return cmd_generate(cfg, args.pkg, args.model, args.export_prompt)
    if args.cmd == "validate":
        return cmd_validate(cfg, args.pkg)
    if args.cmd == "push":
        return cmd_push(cfg, args.pkg, args.yes)
    if args.cmd == "sync":
        return cmd_sync(cfg, args.pkg, args.max_screens, args.model, args.yes)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
