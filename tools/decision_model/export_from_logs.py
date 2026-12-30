#!/usr/bin/env python3
"""
Estrae candidati di ri-training da `agent_runs.jsonl` (offline, nessun auto-label cieco sui fallimenti).
Deduplica rispetto al dataset seed usando la stessa `normalize_text()` del trainer.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

from train_router import normalize_text

DEFAULT_ADB = r"C:\Android\platform-tools\adb.exe"
DEVICE_LOG_PATH = "/sdcard/Android/data/com.aiandroid.agent/files/logs/agent_runs.jsonl"


def infer_suggested_label(rec: dict) -> tuple[str, bool]:
    """Ritorna (suggested_label, review_required)."""
    status = str(rec.get("status", "")).upper()
    tier = str(rec.get("tier", "")).upper()
    detail = str(rec.get("detail", "")).lower()

    if status != "OK":
        return "UNKNOWN", True

    if tier == "L0":
        if detail.startswith("l0_wifi_") or detail.startswith("l0_bt_"):
            return "SETTINGS_TOGGLE", False
        if detail.startswith("settings_intent"):
            return "SETTINGS_OPEN", False
        if detail.startswith("media_key"):
            return "MEDIA_CTRL", False
        if detail.startswith("volume_adjust"):
            return "VOLUME_CTRL", False
        if detail.startswith("view_uri: geo:"):
            return "NAVIGATE", False
        if detail.startswith("launch_package"):
            return "APP_OPEN", False
        return "UNKNOWN", True

    if tier == "L1":
        if "here_wego_navigate" in detail or "here_wego_go_home" in detail:
            return "NAVIGATE", False
        if "spotify_search_and_play" in detail:
            return "MUSIC_PLAY", False
        return "UNKNOWN", True

    if tier == "L2":
        if "l2_nav_to_l1" in detail or "geo:" in detail or "nav:" in detail:
            return "NAVIGATE", True
        if "draft_ready_send_blocked" in detail:
            return "MSG_DRAFT", True
        return "UNKNOWN", True

    return "UNKNOWN", True


def pull_logs_adb(adb_path: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    proc = subprocess.run([adb_path, "pull", DEVICE_LOG_PATH, str(dest)], capture_output=True, text=True)
    if proc.returncode != 0:
        raise RuntimeError(f"adb pull failed: {proc.stderr.strip() or proc.stdout.strip()}")


def main() -> int:
    ap = argparse.ArgumentParser(description="Export reviewable L1.5 training candidates from agent_runs.jsonl")
    ap.add_argument("--logs", type=Path, help="Percorso locale di agent_runs.jsonl")
    ap.add_argument("--pull-adb", action="store_true", help="Scarica agent_runs.jsonl dal telefono via ADB")
    ap.add_argument("--adb", default=DEFAULT_ADB, help="Percorso adb.exe")
    ap.add_argument("--seed", type=Path, default=Path(__file__).resolve().parent / "seed_dataset_it_en.jsonl")
    ap.add_argument("--out", type=Path, default=Path(__file__).resolve().parent / "artifacts" / "candidates_from_logs.jsonl")
    args = ap.parse_args()

    log_path = args.logs
    if args.pull_adb:
        log_path = Path(__file__).resolve().parent / "artifacts" / "pulled_agent_runs.jsonl"
        try:
            pull_logs_adb(args.adb, log_path)
        except Exception as e:
            print(f"ERRORE pull ADB: {e}", file=sys.stderr)
            return 1

    if log_path is None or not log_path.is_file():
        print(f"File log non trovato: {log_path}", file=sys.stderr)
        return 1

    seen_norm: set[str] = set()
    if args.seed.is_file():
        with args.seed.open("r", encoding="utf-8") as sf:
            for line in sf:
                s = line.strip()
                if not s:
                    continue
                obj = json.loads(s)
                seen_norm.add(normalize_text(obj.get("text", "")))

    candidates: list[dict] = []
    with log_path.open("r", encoding="utf-8") as lf:
        for line in lf:
            s = line.strip()
            if not s:
                continue
            try:
                rec = json.loads(s)
            except json.JSONDecodeError:
                continue
            # Salta gli step granulari L2 (tengono lo stesso goal ripetuto); prendi solo record di riepilogo run
            if "kind" in rec:
                continue
            goal = str(rec.get("goal", "")).strip()
            if not goal:
                continue
            norm = normalize_text(goal)
            if not norm or norm in seen_norm:
                continue
            seen_norm.add(norm)
            suggested, review_req = infer_suggested_label(rec)
            candidates.append({
                "text": goal,
                "suggested_label": suggested,
                "review_required": review_req,
                "source_tier": rec.get("tier", ""),
                "source_status": rec.get("status", ""),
                "source_detail": rec.get("detail", ""),
                "ts": rec.get("ts", 0),
            })

    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("w", encoding="utf-8") as outf:
        for item in candidates:
            outf.write(json.dumps(item, ensure_ascii=False) + "\n")

    print(f"Estratti {len(candidates)} candidati unici -> {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
