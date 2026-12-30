# Profilo Target Calibrato — Samsung Galaxy A51 (`SM-A515F`)

Fonte di verità aggiornata dopo probe ADB e verifiche end-to-end Fase 0–3 + multi-domain prefix cache + `PreferredAppsStore` sul dispositivo (`R58N654D63H`).

## 1. Ambiente dispositivo e toolchain verificati
| Parametro | Valore reale verificato | Impatto architetturale |
|---|---|---|
| OS / ROM | **LineageOS 23.2** (`23.2-20260214-UNOFFICIAL-a51`) / **Android 16 (API 36)** | `compileSdk = 36`, `targetSdk = 36`, `minSdk = 31`; FGS `specialUse` + `POST_NOTIFICATIONS`; allineamento 16 KB page size NDK (`ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`) |
| SELinux | **`Permissive`** | Restano obbligatori UDS pathname `0600` in dir `0700` + `SO_PEERCRED` (`cred.uid == getuid()`), no abstract namespace |
| Root / Shizuku | `/product/bin/su` (`31.1:MAGISKSU`, `shell` negato di default); **Shizuku `13.6.0`** (`moe.shizuku.privileged.api`) installato | Executor L0 a 3 livelli: (1) Android API/Intent senza privilegi → (2) daemon `su` persistente → (3) Shizuku |
| SoC / ISA | Exynos 9611 (`aarch64`, `fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid`, zero `dotprod`/`i8mm`/`fp16`). **`cpu0..3 = Cortex-A53`**, **`cpu4..7 = Cortex-A73`** | Cross-build `-DGGML_CPU_ARM_ARCH=armv8-a`, `GGML_CPU_KLEIDIAI=OFF`, `GGML_NATIVE=OFF` (zero `SIGILL` verificato) |
| RAM / ZRAM | `MemTotal = 3569 MiB`, `zram0 = 1784–1785 MiB`, `MemAvailable` reale `600–1150 MiB` con app pesanti aperte | **`n_ctx = 1024`** fisso; **Pre-load RAM Gate calibrato**: `MemAvailable >= 450 MiB` oppure `>= 320 MiB` con `SwapFree >= 768 MiB`; unload proattivo post-task se `MemAvailable < 1050 MiB` |
| Sensori termici | `/sys/class/thermal/thermal_zone0/temp` (`BIG`), `thermal_zone1` (`LITTLE`), `thermal_zone5` (`battery`), leggibili `0444` senza root | Lettura diretta sysfs per `type` (`BIG`, `battery`) + fallback `BatteryManager.EXTRA_TEMPERATURE` |
| App target & lingua | Installate: **`com.here.app.maps`**, **`com.spotify.music`**, **`org.thunderdog.challegram`** (Telegram X), **`com.android.messaging`**, `com.android.settings`. UI in **INGLESE**, comandi utente in **ITALIANO** | `PreferredAppsStore` (default `nav=com.here.app.maps`, `music`/`messaging` vuoti, `messaging_draft_only=true`); Playbook L1 bilingui EN+IT con `fuzzy_tokens` e branching `goto:` |
| Toolchain PC Windows 11 | `ANDROID_HOME=C:\Android`, `platforms;android-36`, `build-tools;36.0.0`, **`ndk;28.2.13676358`**, **`cmake;4.1.2`**, **`JDK 17`** (`C:\Program Files\Java\jdk-17`), `Python 3.14.6` + `numpy 2.5.1` | Build Android/NDK riproducibile; training L1.5 in Python puro + `numpy` |

## 2. Parametri L2 calibrati (`llama.cpp d2f83055d`)
- **Modello primario L2:** **`LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf`** (`664 MiB`, `VmHWM ~751–776 MiB`, `idle_unloaded RSS ~22 MiB`).
- **Thread policy dinamica (calibrata su scaling reale `t=4/6/8`):**
  - **Normale (`BIG < 78 °C` e `battery < 40 °C`):** `n_threads = 8`, `n_threads_batch = 8`, `cpu_mask = 0xff` (`pp = 14.73 tok/s`, `tg = 9.69 tok/s`).
  - **Throttle termico (`78 °C <= BIG < 86 °C` oppure `40 °C <= battery < 43 °C`):** `n_threads = 4`, `n_threads_batch = 4`, `cpu_mask = 0xf0` (solo `cpu4..7` Cortex-A73).
  - **Sospensione L2 (`BIG >= 86 °C` oppure `battery >= 43 °C`):** L2 sospeso, consentiti solo L0/L1/L1.5.
- **Multi-domain system prompt & Prefix Cache persistente su disco:**
  - Domini supportati: `parse_intent`, `nav`, `music`, `settings`, `messaging` (draft-only), `general`.
  - Stato serializzato con `llama_state_seq_get_data` / `set_data` e salvato atomicamente in `files/ipc/prefix_cache/prefix_<domain>.bin` (`0700`/`0600`, ~`3.0–4.8 MiB`/dominio).
  - Latenze reali misurate su `SM-A515F`: primo build `parse_intent` `26.5 s` (`4772 KiB`) → **cold reload da disco `20–25 ms` (`load_ms = 415–443 ms`, `-98.5%`)**.
- **Budget UI tree per L2:** `<= 1024 B` UTF-8 e `<= 24` nodi interattivi con ranking goal-aware IT↔EN.
- **Timeout IPC `infer`:** range `2000..45000 ms`.
