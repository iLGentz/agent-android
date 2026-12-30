# Test suite live completa per Process 2 (libagent_worker.so) su Samsung Galaxy A51 (Exynos 9611).
# Verifica on-device:
#   1. Zero SIGILL (--version)
#   2. Permessi UDS 0700 dir / 0600 socket + SO_PEERCRED
#   3. Cold health (idle_unloaded, RSS minimo)
#   4. Infer #1 (load on-demand + prefix cache build + GBNF su settings_search)
#   5. Infer #2 (warm prefix_cache_hit=true su here_nav -> misura risparmio prefill_ms!)
#   6. Infer #3 (parse_intent + thermal throttle threads=4 cpu_mask=0xf0)
#   7. Out-of-band cancel mid-prefill via ggml_abort_callback (ERR_CANCELLED)
#   8. Unload esplicito + verifica rilascio RSS
#   9. Auto-unload dopo inattivita (--idle-sec 8)
#  10. Shutdown ordinato + verifica unlink socket

param(
    [string]$AdbExe = "C:\Android\platform-tools\adb.exe",
    [string]$BuildDir = "C:\AI\aiandroid\build-worker-armv8.0",
    [string]$GbnfFile = "C:\AI\aiandroid\specs\action.gbnf",
    [string]$DumpsDir = "C:\AI\aiandroid\tools\termux_mvp\live_dumps",
    [string]$ModelName = "LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf"
)

$ErrorActionPreference = "Stop"
$remote = "/data/local/tmp/aiandroid_bench"
$sockDir = "$remote/ipc"
$sock = "$sockDir/worker.sock"

Write-Host "=== [1/10] Push libagent_worker.so + uds_probe + action.gbnf ==="
& $AdbExe shell "mkdir -p $remote && rm -rf $sockDir" | Out-Null
& $AdbExe push (Join-Path $BuildDir "libagent_worker.so") "$remote/libagent_worker.so"
& $AdbExe push (Join-Path $BuildDir "uds_probe") "$remote/uds_probe"
& $AdbExe push $GbnfFile "$remote/action.gbnf"
& $AdbExe shell "chmod 0755 $remote/libagent_worker.so $remote/uds_probe" | Out-Null

Write-Host "=== [2/10] Smoke test anti-SIGILL ==="
& $AdbExe shell "$remote/libagent_worker.so --version"
if ($LASTEXITCODE -ne 0) { throw "Smoke test fallito (rc=$LASTEXITCODE)" }

# Prepara UI prunate reali dai dump A51
$uiSettings = (python c:\AI\aiandroid\tools\termux_mvp\prune_ui.py (Join-Path $DumpsDir "ui_settings.xml") --goal "Cerca nelle impostazioni di sistema" --format text) -join "`n"
$uiHere     = (python c:\AI\aiandroid\tools\termux_mvp\prune_ui.py (Join-Path $DumpsDir "ui_here.xml")     --goal "Naviga verso Piazza Duomo Milano"    --format text) -join "`n"
$uiSpotify  = (python c:\AI\aiandroid\tools\termux_mvp\prune_ui.py (Join-Path $DumpsDir "ui_spotify.xml")  --goal "Premi Play per avviare la musica"    --format text) -join "`n"

function Build-ReqFile($name, $obj) {
    $json = ($obj | ConvertTo-Json -Depth 5 -Compress)
    $lf = Join-Path $env:TEMP "wreq_$name.json"
    [System.IO.File]::WriteAllText($lf, $json, (New-Object System.Text.UTF8Encoding($false)))
    & $AdbExe push $lf "$remote/req_$name.json" | Out-Null
}

Build-ReqFile "health1" @{ v=1; op="health"; req_id="h-1" }
Build-ReqFile "settings" @{
    v=1; op="infer"; req_id="r-1"; snapshot_id=1; mode="step"
    goal="Cerca nelle impostazioni di sistema"; ui_tree=$uiSettings; history=@()
    threads=8; cpu_mask="0xff"; timeout_ms=40000
}
Build-ReqFile "here" @{
    v=1; op="infer"; req_id="r-2"; snapshot_id=2; mode="step"
    goal="Naviga verso Piazza Duomo Milano"; ui_tree=$uiHere; history=@()
    threads=8; cpu_mask="0xff"; timeout_ms=40000
}
Build-ReqFile "parse" @{
    v=1; op="infer"; req_id="r-3"; snapshot_id=0; mode="parse_intent"
    goal="Apri le impostazioni wifi"; ui_tree=""; history=@()
    threads=4; cpu_mask="0xf0"; timeout_ms=25000
}
Build-ReqFile "heavy" @{
    v=1; op="infer"; req_id="r-cancel"; snapshot_id=3; mode="step"
    goal="Premi Play per avviare la musica"; ui_tree=$uiSpotify; history=@()
    threads=8; cpu_mask="0xff"; timeout_ms=40000
}
Build-ReqFile "cancel" @{ v=1; op="cancel"; req_id="c-1"; target_req_id="r-cancel" }
Build-ReqFile "unload" @{ v=1; op="unload"; req_id="u-1" }
Build-ReqFile "health2" @{ v=1; op="health"; req_id="h-2" }
Build-ReqFile "shutdown" @{ v=1; op="shutdown"; req_id="s-1" }

# Script master sul dispositivo (esegue il daemon in background, testa tutti gli scenari e pulisce)
$testSh = @"
#!/system/bin/sh
R="$remote"
S="$sock"
rm -f "`$R/worker.log" "`$R/cancel_out.txt"

"`$R/libagent_worker.so" \
  --socket "`$S" \
  --model "`$R/$ModelName" \
  --grammar "`$R/action.gbnf" \
  --profile lfm25 \
  --ctx 1024 \
  --threads 8 \
  --cpu-mask 0xff \
  --idle-sec 8 \
  --min-ram-mb 900 > "`$R/worker.log" 2>&1 &
WPID=`$!
sleep 1

echo "=== [3/10] Permessi directory e UDS ==="
echo "dir_mode=`$(stat -c '%a' "$sockDir") sock_mode=`$(stat -c '%a' "`$S")"

echo "=== [4/10] Health iniziale (idle_unloaded) ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_health1.json")"

echo "=== [5/10] Infer #1 (cold load + prefix cache build + settings_search) ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_settings.json")"

echo "=== [6/10] Infer #2 (warm prefix_cache_hit=true + here_nav) ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_here.json")"

echo "=== [7/10] Infer #3 (parse_intent + thermal throttle t=4 mask=0xf0) ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_parse.json")"

echo "=== [8/10] Cancel out-of-band mid-prefill ==="
T0=`$(date +%s%3N)
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_heavy.json")" > "`$R/cancel_out.txt" &
CPID=`$!
sleep 1
echo -n "cancel_resp="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_cancel.json")"
wait `$CPID
T1=`$(date +%s%3N)
echo "cancelled_infer_wall_ms=`$((T1 - T0))"
cat "`$R/cancel_out.txt"

echo "=== [9/10] Unload esplicito + verifica RSS ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_unload.json")"

echo "=== [10/10] Auto-unload idle (reload via parse_intent, attesa 10s > 8s) ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_parse.json")"
sleep 10
echo -n "health_after_idle="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_health2.json")"

echo "=== Shutdown ordinato ==="
"`$R/uds_probe" "`$S" "`$(cat "`$R/req_shutdown.json")"
wait `$WPID
echo "worker_exit_rc=`$?"
if [ -e "`$S" ]; then echo "SOCK_STILL_EXISTS=YES"; else echo "SOCK_UNLINKED=OK"; fi
echo "=== WORKER STDERR LOG ==="
cat "`$R/worker.log"
"@

$lfSh = Join-Path $env:TEMP "run_worker_suite.sh"
[System.IO.File]::WriteAllText($lfSh, ($testSh -replace "`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))
& $AdbExe push $lfSh "$remote/run_worker_suite.sh" | Out-Null
& $AdbExe shell "chmod 0755 $remote/run_worker_suite.sh && sh $remote/run_worker_suite.sh"
