#!/data/data/com.termux/files/usr/bin/bash
# MVP Benchmark end-to-end su Samsung Galaxy A51 (Termux):
#   1. Acquisisce UI XML via `su -c "uiautomator dump ..."` (RICHIEDE ROOT) oppure usa --xml <file> (no root)
#   2. Esegue pruning deterministico con prune_ui.py (<2 KB)
#   3. Invoca llama-completion con GBNF rigida (action.gbnf) pin-nato su Cortex-A73 (cpu4..7, mask 0xf0)
#   4. Misura: dump_ms, prune_ms, wall_ms, prefill/decode tok/s, VmHWM (ru_maxrss), MemAvailable, thermal
#   5. Salva risultati in bench_results.jsonl
#
# Reference llama.cpp: ggml-org/llama.cpp >= PR #19468 (commit fc0fe40+, tool llama-completion)

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LLAMA_BIN="${LLAMA_BIN:-$HOME/llama_a51/build-armv8.0/bin/llama-completion}"
LLAMA_BENCH_BIN="${LLAMA_BENCH_BIN:-$HOME/llama_a51/build-armv8.0/bin/llama-bench}"
GBNF_FILE="${GBNF_FILE:-$SCRIPT_DIR/action.gbnf}"
PRUNER="$SCRIPT_DIR/prune_ui.py"
OUT_JSONL="${OUT_JSONL:-$SCRIPT_DIR/bench_results.jsonl}"

MODEL=""
PROFILE="lfm25"         # lfm25 | qwen35
GOAL="Cerca Bohemian Rhapsody e avvia il brano"
XML_INPUT=""
THREADS=8
CPU_MASK="0xff"         # Exynos 9611 ARMv8.0-A: tutti gli 8 core (4xA73+4xA53) battono 0xf0 (+20..33% pp, +5..16% tg)
CTX_SIZE=1024
MAX_TOKENS=48
TEMP="0.0"
RUNS=3
RUN_LLAMA_BENCH=0

usage() {
  cat <<EOF
Uso: $0 --model <path.gguf> [opzioni]
  --model <file.gguf>   Path del modello GGUF (obbligatorio)
  --profile <p>         lfm25 (default, non-thinking) | qwen35 (thinking disabilitato)
  --goal "<testo>"      Obiettivo utente per il test
  --xml <file.xml>      Usa XML esistente (no root); se omesso esegue uiautomator dump via su (ROOT)
  --threads <N>         Thread CPU (default: 4)
  --cpu-mask <hex>      Affinity mask hex (default: 0xf0 = Cortex-A73 cpu4..7 su Exynos 9611)
  --ctx <N>             Context size (default: 1024)
  --runs <N>            Numero run di inferenza (default: 3)
  --bench               Esegue anche llama-bench puro (pp256,pp512 / tg32)
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --model) MODEL="$2"; shift 2 ;;
    --profile) PROFILE="$2"; shift 2 ;;
    --goal) GOAL="$2"; shift 2 ;;
    --xml) XML_INPUT="$2"; shift 2 ;;
    --threads) THREADS="$2"; shift 2 ;;
    --cpu-mask) CPU_MASK="$2"; shift 2 ;;
    --ctx) CTX_SIZE="$2"; shift 2 ;;
    --runs) RUNS="$2"; shift 2 ;;
    --bench) RUN_LLAMA_BENCH=1; shift 1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Opzione sconosciuta: $1" >&2; usage; exit 2 ;;
  esac
done

if [ -z "$MODEL" ] || [ ! -f "$MODEL" ]; then
  echo "ERRORE: --model mancante o file inesistente: '$MODEL'" >&2
  exit 2
fi
if [ ! -x "$LLAMA_BIN" ]; then
  echo "ERRORE: llama-completion non trovato/eseguibile in $LLAMA_BIN (esegui prima build_llama_termux.sh)" >&2
  exit 2
fi
if [ ! -f "$GBNF_FILE" ]; then
  echo "ERRORE: grammatica GBNF non trovata in $GBNF_FILE" >&2
  exit 2
fi
if [ "$PROFILE" != "lfm25" ] && [ "$PROFILE" != "qwen35" ]; then
  echo "ERRORE: --profile deve essere 'lfm25' oppure 'qwen35'" >&2
  exit 2
fi

TMP_DIR="$(mktemp -d "${TMPDIR:-/data/data/com.termux/files/usr/tmp}/a51bench.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

XML_FILE="$TMP_DIR/ui_dump.xml"
DUMP_MS=0

if [ -n "$XML_INPUT" ]; then
  cp "$XML_INPUT" "$XML_FILE"
  echo "[UI] Usando XML locale: $XML_INPUT (nessun root richiesto)"
else
  echo "[UI] Acquisizione live UI via su + uiautomator dump (RICHIEDE ROOT)..."
  T0="$(date +%s%3N)"
  # Nota: uiautomator dump può fallire su animazioni continue ("could not get idle state"); ritenta 1 volta
  if ! su -c "uiautomator dump /data/local/tmp/aiandroid_dump.xml >/dev/null && chmod 0644 /data/local/tmp/aiandroid_dump.xml"; then
    sleep 0.5
    su -c "uiautomator dump /data/local/tmp/aiandroid_dump.xml >/dev/null && chmod 0644 /data/local/tmp/aiandroid_dump.xml"
  fi
  cp /data/local/tmp/aiandroid_dump.xml "$XML_FILE"
  su -c "rm -f /data/local/tmp/aiandroid_dump.xml" || true
  T1="$(date +%s%3N)"
  DUMP_MS=$((T1 - T0))
fi

echo "[PRUNE] Esecuzione prune_ui.py (goal-aware, cap <=1024 B / 24 nodi)..."
T0="$(date +%s%3N)"
PRUNE_JSON="$TMP_DIR/pruned.json"
python3 "$PRUNER" "$XML_FILE" --goal "$GOAL" --max-bytes 1024 --max-nodes 24 --format json > "$PRUNE_JSON"
T1="$(date +%s%3N)"
PRUNE_MS=$((T1 - T0))

MEM_AVAIL_KB="$(awk '/^MemAvailable:/{print $2}' /proc/meminfo 2>/dev/null || echo 0)"
if [ "$MEM_AVAIL_KB" -gt 0 ] && [ "$MEM_AVAIL_KB" -lt 921600 ]; then
  echo "ERRORE RAM GATE: MemAvailable=$((MEM_AVAIL_KB / 1024)) MiB < 900 MiB (evita thrashing ZRAM / lmkd kill)." >&2
  exit 3
fi

PROMPT_FILE="$TMP_DIR/prompt.txt"
python3 - "$PRUNE_JSON" "$PROMPT_FILE" "$PROFILE" "$GOAL" <<'PY'
import json, sys
prune_path, prompt_path, profile, goal = sys.argv[1:5]
data = json.load(open(prune_path, encoding="utf-8"))

sys_prompt = (
    "You are an Android UI agent. Output ONLY 1 compact JSON object matching GOAL.\n"
    "GOAL may be in Italian while UI labels are in English or Italian (e.g. Cerca=Search, Impostazioni=Settings, Premi Play=Play, Naviga=Directions/Search).\n"
    "Rules: pick exact [id] from UI; never invent IDs; on !OPAQUE maps use intent geo: or visible INP.\n"
    "Examples:\n"
    "{\"action\":\"tap\",\"target_id\":3,\"reason_code\":\"MATCH_GOAL\"}\n"
    "{\"action\":\"type\",\"target_id\":1,\"text\":\"Queen\",\"reason_code\":\"ENTER_QUERY\"}\n"
    "{\"action\":\"intent\",\"text\":\"geo:0,0?q=Milano\",\"reason_code\":\"USE_L0_INTENT\"}\n"
    "{\"action\":\"scroll\",\"target_id\":0,\"text\":\"down\",\"reason_code\":\"SCROLL_SEARCH\"}"
)
user_prompt = f"GOAL: {goal}\nHISTORY: none\nUI:\n{data['pruned_ui']}"

# Nota BOS: non inserire <|startoftext|> manualmente; llama.cpp aggiunge BOS da metadata GGUF (LFM2.5 add_bos=true).
# Per Qwen3.5 il chat_template GGUF non-thinking richiede esattamente '<think>\n\n</think>\n\n'.
assistant_prefix = "<think>\n\n</think>\n\n" if profile == "qwen35" else ""

full_prompt = (
    f"<|im_start|>system\n{sys_prompt}<|im_end|>\n"
    f"<|im_start|>user\n{user_prompt}<|im_end|>\n"
    f"<|im_start|>assistant\n{assistant_prefix}"
)
with open(prompt_path, "w", encoding="utf-8") as fh:
    fh.write(full_prompt)

print(
    f"  package={data['package']} raw={data['raw_bytes']}B -> pruned={data['pruned_bytes']}B "
    f"(-{data['reduction_pct']}%) nodes={data['interactive_count']} hash={data['ui_hash']}"
)
PY

echo "[INFER] Avvio $RUNS run con $(basename "$MODEL") (profile=$PROFILE, t=$THREADS, mask=$CPU_MASK, ctx=$CTX_SIZE)"
python3 - "$LLAMA_BIN" "$MODEL" "$PROMPT_FILE" "$GBNF_FILE" "$PRUNE_JSON" "$OUT_JSONL" \
          "$PROFILE" "$GOAL" "$THREADS" "$CPU_MASK" "$CTX_SIZE" "$MAX_TOKENS" "$TEMP" \
          "$RUNS" "$DUMP_MS" "$PRUNE_MS" <<'PY'
import glob, json, os, re, resource, subprocess, sys, time

(
    llama_bin, model, prompt_file, gbnf_file, prune_json_path, out_jsonl,
    profile, goal, threads, cpu_mask, ctx_size, max_tokens, temp,
    runs, dump_ms, prune_ms
) = sys.argv[1:17]
runs = int(runs)
dump_ms = int(dump_ms)
prune_ms = int(prune_ms)
prune_meta = json.load(open(prune_json_path, encoding="utf-8"))

def read_meminfo():
    out = {}
    try:
        with open("/proc/meminfo", "r", encoding="utf-8") as fh:
            for line in fh:
                parts = line.split()
                if parts[0] in ("MemTotal:", "MemAvailable:", "SwapFree:"):
                    out[parts[0].rstrip(":")] = int(parts[1])
    except OSError:
        pass
    return out

def read_max_thermal_c():
    temps = []
    for path in glob.glob("/sys/class/thermal/thermal_zone*/temp"):
        try:
            raw = int(open(path, "r", encoding="utf-8").read().strip())
            c = raw / 1000.0 if raw > 200 else float(raw)
            if 10.0 <= c <= 120.0:
                temps.append(round(c, 1))
        except Exception:
            pass
    return max(temps) if temps else None

LOAD_RE = re.compile(r"load time\s*=\s*([\d.]+)\s*ms")
PROMPT_RE = re.compile(r"prompt eval time\s*=\s*([\d.]+)\s*ms\s*/\s*(\d+)\s*tokens.*?\(\s*[\d.]+\s*ms per token,\s*([\d.]+)\s*tokens per second")
EVAL_RE = re.compile(r"(?<!prompt )eval time\s*=\s*([\d.]+)\s*ms\s*/\s*(\d+)\s*runs.*?\(\s*[\d.]+\s*ms per token,\s*([\d.]+)\s*tokens per second")

cmd = [
    llama_bin,
    "-m", model,
    "-f", prompt_file,
    "--grammar-file", gbnf_file,
    "--no-conversation",
    "--no-display-prompt",
    "-t", str(threads),
    "-tb", str(threads),
    "--cpu-mask", cpu_mask,
    "--cpu-strict", "1",
    "-c", str(ctx_size),
    "-n", str(max_tokens),
    "--temp", str(temp),
    "--seed", "42",
]

for run_idx in range(1, runs + 1):
    mem_before = read_meminfo()
    temp_before = read_max_thermal_c()
    t0 = time.monotonic_ns()
    proc = subprocess.run(cmd, capture_output=True, text=True)
    wall_ms = round((time.monotonic_ns() - t0) / 1_000_000.0, 1)
    # RUSAGE_CHILDREN riporta il picco massimo RSS cumulativo tra i figli del processo Python
    # (poiché i run usano lo stesso modello, rappresenta il VmHWM reale del worker llama.cpp)
    peak_rss_kb = resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss
    temp_after = read_max_thermal_c()

    if proc.returncode in (-4, 132):
        print(f"FATAL SIGILL (exit={proc.returncode}): istruzione ARMv8.2+ rilevata su Exynos 9611!", file=sys.stderr)
        sys.exit(132)

    raw_out = re.sub(r"\s*\[end of text\]\s*$", "", proc.stdout.strip()).strip()
    stderr = proc.stderr
    m_load = LOAD_RE.search(stderr)
    m_pp = PROMPT_RE.search(stderr)
    m_tg = EVAL_RE.search(stderr)

    json_valid = False
    parsed_action = None
    try:
        parsed_action = json.loads(raw_out)
        json_valid = isinstance(parsed_action, dict) and "action" in parsed_action
    except Exception:
        pass

    record = {
        "ts": int(time.time()),
        "run": run_idx,
        "model": os.path.basename(model),
        "profile": profile,
        "threads": int(threads),
        "cpu_mask": cpu_mask,
        "ctx_size": int(ctx_size),
        "dump_ms": dump_ms,
        "prune_ms": prune_ms,
        "raw_xml_bytes": prune_meta["raw_bytes"],
        "pruned_bytes": prune_meta["pruned_bytes"],
        "ui_hash": prune_meta["ui_hash"],
        "exit_code": proc.returncode,
        "wall_ms": wall_ms,
        "load_ms": float(m_load.group(1)) if m_load else None,
        "prefill_ms": float(m_pp.group(1)) if m_pp else None,
        "prompt_tokens": int(m_pp.group(2)) if m_pp else None,
        "pp_tps": float(m_pp.group(3)) if m_pp else None,
        "decode_ms": float(m_tg.group(1)) if m_tg else None,
        "gen_tokens": int(m_tg.group(2)) if m_tg else None,
        "tg_tps": float(m_tg.group(3)) if m_tg else None,
        "peak_rss_mb": round(peak_rss_kb / 1024.0, 1),
        "mem_avail_before_mb": round(mem_before.get("MemAvailable", 0) / 1024.0, 1),
        "thermal_max_before_c": temp_before,
        "thermal_max_after_c": temp_after,
        "json_valid": json_valid,
        "output": raw_out,
    }
    with open(out_jsonl, "a", encoding="utf-8") as fh:
        fh.write(json.dumps(record, ensure_ascii=False) + "\n")

    print(
        f"  run {run_idx}/{runs}: wall={wall_ms}ms | load={record['load_ms']}ms | "
        f"pp={record['prefill_ms']}ms ({record['pp_tps']} t/s, {record['prompt_tokens']} tok) | "
        f"tg={record['decode_ms']}ms ({record['tg_tps']} t/s, {record['gen_tokens']} tok) | "
        f"peakRSS={record['peak_rss_mb']}MB | avail={record['mem_avail_before_mb']}MB | "
        f"temp={temp_before}->{temp_after}C | valid={json_valid}"
    )
    print(f"    -> {raw_out}")
    if proc.returncode != 0:
        print(f"    STDERR tail: {stderr[-400:]}", file=sys.stderr)
PY

if [ "$RUN_LLAMA_BENCH" -eq 1 ] && [ -x "$LLAMA_BENCH_BIN" ]; then
  echo "[BENCH] Esecuzione llama-bench (pp=256,512 tg=32 t=$THREADS)..."
  "$LLAMA_BENCH_BIN" -m "$MODEL" -t "$THREADS" -p 256,512 -n 32 -o json | tee "$SCRIPT_DIR/llama_bench_last.json"
fi

echo "Log salvato in: $OUT_JSONL"
