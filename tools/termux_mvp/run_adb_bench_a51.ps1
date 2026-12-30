# Esegue il benchmark MVP reale su Samsung Galaxy A51 via ADB (nessun root richiesto).
# Usa i binari cross-compilati ARMv8.0-A (build_llama_ndk_a51.ps1) in /data/local/tmp/aiandroid_bench.
# Misura su Exynos 9611 reale: load/prefill/decode ms & tok/s, VmHWM (peak RSS), MemAvailable, thermal BIG/battery,
# validita JSON GBNF e check anti-SIGILL (exit 132).

param(
    [string]$AdbExe = "C:\Android\platform-tools\adb.exe",
    [string]$BinDir = "C:\AI\aiandroid\build-android-armv8.0\bin",
    [string]$GbnfFile = "C:\AI\aiandroid\specs\action.gbnf",
    [string]$ModelsDir = "C:\AI\models\a51",
    [string]$DumpsDir = "C:\AI\aiandroid\tools\termux_mvp\live_dumps",
    [string]$OutJsonl = "C:\AI\aiandroid\tools\termux_mvp\a51_bench_results.jsonl",
    [int]$Threads = 8,
    [string]$CpuMask = "0xff",
    [int]$CtxSize = 1024,
    [int]$MaxTokens = 48
)

$ErrorActionPreference = "Stop"
$remoteDir = "/data/local/tmp/aiandroid_bench"

& $AdbExe get-state | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Dispositivo ADB non raggiungibile." }

Write-Host "=== [1/4] Push binari ARMv8.0-A e action.gbnf in $remoteDir ==="
& $AdbExe shell "mkdir -p $remoteDir" | Out-Null
& $AdbExe push (Join-Path $BinDir "llama-completion") "$remoteDir/llama-completion"
& $AdbExe push (Join-Path $BinDir "llama-bench") "$remoteDir/llama-bench"
& $AdbExe push $GbnfFile "$remoteDir/action.gbnf"
& $AdbExe shell "chmod 0755 $remoteDir/llama-completion $remoteDir/llama-bench" | Out-Null

Write-Host "=== Smoke test anti-SIGILL su Galaxy A51 ==="
& $AdbExe shell "$remoteDir/llama-completion --version"
if ($LASTEXITCODE -ne 0) { throw "Smoke test llama-completion fallito (exit=$LASTEXITCODE)" }

# Prepara prompt reali basati sui dump live catturati dal dispositivo
$promptSpecs = @(
    @{ Name = "spotify_search"; Dump = "ui_spotify.xml"; Goal = "Apri la scheda di ricerca su Spotify" },
    @{ Name = "spotify_play";   Dump = "ui_spotify.xml"; Goal = "Riproduci la traccia attuale in pausa" },
    @{ Name = "settings_search"; Dump = "ui_settings.xml"; Goal = "Cerca nelle impostazioni di sistema" },
    @{ Name = "here_nav";       Dump = "ui_here.xml";    Goal = "Naviga verso Piazza Duomo Milano" }
)

$tmpPrompts = Join-Path $env:TEMP "a51_prompts"
New-Item -ItemType Directory -Force -Path $tmpPrompts | Out-Null

$sysPrompt = @"
You are an Android UI agent. Output ONLY 1 compact JSON object matching GOAL.
GOAL may be in Italian while UI labels are in English or Italian (e.g. Cerca=Search, Impostazioni=Settings, Premi Play=Play, Naviga=Directions/Search).
Rules: pick exact [id] from UI; never invent IDs; on !OPAQUE maps use intent geo: or visible INP.
Examples:
{"action":"tap","target_id":3,"reason_code":"MATCH_GOAL"}
{"action":"type","target_id":1,"text":"Queen","reason_code":"ENTER_QUERY"}
{"action":"intent","text":"geo:0,0?q=Milano","reason_code":"USE_L0_INTENT"}
{"action":"scroll","target_id":0,"text":"down","reason_code":"SCROLL_SEARCH"}
"@ -replace "`r`n", "`n"

$promptMeta = @{}
foreach ($ps in $promptSpecs) {
    $dumpPath = Join-Path $DumpsDir $ps.Dump
    $prunedObj = python c:\AI\aiandroid\tools\termux_mvp\prune_ui.py $dumpPath --goal "$($ps.Goal)" --max-bytes 1024 --max-nodes 24 --format json | ConvertFrom-Json
    $promptMeta[$ps.Name] = $prunedObj
    foreach ($prof in @("lfm25", "qwen35")) {
        $asstPrefix = if ($prof -eq "qwen35") { "<think>`n`n</think>`n`n" } else { "" }
        $body = "<|im_start|>system`n$sysPrompt<|im_end|>`n<|im_start|>user`nGOAL: $($ps.Goal)`nHISTORY: none`nUI:`n$($prunedObj.pruned_ui)<|im_end|>`n<|im_start|>assistant`n$asstPrefix"
        $localFile = Join-Path $tmpPrompts "$($ps.Name)_$prof.txt"
        [System.IO.File]::WriteAllText($localFile, $body, (New-Object System.Text.UTF8Encoding($false)))
        & $AdbExe push $localFile "$remoteDir/$($ps.Name)_$prof.txt" | Out-Null
    }
}

# Script helper sul dispositivo per misurare VmHWM (peak RSS) + thermal + meminfo + wall time senza dipendenze
$runnerSh = @'
#!/system/bin/sh
REMOTE="/data/local/tmp/aiandroid_bench"
MODEL="$1"
PROMPT="$2"
THREADS="$3"
MASK="$4"
CTX="$5"
NPRED="$6"

MEM_BEFORE=$(awk '/^MemAvailable:/{print $2}' /proc/meminfo)
TEMP_BIG_BEFORE=$(cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null || echo 0)
TEMP_BAT_BEFORE=$(cat /sys/class/thermal/thermal_zone5/temp 2>/dev/null || echo 0)
T0=$(date +%s%3N 2>/dev/null || echo 0)

"$REMOTE/llama-completion" \
  -m "$MODEL" \
  -f "$PROMPT" \
  --grammar-file "$REMOTE/action.gbnf" \
  --no-conversation \
  --no-display-prompt \
  -t "$THREADS" \
  -tb "$THREADS" \
  --cpu-mask "$MASK" \
  --cpu-strict 1 \
  -c "$CTX" \
  -n "$NPRED" \
  --temp 0.0 \
  --seed 42 > "$REMOTE/out.txt" 2> "$REMOTE/err.txt" &
PID=$!
MAX_HWM=0
MAX_RSS=0
while kill -0 "$PID" 2>/dev/null; do
  if [ -r "/proc/$PID/status" ]; then
    H=$(awk '/^VmHWM:/{print $2}' "/proc/$PID/status" 2>/dev/null)
    R=$(awk '/^VmRSS:/{print $2}' "/proc/$PID/status" 2>/dev/null)
    [ -n "$H" ] && [ "$H" -gt "$MAX_HWM" ] 2>/dev/null && MAX_HWM=$H
    [ -n "$R" ] && [ "$R" -gt "$MAX_RSS" ] 2>/dev/null && MAX_RSS=$R
  fi
  sleep 0.1
done
wait "$PID"
RC=$?
T1=$(date +%s%3N 2>/dev/null || echo 0)
MEM_AFTER=$(awk '/^MemAvailable:/{print $2}' /proc/meminfo)
TEMP_BIG_AFTER=$(cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null || echo 0)
TEMP_BAT_AFTER=$(cat /sys/class/thermal/thermal_zone5/temp 2>/dev/null || echo 0)
WALL=$((T1 - T0))

echo "META rc=$RC wall_ms=$WALL hwm_kb=$MAX_HWM rss_kb=$MAX_RSS mem_before_kb=$MEM_BEFORE mem_after_kb=$MEM_AFTER big_before=$TEMP_BIG_BEFORE big_after=$TEMP_BIG_AFTER bat_before=$TEMP_BAT_BEFORE bat_after=$TEMP_BAT_AFTER"
echo "=== STDOUT ==="
cat "$REMOTE/out.txt"
echo ""
echo "=== PERF ==="
grep -E 'load time|prompt eval time|eval time|total time' "$REMOTE/err.txt" || tail -n 15 "$REMOTE/err.txt"
exit $RC
'@
$localRunner = Join-Path $tmpPrompts "run_one.sh"
[System.IO.File]::WriteAllText($localRunner, ($runnerSh -replace "`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))
& $AdbExe push $localRunner "$remoteDir/run_one.sh" | Out-Null
& $AdbExe shell "chmod 0755 $remoteDir/run_one.sh" | Out-Null

$models = @(
    @{ File = "LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf"; Profile = "lfm25"  },
    @{ File = "Qwen3.5-0.8B-Q4_0.gguf";             Profile = "qwen35" }
)

if (Test-Path $OutJsonl) { Remove-Item $OutJsonl }

foreach ($m in $models) {
    $localModel = Join-Path $ModelsDir $m.File
    if (-not (Test-Path $localModel)) {
        Write-Warning "Modello non trovato localmente, salto: $localModel"
        continue
    }
    $remoteModel = "$remoteDir/$($m.File)"
    $localSize = (Get-Item $localModel).Length
    $remoteSize = (& $AdbExe shell "stat -c %s $remoteModel 2>/dev/null").Trim()
    if ($remoteSize -ne "$localSize") {
        Write-Host "=== [PUSH] $($m.File) ($([math]::Round($localSize/1MB,1)) MB) -> $remoteModel ==="
        & $AdbExe push $localModel $remoteModel
    } else {
        Write-Host "=== [CACHE] $($m.File) gia presente sul telefono ($remoteSize B) ==="
    }

    Write-Host "=== [BENCH] llama-bench (taskset $CpuMask, t=$Threads, pp=256,512 tg=32) : $($m.File) ==="
    $maskHex = $CpuMask -replace "^0x", ""
    $benchJson = & $AdbExe shell "taskset $maskHex $remoteDir/llama-bench -m $remoteModel -t $Threads -p 256,512 -n 32 -r 2 -o json"
    Write-Output $benchJson
    $benchOutFile = Join-Path (Split-Path $OutJsonl -Parent) "llama_bench_$($m.Profile).json"
    [System.IO.File]::WriteAllText($benchOutFile, ($benchJson -join "`n"), (New-Object System.Text.UTF8Encoding($false)))

    foreach ($ps in $promptSpecs) {
        $remotePrompt = "$remoteDir/$($ps.Name)_$($m.Profile).txt"
        Write-Host "--- [$($m.Profile) | $($ps.Name)] goal='$($ps.Goal)' ---"
        $raw = (& $AdbExe shell "sh $remoteDir/run_one.sh $remoteModel $remotePrompt $Threads $CpuMask $CtxSize $MaxTokens") -join "`n"
        Write-Output $raw

        # Parse metriche e salva in JSONL
        $metaLine = ($raw -split "`n" | Where-Object { $_ -match "^META " } | Select-Object -First 1)
        $outPart = if ($raw -match "(?s)=== STDOUT ===\n(.*?)\n=== PERF ===") { ($Matches[1] -replace "\s*\[end of text\]\s*$", "").Trim() } else { "" }
        $loadMs = if ($raw -match "load time\s*=\s*([\d.]+)\s*ms") { [double]$Matches[1] } else { $null }
        $ppMs = if ($raw -match "prompt eval time\s*=\s*([\d.]+)\s*ms") { [double]$Matches[1] } else { $null }
        $ppTok = if ($raw -match "prompt eval time\s*=\s*[\d.]+\s*ms\s*/\s*(\d+)\s*tokens") { [int]$Matches[1] } else { $null }
        $ppTps = if ($raw -match "prompt eval time\s*=.*?,\s*([\d.]+)\s*tokens per second") { [double]$Matches[1] } else { $null }
        $tgMs = if ($raw -match "(?<!prompt )eval time\s*=\s*([\d.]+)\s*ms") { [double]$Matches[1] } else { $null }
        $tgTok = if ($raw -match "(?<!prompt )eval time\s*=\s*[\d.]+\s*ms\s*/\s*(\d+)\s*runs") { [int]$Matches[1] } else { $null }
        $tgTps = if ($raw -match "(?<!prompt )eval time\s*=.*?,\s*([\d.]+)\s*tokens per second") { [double]$Matches[1] } else { $null }

        $kv = @{}
        if ($metaLine) {
            foreach ($tok in ($metaLine -replace "^META ", "").Split(" ")) {
                $pair = $tok.Split("=")
                if ($pair.Length -eq 2) { $kv[$pair[0]] = $pair[1] }
            }
        }
        $jsonValid = $false
        try {
            $parsed = $outPart | ConvertFrom-Json
            if ($parsed.action) { $jsonValid = $true }
        } catch {}

        $rec = [ordered]@{
            model = $m.File
            profile = $m.Profile
            case = $ps.Name
            goal = $ps.Goal
            pruned_bytes = $promptMeta[$ps.Name].pruned_bytes
            rc = [int]($kv["rc"])
            wall_ms = [int]($kv["wall_ms"])
            load_ms = $loadMs
            prefill_ms = $ppMs
            prompt_tokens = $ppTok
            pp_tps = $ppTps
            decode_ms = $tgMs
            gen_tokens = $tgTok
            tg_tps = $tgTps
            peak_hwm_mb = [math]::Round(([double]$kv["hwm_kb"]) / 1024.0, 1)
            mem_avail_before_mb = [math]::Round(([double]$kv["mem_before_kb"]) / 1024.0, 1)
            mem_avail_after_mb = [math]::Round(([double]$kv["mem_after_kb"]) / 1024.0, 1)
            big_c_before = [math]::Round(([double]$kv["big_before"]) / 1000.0, 1)
            big_c_after = [math]::Round(([double]$kv["big_after"]) / 1000.0, 1)
            bat_c_after = [math]::Round(([double]$kv["bat_after"]) / 1000.0, 1)
            json_valid = $jsonValid
            output = $outPart
        }
        ($rec | ConvertTo-Json -Compress) | Add-Content -Path $OutJsonl -Encoding UTF8
    }
}

Write-Host "=== BENCHMARK COMPLETATO: $OutJsonl ==="
