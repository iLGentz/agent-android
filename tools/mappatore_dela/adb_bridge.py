#!/usr/bin/env python3
"""Bridge ADB per Mappatore_dela (comunicazione con com.aiandroid.agent via broadcast protetti DUMP)."""

from __future__ import annotations

import json
import pathlib
import subprocess
import time


class AdbError(RuntimeError):
    pass


class AdbBridge:
    def __init__(self, adb_exe: str, remote_base: str) -> None:
        self.adb_exe = adb_exe
        self.remote_base = remote_base.rstrip("/")
        self.receiver = "com.aiandroid.agent/.service.AgentCommandReceiver"

    def _run(self, *args: str, timeout: int = 30, check: bool = True) -> subprocess.CompletedProcess[str]:
        cmd = [self.adb_exe, *args]
        proc = subprocess.run(
            cmd,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
        if check and proc.returncode != 0:
            raise AdbError(f"ADB failed ({proc.returncode}): {' '.join(cmd)}\n{proc.stderr.strip()}")
        return proc

    def check_device(self) -> str:
        proc = self._run("devices")
        devices = []
        for line in proc.stdout.splitlines()[1:]:
            parts = line.strip().split()
            if len(parts) >= 2 and parts[1] == "device":
                devices.append(parts[0])
        if not devices:
            raise AdbError("Nessun dispositivo Android collegato via ADB (stato 'device').")
        return devices[0]

    def trigger_list_apps(self) -> None:
        self._run("shell", f"am broadcast -a com.aiandroid.agent.ACTION_LIST_APPS -n {self.receiver}")

    def trigger_analyze_app(self, pkg: str, max_screens: int) -> None:
        safe_pkg = pkg.replace("'", "")
        self._run(
            "shell",
            f"am broadcast -a com.aiandroid.agent.ACTION_ANALYZE_APP -n {self.receiver} --es pkg '{safe_pkg}' --ei max_screens {int(max_screens)}",
        )

    def trigger_stop(self) -> None:
        self._run("shell", f"am broadcast -a com.aiandroid.agent.ACTION_STOP -n {self.receiver}", check=False)

    def read_remote_json(self, remote_path: str) -> dict | None:
        proc = self._run("shell", f"cat '{remote_path}' 2>/dev/null", check=False)
        raw = proc.stdout.strip()
        if not raw or not raw.startswith("{"):
            return None
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            return None

    def poll_status(self, pkg: str, timeout_s: int = 180, poll_interval_s: float = 1.5) -> dict:
        status_path = f"{self.remote_base}/app_maps/_status.json"
        deadline = time.time() + timeout_s
        last_seen = ""
        try:
            while time.time() < deadline:
                st = self.read_remote_json(status_path)
                if st and st.get("pkg") == pkg:
                    status = st.get("status", "")
                    screens = st.get("screens_count", 0)
                    note = st.get("note", "")
                    sig = f"{status}|{screens}|{note}"
                    if sig != last_seen:
                        print(f"  [STATUS] {status} | pkg={pkg} | screens={screens} | {note}")
                        last_seen = sig
                    if status in ("DONE", "STOPPED", "ERROR", "BLOCKED", "THERMAL_ABORT"):
                        return st
                time.sleep(poll_interval_s)
        except KeyboardInterrupt:
            print("\n  [CTRL+C] Invio ACTION_STOP al telefono...")
            self.trigger_stop()
            for _ in range(8):
                time.sleep(0.8)
                st = self.read_remote_json(status_path)
                if st and st.get("pkg") == pkg and st.get("status") in ("STOPPED", "DONE", "THERMAL_ABORT", "ERROR"):
                    return st
            return {"status": "STOPPED", "pkg": pkg, "note": "CTRL_C"}
        raise AdbError(f"Timeout polling _status.json dopo {timeout_s}s per {pkg}")

    def pull_file(self, remote_path: str, local_path: pathlib.Path) -> pathlib.Path:
        local_path.parent.mkdir(parents=True, exist_ok=True)
        self._run("pull", remote_path, str(local_path))
        return local_path

    def pull_index(self, local_path: pathlib.Path, wait_s: float = 10.0) -> dict:
        remote = f"{self.remote_base}/app_maps/_index.json"
        deadline = time.time() + wait_s
        prev_mtime = self._run("shell", f"stat -c %Y '{remote}' 2>/dev/null", check=False).stdout.strip()
        self.trigger_list_apps()
        while time.time() < deadline:
            time.sleep(0.6)
            cur_mtime = self._run("shell", f"stat -c %Y '{remote}' 2>/dev/null", check=False).stdout.strip()
            if cur_mtime and cur_mtime != prev_mtime:
                break
        self.pull_file(remote, local_path)
        return json.loads(local_path.read_text(encoding="utf-8"))

    def pull_app_map(self, pkg: str, local_path: pathlib.Path) -> dict:
        remote = f"{self.remote_base}/app_maps/{pkg}.json"
        self.pull_file(remote, local_path)
        return json.loads(local_path.read_text(encoding="utf-8"))

    def pull_existing_playbooks(self, dest_dir: pathlib.Path) -> list[pathlib.Path]:
        dest_dir.mkdir(parents=True, exist_ok=True)
        remote_dir = f"{self.remote_base}/playbooks"
        proc = self._run("shell", f"ls -1 '{remote_dir}'/*.json 2>/dev/null", check=False)
        pulled = []
        for line in proc.stdout.splitlines():
            rpath = line.strip()
            if not rpath.endswith(".json"):
                continue
            name = rpath.rsplit("/", 1)[-1]
            lp = dest_dir / name
            self._run("pull", rpath, str(lp), check=False)
            if lp.is_file():
                pulled.append(lp)
        return pulled

    def push_playbook(self, local_path: pathlib.Path, remote_name: str | None = None) -> str:
        fname = remote_name or local_path.name
        remote = f"{self.remote_base}/playbooks/{fname}"
        self._run("push", str(local_path), remote)
        self._run("shell", f"chmod 0666 '{remote}'", check=False)
        return remote

    def dump_status(self) -> str:
        self._run("logcat", "-c", check=False)
        self._run("shell", f"am broadcast -a com.aiandroid.agent.ACTION_DUMP_STATUS -n {self.receiver}")
        time.sleep(1.0)
        return self._run("logcat", "-d", "-s", "AgentCmdReceiver", check=False).stdout
