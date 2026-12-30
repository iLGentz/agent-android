# Specifica Formato Compatto UI Prunata (v1.1 — Calibrata su Exynos 9611)

## 1. Obiettivo e budget (calibrati sui benchmark Fase 0)
I benchmark reali su Galaxy A51 (`LFM2.5-1.2B-Q4_0`, `t=8`: prefill `14.7 tok/s`, decode `9.7 tok/s`) dimostrano che il prefill rappresenta ~90% della latenza di step (`68 ms/tok`):
- **Target L2 ottimale:** `<= 1024 byte` UTF-8 (~180–260 token UI) e **max `24` nodi interattivi** (con ranking goal-aware).
- **Hard cap assoluto:** `1536 byte` UTF-8 (modalità estesa `2048 byte` solo per diagnostica/L1 debug).
- **Determinismo:** l'output deve essere riproducibile a parità di stato UI e goal per consentire loop detection via `ui_hash`.
- **Sicurezza:** mai esporre valori di campi `password=true` (sostituiti con `***`).

## 2. Grammatica testuale del payload `ui_tree`

### Riga 1 — Header (obbligatoria)
```text
APP <package_name> SCR <width>x<height>[ WIN <short_window_name>]
```
- `<package_name>`: package foreground (es. `com.spotify.music`) o `unknown`.
- `<width>x<height>`: risoluzione viewport reale in pixel (`1080x2400` su `SM-A515F`).
- `WIN`: opzionale (solo da `AccessibilityService`, omesso da `uiautomator dump`), max 32 char.

### Righe 2..3 — Marker surface opache (opzionali, max 2)
Emessi se un nodo di classe opaca (`WebView`, `SurfaceView`, `TextureView`, `GLSurfaceView`, `*MapView*`, `*MapFragment*`) copre `>= 35%` dell'area schermo e ha `<= 2` discendenti interattivi visibili:
```text
!OPAQUE <KIND> (<cx>,<cy>) cov=<pct>%
```
- `<KIND>`: `WEB` | `MAP` | `CANVAS` (verificato live su HERE WeGo: `!OPAQUE CANVAS (540,1200) cov=100%`).
- Scopo: avvisa Orchestrator e SLM che la mappa/canvas sottostante non è ispezionabile; l'SLM deve usare un controllo visibile sovrapposto (es. `[3] INP id=search_text_field`), `intent`, `back` o `fail(OPAQUE_SURFACE)`.

### Righe successive — Nodi UI
Due categorie distinte per impedire all'SLM di fare `tap` su testo statico:

1. **Nodi interattivi (ricevono ID effimero intero `[1]..[N]`):**
   ```text
   [<id>] <ROLE> "<label>"[ id=<short_res_id>][ <flags...>]
   ```
   - `<id>`: intero sequenziale `1..24` (default L2; max `50` in modalità estesa) legato a `snapshot_id` in una mappa thread-safe `Int -> AccessibilityNodeInfo`.
   - Un nodo riceve `[id]` se `enabled == true`, è azionabile (`clickable`, `long-clickable`, `editable`, `checkable`, `scrollable`) e **non è un nodo ghost** (nodi `ITM`/`ROW`/`IMG` privi sia di `label` sia di `res_id` vengono scartati).
   - Se `enabled == false`, viene emesso **senza ID** con prefisso `-` e flag `dis`.

2. **Nodi contestuali non interattivi (nessun ID, prefisso `-`, max 6 in L2):**
   ```text
   - <ROLE> "<label>"[ <flags...>]
   ```

### Tabella `<ROLE>` (3 caratteri)
| Codice | Classi Android / Condizioni |
|---|---|
| `BTN` | `Button`, `ImageButton`, `FloatingActionButton`, `MaterialButton`, `AppCompatButton` |
| `INP` | `EditText`, `AutoCompleteTextView`, `SearchAutoComplete` o `editable=true` |
| `SWT` | `Switch`, `SwitchCompat`, `MaterialSwitch`, `ToggleButton` |
| `CHK` | `CheckBox`, `CheckedTextView`, `RadioButton` |
| `TAB` | `*Tab*`, `*BottomNavigationItemView*`, `*NavigationBarItemView*` |
| `SCR` | `RecyclerView`, `ListView`, `ScrollView`, `NestedScrollView`, `HorizontalScrollView`, `ViewPager*` (solo se `scrollable=true`) |
| `WEB` | `WebView` |
| `IMG` | `ImageView` (solo se interattivo con `label` o `res_id`) |
| `ROW` | Contenitore cliccabile (`ViewGroup`, `LinearLayout`, `FrameLayout`, `ConstraintLayout`, `RelativeLayout`, `CardView`) con testo dei figli fuso |
| `ITM` | Fallback generico interattivo (`TextView`/`View` cliccabile con `label` o `res_id`) |
| `TXT` | Testo informativo non interattivo (`- TXT "..."`) |

### Flag compatti (emessi solo se veri/applicabili)
| Flag | Significato |
|---|---|
| `on` / `off` | Stato `checked` (solo se `checkable=true`) |
| `sel` | `selected=true` |
| `dis` | `enabled=false` |
| `pw` | `password=true` (label forzata a `***`) |
| `scr` | `scrollable=true` (se il ruolo non è già `SCR`) |
| `id=<res>` | Suffisso dopo `:id/` del `viewIdResourceName`, max 24 char; omesso se numerico o `<= 2` char |

## 3. Pipeline di pruning deterministica (8 fasi)
1. **Filtro visibilità e bounds:** scarta `visibleToUser == false`, area `<= 0` e nodi fuori `[0..W, 0..H]` (dimensione schermo ricavata dai soli nodi root diretti, mai dai discendenti off-screen di `RecyclerView`).
2. **Filtro SystemUI:** se il package foreground non è `com.android.systemui`, scarta i nodi `com.android.systemui`.
3. **Rilevamento surface opache:** registra fino a 2 marker `!OPAQUE` (`cov >= 35%`, `interactive_children <= 2`).
4. **Collasso contenitori cliccabili (Text Absorption):** un nodo azionabile assorbe `text` e `contentDescription` unici dei discendenti non interattivi (fermandosi ai figli a loro volta interattivi), separati da ` | `, max 64 char.
5. **Rimozione rumore e nodi ghost:** scarta container vuoti e nodi interattivi `ITM`/`ROW`/`IMG` privi sia di `label` sia di `resource-id` (click-catcher trasparenti osservati su Spotify e HERE WeGo).
6. **Sanitizzazione e deduplicazione:** rimuove glifi Unicode Private Use Area (`U+E000..U+F8FF`, `U+FFFD`), collassa whitespace, sostituisce `"` con `'`, tronca a 64 char (`~`), deduplica per `(role, label, bounds)`.
7. **Goal-Aware Priority Ranking (quando `nodi > max_nodes`):**
   Se i nodi interattivi superano `max_nodes` (default `24` per L2), assegna uno score di selezione prima di riordinare in reading order `(y // 24, x)`:
   - `+50` match token del `goal` (con mini-dizionario bilingue IT↔EN: `cerca↔search`, `riproduci/avvia/musica↔play/pause`, `impostazioni↔settings`, `indietro↔back/navigate`, `naviga/mappa↔route/directions/start`, `libreria↔library`, `pausa↔pause`) su `label` o `res_id`.
   - `+30` ruolo ad alta utilità di controllo (`INP`, `BTN`, `SWT`, `CHK`, `TAB`).
   - `+20` controlli globali riconosciuti (`search`, `play`, `pause`, `tab`, `back`, `navigate`, `submit`, `send`, `confirm`, `next`, `prev`) in `label` o `res_id`.
   - `+10` nodo `SCR` (consente lo scroll).
   - Seleziona i top `max_nodes` per score (a parità, ordine visivo) e poi li riordina in reading order prima di assegnare `[1]..[N]`.
8. **Budget UTF-8 (`<= 1024 B` target L2 / `<= 1536 B` hard cap):**
   Se il payload supera il limite: (a) rimuove le righe `- TXT`, (b) rimuove `id=...` dai nodi `ROW`/`ITM` con label non vuota, (c) taglia i nodi a priorità più bassa (mantenendo quelli ad alto score!) aggiungendo `...TRUNCATED`.

## 4. `snapshot_id` e `ui_hash` (staleness + loop detection)
- **`snapshot_id`:** `uint64` monotono invalidato da ogni `AccessibilityEvent` di tipo `TYPE_WINDOW_STATE_CHANGED` (o cambio package/finestra).
- **`ui_hash`:** primi 16 hex di `SHA-256(normalize(pruned_ui))` normalizzando timer (`\b\d{1,2}:\d{2}(:\d{2})?\b` → `<T>`) e percentuali (`\b\d{1,3}%\b` → `<P>`).
- **Nota bilingue:** su `SM-A515F` le UI di sistema e app possono essere in inglese mentre i goal sono in italiano; le label non vengono tradotte nel `ui_tree` (restano fedeli allo schermo), ma il ranking goal-aware e il system prompt L2 gestiscono esplicitamente la corrispondenza IT↔EN.
