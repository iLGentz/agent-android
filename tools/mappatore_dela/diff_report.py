#!/usr/bin/env python3
"""Generazione unified diff leggibile tra playbook candidati e playbook sul telefono."""

from __future__ import annotations

import difflib
import json
import pathlib


def build_diff_report(
    candidate_pb: dict,
    remote_dir: pathlib.Path,
    warnings: list[str] | None = None,
) -> str:
    pb_id = candidate_pb.get("id", "unknown")
    fname = f"{pb_id}.json"
    new_text = json.dumps(candidate_pb, ensure_ascii=False, indent=2) + "\n"
    existing_path = remote_dir / fname

    lines: list[str] = []
    lines.append(f"=== PLAYBOOK: {pb_id} ({fname}) ===")
    lines.append(f"  Nome: {candidate_pb.get('name', '')}")
    lines.append(f"  Target: {', '.join(candidate_pb.get('target_packages', []))}")
    lines.append(f"  Priority: {candidate_pb.get('priority', 100)} | max_steps: {candidate_pb.get('max_steps')} | requires_confirmation: {candidate_pb.get('requires_confirmation')}")
    lines.append(f"  Triggers: {len(candidate_pb.get('triggers', []))} | Steps: {len(candidate_pb.get('steps', []))}")
    if warnings:
        lines.append("  WARNINGS:")
        for w in warnings:
            lines.append(f"    - {w}")

    if existing_path.is_file():
        old_text = existing_path.read_text(encoding="utf-8")
        diff = list(difflib.unified_diff(
            old_text.splitlines(keepends=True),
            new_text.splitlines(keepends=True),
            fromfile=f"remote/{fname}",
            tofile=f"candidate/{fname}",
        ))
        if diff:
            lines.append("  DIFF:")
            lines.extend("  " + d.rstrip("\r\n") for d in diff)
        else:
            lines.append("  [IDENTICO al playbook già presente sul dispositivo]")
    else:
        lines.append("  [NUOVO PLAYBOOK - non presente sul dispositivo]")
        for ln in new_text.splitlines()[:80]:
            lines.append("  + " + ln)
        if len(new_text.splitlines()) > 80:
            lines.append("  + ... (troncato)")
    return "\n".join(lines)
