#!/usr/bin/env python3
"""Test unitari stdlib per validator.py (Mappatore_dela)."""

from __future__ import annotations

import copy
import json
import pathlib
import sys
import unittest

HERE = pathlib.Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from validator import validate_app_map, validate_candidate

PLAYBOOKS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "playbooks"


def _sample_app_map(pkg: str = "org.fdroid.fdroid") -> dict:
    return {
        "schema_version": 1,
        "package_name": pkg,
        "app_label": "F-Droid",
        "version_code": 1020000,
        "last_update_time": 1700000000000,
        "captured_at": "2026-12-29T16:00:00Z",
        "screen_size": [1080, 2400],
        "l0_capabilities": {
            "exported_activities": [".views.main.MainActivity"],
            "uri_schemes": [],
            "intent_actions": ["android.intent.action.MAIN"],
        },
        "screens": {
            "abcd1234abcd1234": {
                "class_name": "MainActivity",
                "opaque_markers": [],
                "pruned_dsl": "APP org.fdroid.fdroid",
                "nodes": [
                    {
                        "role": "BTN",
                        "res_id": "org.fdroid.fdroid:id/action_search",
                        "text": "",
                        "content_desc": "Search",
                        "class_name": "android.widget.Button",
                        "clickable": True,
                        "editable": False,
                        "scrollable": False,
                        "enabled": True,
                        "bounds_rel": [0.8, 0.04, 0.95, 0.1],
                    },
                    {
                        "role": "TAB",
                        "res_id": "org.fdroid.fdroid:id/categories",
                        "text": "Categories",
                        "content_desc": "Categories",
                        "class_name": "android.widget.TextView",
                        "clickable": True,
                        "editable": False,
                        "scrollable": False,
                        "enabled": True,
                        "bounds_rel": [0.2, 0.9, 0.4, 0.98],
                    },
                ],
            }
        },
        "edges": [],
        "blocked_nodes": [
            {
                "ui_hash": "abcd1234abcd1234",
                "role": "BTN",
                "res_id": "org.fdroid.fdroid:id/btn_send",
                "text": "Send",
                "content_desc": "Send",
                "reason": "ANTI_DAMAGE:send",
            }
        ],
        "notes": [],
    }


def _valid_pb() -> dict:
    return {
        "schema_version": 1,
        "id": "fdroid_open_categories",
        "name": "F-Droid — Apri Categorie",
        "description": "Apre la scheda Categories su F-Droid.",
        "priority": 100,
        "target_packages": ["org.fdroid.fdroid"],
        "triggers": [
            {"regex": "^(?:apri|open)\\s+(?:le\\s+)?(?:categorie|categories)\\s+(?:su\\s+|on\\s+)?f-?droid$"}
        ],
        "requires_confirmation": False,
        "max_steps": 4,
        "launch": {"type": "package", "package": "org.fdroid.fdroid", "wait_ready_ms": 3000},
        "steps": [
            {
                "id": "tap_categories",
                "action": "tap",
                "selectors": [
                    {"strategy": "resource_id", "value": "categories", "match": "suffix"},
                    {"strategy": "desc_or_text", "text": "Categories", "match": "exact"},
                ],
                "wait_event_ms": 1500,
                "on_ok": "done",
                "on_fail": "fallback_l2",
            }
        ],
    }


class TestValidator(unittest.TestCase):
    def test_real_bundled_playbooks_pass_schema_and_branching(self) -> None:
        for name in ("here_wego_navigate.json", "spotify_search_and_play.json", "telegram_draft_message.json"):
            pb = json.loads((PLAYBOOKS_DIR / name).read_text(encoding="utf-8"))
            vr = validate_candidate(pb)
            self.assertTrue(vr.ok, f"{name} failed: {vr.errors}")

    def test_hallucinated_resource_id_rejected(self) -> None:
        pb = _valid_pb()
        pb["steps"][0]["selectors"] = [{"strategy": "resource_id", "value": "does_not_exist_xyz", "match": "suffix"}]
        vr = validate_candidate(pb, app_map=_sample_app_map())
        self.assertFalse(vr.ok)
        self.assertTrue(any("Selector grounding FAILED" in e for e in vr.errors))

    def test_goto_cycle_rejected(self) -> None:
        pb = _valid_pb()
        pb["steps"] = [
            {
                "id": "step_a",
                "action": "tap",
                "selectors": [{"strategy": "desc_or_text", "text": "Categories", "match": "exact"}],
                "on_ok": "goto:step_b",
                "on_fail": "fallback_l2",
            },
            {
                "id": "step_b",
                "action": "tap",
                "selectors": [{"strategy": "desc_or_text", "desc": "Search", "match": "exact"}],
                "on_ok": "goto:step_a",
                "on_fail": "fallback_l2",
            },
        ]
        vr = validate_candidate(pb)
        self.assertFalse(vr.ok)
        self.assertTrue(any("cycle" in e.lower() for e in vr.errors))

    def test_messaging_playbook_forces_requires_confirmation_true(self) -> None:
        pb = _valid_pb()
        pb["target_packages"] = ["org.telegram.messenger"]
        pb["launch"]["package"] = "org.telegram.messenger"
        pb["requires_confirmation"] = False
        vr = validate_candidate(pb)
        self.assertTrue(vr.ok, vr.errors)
        assert vr.safety_adjusted_playbook is not None
        self.assertTrue(vr.safety_adjusted_playbook["requires_confirmation"])
        self.assertTrue(any("requires_confirmation=true" in w for w in vr.warnings))

    def test_blocked_magisk_package_rejected(self) -> None:
        pb = _valid_pb()
        pb["target_packages"] = ["com.topjohnwu.magisk"]
        vr = validate_candidate(pb)
        self.assertFalse(vr.ok)
        self.assertTrue(any("magisk" in e.lower() for e in vr.errors))

    def test_negative_example_match_rejected(self) -> None:
        pb = _valid_pb()
        vr = validate_candidate(
            pb,
            positive_examples=["apri categorie su F-Droid", "open categories on fdroid"],
            negative_examples=["apri categorie su F-Droid"],
        )
        self.assertFalse(vr.ok)
        self.assertTrue(any("Negative example" in e for e in vr.errors))

    def test_positive_example_match_passes(self) -> None:
        pb = _valid_pb()
        vr = validate_candidate(
            pb,
            positive_examples=["apri categorie su F-Droid", "open categories on fdroid"],
            negative_examples=["apri wifi", "metti musica su spotify"],
            app_map=_sample_app_map(),
        )
        self.assertTrue(vr.ok, vr.errors)

    def test_validate_app_map_sample(self) -> None:
        errs = validate_app_map(_sample_app_map())
        self.assertEqual(errs, [])
        bad = copy.deepcopy(_sample_app_map())
        bad["notes"] = ["UNKNOWN_NOTE"]
        self.assertTrue(validate_app_map(bad))


if __name__ == "__main__":
    unittest.main()
