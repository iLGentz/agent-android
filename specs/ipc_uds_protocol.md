# Specifica Protocollo IPC — Unix Domain Socket (v1.2 — Multi-domain + Disk Prefix Cache)

## 1. Trasporto, sicurezza e isolamento processo
- **Target OS reale:** LineageOS 23.2 / Android 16 (API 36), `SELinux: Permissive`.
- **Tipo socket:** `AF_UNIX`, `SOCK_STREAM` (filesystem pathname, mai abstract namespace).
- **Path socket:** `<app_files_dir>/ipc/worker.sock` (es. `/data/user/0/<package>/files/ipc/worker.sock`).
- **Permessi filesystem:**
  - Directory `ipc/` e `ipc/prefix_cache/`: `chmod 0700`, owner = UID/GID di Process 1 (`Controller APK`).
  - File `worker.sock` e `prefix_<domain>.bin`: `chmod 0600`.
- **Identità processo:** Process 2 (`Native Worker`) è eseguito da Process 1 con lo stesso UID da `applicationInfo.nativeLibraryDir/libagent_worker.so` (allineamento 16 KB page size).
- **Autenticazione peer (`SO_PEERCRED`):** su ogni `accept()`, Process 2 verifica `cred.uid == getuid()`.
- **Isolamento rete:** `AF_UNIX` funziona senza `android.permission.INTERNET` nel Manifest.

## 2. Framing e limiti
- **Formato:** NDJSON (JSON-line), UTF-8, terminato da `\n` (`0x0A`).
- **Limite payload per riga:** `8192 byte` (`ERR_PAYLOAD_TOO_LARGE` oltre soglia).
- **Concorrenza:** single-slot `infer` (`n_seq_max = 1`, `n_ctx = 1024`); control loop `poll()` accetta connessioni brevi (`health`, `cancel`, `unload`, `shutdown`) anche durante un decode attivo.

## 3. Operazioni (`op`)

### 3.1 `infer` — Step L2 o parsing intent
**Request (`Process 1 → Process 2`):**
```json
{"v":1,"op":"infer","req_id":"r-0042","snapshot_id":17,"mode":"step","domain":"nav","goal":"Avvia navigazione verso casa","ui_tree":"APP com.here.app.maps SCR 1080x2400\n[3] IMG \"Home\"\n","history":[],"threads":8,"cpu_mask":"0xff","timeout_ms":45000}
```
Campi request:
| Campo | Tipo | Obbligatorio | Vincoli |
|---|---|---|---|
| `v` | int | sì | `1` |
| `op` | string | sì | `"infer"` |
| `req_id` | string | sì | ID univoco (`1..32` char) |
| `snapshot_id` | uint64 | sì | ID snapshot UI (`0` se `mode="parse_intent"`) |
| `mode` | string | sì | `"step"` \| `"parse_intent"` |
| `domain` | string | no | `"parse_intent"` \| `"nav"` \| `"music"` \| `"settings"` \| `"messaging"` \| `"general"` (forzato a `"parse_intent"` quando `mode="parse_intent"`) |
| `goal` | string | sì | Obiettivo utente (`1..200` char UTF-8) |
| `ui_tree` | string | sì | UI prunata (`""` se `mode="parse_intent"`) |
| `history` | array | sì | Ultime `0..2` azioni eseguite (stateless prompt) |
| `threads` | int | no | Default `8` (`BIG < 78 °C` e `battery < 40 °C`); `4` in thermal throttle |
| `cpu_mask` | string | no | Default `"0xff"` (8 core); `"0xf0"` in thermal throttle (`cpu4..7` Cortex-A73) |
| `timeout_ms` | int | no | Default `30000`, range `2000..45000` |

**Response OK (`Process 2 → Process 1`):**
```json
{"v":1,"req_id":"r-0042","snapshot_id":17,"status":"ok","action":"intent","target_id":null,"text":"nav:casa","reason_code":"USE_L0_INTENT","metrics":{"load_ms":415,"prefill_ms":2289,"decode_ms":3575,"prompt_tokens":24,"gen_tokens":18,"prefix_cache_hit":true,"prefix_cache_source":"disk","domain":"parse_intent","threads":8,"rss_kb":760228,"hwm_kb":770360}}
```
Normalizzazione canonica garantita da [action.gbnf](file:///c:/AI/aiandroid/specs/action.gbnf):
- `action`: `tap`, `type`, `scroll`, `intent`, `back`, `done`, `fail`.
- `intent` URI allowlist: `nav:<dest>`, `geo:<query>`, `settings:<key>`, `media:<key>`, `app:music|nav|settings|messaging`.
- `prefix_cache_source`: `"ram"` | `"disk"` | `"built"` | `"none"`.

### 3.2 `cancel` — Interruzione immediata inferenza
- **Request:** `{"v":1,"op":"cancel","req_id":"c-1","target_req_id":"r-0042"}`
- **Response:** `{"v":1,"req_id":"c-1","status":"ok","cancelled":true}`

### 3.3 `health` — Stato worker, RAM e prefix cache
- **Request:** `{"v":1,"op":"health","req_id":"h-1"}`
- **Response:**
```json
{"v":1,"req_id":"h-1","status":"ok","state":"idle_unloaded","model_id":"LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf","profile":"lfm25","idle_sec":0,"prefix_domains_in_ram":0,"prefix_state_kb":0,"rss_kb":22344,"hwm_kb":770360,"mem_avail_kb":1020000}
```

### 3.4 `unload` — Rilascio esplicito modello in RAM (preserva `prefix_*.bin` su disco)
Invocata da Process 1 su `onTrimMemory`, thermal suspend (`BIG >= 86 °C` / `battery >= 43 °C`), `MemAvailable < 1050 MiB` a fine task, o Stop; oltre all'auto-unload idle `45 s`.
- **Request:** `{"v":1,"op":"unload","req_id":"u-1"}`
- **Response:** `{"v":1,"req_id":"u-1","status":"ok","state":"idle_unloaded","rss_kb":22344}`

### 3.5 `shutdown` — Chiusura ordinata
- **Request:** `{"v":1,"op":"shutdown","req_id":"s-1"}`
- **Response:** `{"v":1,"req_id":"s-1","status":"ok"}`

## 4. Risposte di errore
```json
{"v":1,"req_id":"r-0042","snapshot_id":17,"status":"error","error_code":"ERR_LOW_MEMORY","message":"MemAvailable 280 MiB (SwapFree 512 MiB) < 450 MiB gate"}
```
Codici errore:
- `ERR_BAD_REQUEST`, `ERR_PAYLOAD_TOO_LARGE`, `ERR_BUSY`, `ERR_MODEL_LOAD`, `ERR_LOW_MEMORY`, `ERR_OOM`, `ERR_TIMEOUT`, `ERR_CANCELLED`, `ERR_GBNF_FAIL`.

## 5. Ciclo di vita modello e Prefix Caching persistente multi-dominio
- Pre-load gate RAM calibrato su `SM-A515F` (`3569 MiB` + `1784 MiB` `zram0`): consente load se `MemAvailable >= 450 MiB` oppure `MemAvailable >= 320 MiB && SwapFree >= 768 MiB`.
- Al primo utilizzo di ciascun `domain`, il worker prefilla il relativo system prompt, serializza seq 0 con `llama_state_seq_get_data` e salva atomicamente `files/ipc/prefix_cache/prefix_<domain>.bin` (header magic `AIPC`, version, FNV-1a prompt hash, `model_size`, `model_mtime`, `n_ctx`, `n_tokens`).
- Al riavvio successivo (dopo `unload` o kill `lmkd`), ricarica il binario da disco in `~20–25 ms` (riducendo il cold-load da `~26 s` a `~415–443 ms`).
