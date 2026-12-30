#include "llama_engine.h"
#include "sys_metrics.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>
#include <sys/stat.h>
#include <unistd.h>

namespace worker {

namespace {

// Fallback embedded di specs/action.gbnf se --grammar non è specificato
const char * kEmbeddedActionGbnf = R"GBNF(
root ::= "{" (
    tap-action |
    type-action |
    scroll-action |
    intent-action |
    back-action |
    done-action |
    fail-action
  ) "}"

intent-root ::= "{" (
    intent-action |
    fail-action
  ) "}"

tap-action    ::= "\"action\":\"tap\",\"target_id\":" pos-id ",\"reason_code\":" step-reason
type-action   ::= "\"action\":\"type\",\"target_id\":" pos-id ",\"text\":" safe-text ",\"reason_code\":" step-reason
scroll-action ::= "\"action\":\"scroll\",\"target_id\":" nonneg-id ",\"text\":" scroll-dir ",\"reason_code\":" scroll-reason
intent-action ::= "\"action\":\"intent\",\"text\":" intent-uri ",\"reason_code\":\"USE_L0_INTENT\""
back-action   ::= "\"action\":\"back\",\"reason_code\":\"NAV_BACK\""
done-action   ::= "\"action\":\"done\",\"reason_code\":\"GOAL_ACHIEVED\""
fail-action   ::= "\"action\":\"fail\",\"reason_code\":" fail-reason

pos-id        ::= [1-9] [0-9]?
nonneg-id     ::= "0" | pos-id
scroll-dir    ::= "\"down\"" | "\"up\"" | "\"left\"" | "\"right\""

intent-uri    ::= "\"" (
    "nav:" safe-char{1,120} |
    "geo:" safe-char{1,120} |
    "settings:" settings-key |
    "media:" media-key |
    "app:" app-key
  ) "\""

settings-key  ::= "wifi" | "bluetooth" | "location" | "sound" | "display" | "battery" | "airplane" | "dnd" | "apps" | "main"
media-key     ::= "play" | "pause" | "toggle" | "next" | "prev" | "stop"
app-key       ::= "music" | "nav" | "settings" | "messaging"

safe-text     ::= "\"" safe-char{1,120} "\""
safe-char     ::= [^"\\\x7F\x00-\x1F] | "\\" ["\\/]

step-reason   ::= "\"MATCH_GOAL\"" | "\"ENTER_QUERY\"" | "\"DISMISS_POPUP\"" | "\"NAV_STEP\""
scroll-reason ::= "\"SCROLL_SEARCH\"" | "\"SCROLL_MORE\""
fail-reason   ::= "\"OPAQUE_SURFACE\"" | "\"BLOCKED_APP\"" | "\"NOT_FOUND\"" | "\"NEED_CONFIRM\"" | "\"STUCK\""
)GBNF";

struct PrefixCacheDiskHeader {
    uint32_t magic;          // 'AIPC' = 0x41495043
    uint32_t version;        // 1
    uint64_t prompt_hash;    // FNV-1a 64-bit del system prompt
    uint64_t model_size;     // st_size del GGUF
    int64_t  model_mtime;    // st_mtime del GGUF
    uint32_t n_ctx;          // n_ctx corrente
    int32_t  n_tokens;       // numero token del prefix
    uint64_t payload_bytes;  // dimensione esatta state seq 0
};

constexpr uint32_t kPrefixMagic   = 0x41495043u;
constexpr uint32_t kPrefixVersion = 1u;

void quiet_llama_log(enum ggml_log_level level, const char * text, void *) {
    if (level >= GGML_LOG_LEVEL_ERROR && text) {
        std::fputs(text, stderr);
    }
}

std::string basename_of(const std::string & path) {
    const size_t pos = path.find_last_of("/\\");
    return (pos == std::string::npos) ? path : path.substr(pos + 1);
}

bool ensure_dir_0700(const std::string & dir) {
    if (dir.empty()) return false;
    if (::mkdir(dir.c_str(), 0700) != 0 && errno != EEXIST) {
        return false;
    }
    ::chmod(dir.c_str(), 0700);
    return true;
}

} // namespace

LlamaEngine::LlamaEngine(const WorkerConfig & cfg) : cfg_(cfg) {
    llama_log_set(quiet_llama_log, nullptr);
    llama_backend_init();
    grammar_text_ = load_grammar_text();
    model_id_ = basename_of(cfg_.model_path);

    struct stat st{};
    if (!cfg_.model_path.empty() && ::stat(cfg_.model_path.c_str(), &st) == 0) {
        model_size_ = static_cast<uint64_t>(st.st_size);
        model_mtime_ = static_cast<int64_t>(st.st_mtime);
    }
}

LlamaEngine::~LlamaEngine() {
    unload();
    llama_backend_free();
}

int64_t LlamaEngine::now_mono_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

bool LlamaEngine::abort_callback(void * data) {
    auto * st = static_cast<AbortState *>(data);
    if (!st) return false;
    if (st->cancel.load(std::memory_order_relaxed)) return true;
    const int64_t dl = st->deadline_ms.load(std::memory_order_relaxed);
    if (dl > 0 && now_mono_ms() >= dl) return true;
    return false;
}

uint64_t LlamaEngine::fnv1a_64(const std::string & s) {
    uint64_t h = 14695981039346656037ULL;
    for (unsigned char c : s) {
        h ^= static_cast<uint64_t>(c);
        h *= 1099511628211ULL;
    }
    return h;
}

std::string LlamaEngine::normalize_domain(const std::string & mode, const std::string & requested_domain) {
    if (mode == "parse_intent") {
        return "parse_intent";
    }
    if (requested_domain == "nav" || requested_domain == "music" ||
        requested_domain == "settings" || requested_domain == "messaging" ||
        requested_domain == "general") {
        return requested_domain;
    }
    return "general";
}

bool LlamaEngine::parse_hex_cpumask(const std::string & hex, bool out_mask[GGML_MAX_N_THREADS], bool & is_subset) {
    std::memset(out_mask, 0, sizeof(bool) * GGML_MAX_N_THREADS);
    is_subset = false;
    if (hex.empty()) return false;
    std::string s = hex;
    if (s.rfind("0x", 0) == 0 || s.rfind("0X", 0) == 0) {
        s = s.substr(2);
    }
    if (s.empty()) return false;

    uint64_t bits = 0;
    try {
        bits = std::stoull(s, nullptr, 16);
    } catch (...) {
        return false;
    }
    if (bits == 0) return false;

    int set_count = 0;
    for (int i = 0; i < 64 && i < GGML_MAX_N_THREADS; ++i) {
        if ((bits >> i) & 1ULL) {
            out_mask[i] = true;
            set_count++;
        }
    }
    // Su Exynos 9611 (8 core): 0xff abilita tutti gli 8 core; 0xf0 solo cpu4..7 (A73)
    is_subset = (bits != 0xffULL && set_count > 0);
    return set_count > 0;
}

std::string LlamaEngine::load_grammar_text() const {
    if (!cfg_.grammar_path.empty()) {
        std::ifstream ifs(cfg_.grammar_path);
        if (ifs) {
            std::ostringstream oss;
            oss << ifs.rdbuf();
            const std::string content = oss.str();
            if (!content.empty()) return content;
        }
    }
    return std::string(kEmbeddedActionGbnf);
}

std::string LlamaEngine::build_system_prefix_prompt(const std::string & domain) const {
    // Prompt statici per dominio (~160-220 token ciascuno) -> prefix state salvabile su disco (~3 MiB/dominio).
    // Nota BOS: non inserire <|startoftext|>; add_special=true aggiunge BOS dal metadata GGUF.
    if (domain == "parse_intent") {
        static const char * kParseIntentSys =
            "<|im_start|>system\n"
            "You parse Italian or English phone commands (even with typos) into 1 compact JSON intent or fail.\n"
            "Rules:\n"
            "- For ANY navigation/directions request, emit nav:<destination> preserving the exact place/nickname in Italian (do NOT translate 'casa' to 'home', strip app names like 'usando here we go').\n"
            "- For system settings, emit settings:<wifi|bluetooth|location|sound|display|battery|airplane|dnd|apps|main>.\n"
            "- For media playback control, emit media:<play|pause|toggle|next|prev|stop>.\n"
            "- To open an app, emit app:<music|nav|settings|messaging>.\n"
            "- If the goal is nonsense or unsupported, emit fail with NOT_FOUND.\n"
            "Examples:\n"
            "GOAL: avvuia navigazione verso casa usando here we go -> {\"action\":\"intent\",\"text\":\"nav:casa\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "GOAL: portami a casa di teresa -> {\"action\":\"intent\",\"text\":\"nav:casa di teresa\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "GOAL: vorrei raggiungere la stazione di Bologna -> {\"action\":\"intent\",\"text\":\"nav:stazione di Bologna\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "GOAL: apri impostazioni wifi -> {\"action\":\"intent\",\"text\":\"settings:wifi\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "GOAL: ferma la musica -> {\"action\":\"intent\",\"text\":\"media:pause\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "GOAL: scrivi un messaggio -> {\"action\":\"intent\",\"text\":\"app:messaging\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "GOAL: blabla comando inesistente -> {\"action\":\"fail\",\"reason_code\":\"NOT_FOUND\"}"
            "<|im_end|>\n";
        return std::string(kParseIntentSys);
    }

    if (domain == "nav") {
        static const char * kNavSys =
            "<|im_start|>system\n"
            "You are an Android navigation UI agent (HERE WeGo / Organic Maps / OsmAnd). Output ONLY 1 compact JSON object.\n"
            "GOAL may be in Italian while UI labels are English or Italian.\n"
            "Navigation rules:\n"
            "1. ALWAYS prefer saved/favorite shortcuts (Home, Casa, named place pills under Search) matching GOAL before searching.\n"
            "2. If a previous route or guidance blocks the screen, tap dismiss_button or stop_guidance_button.\n"
            "3. When a matching place/route is visible, tap Directions / place_detail_get_directions_button or start_guidance_button to start guidance.\n"
            "4. If no saved shortcut matches and search is needed, tap search_text_field or emit intent nav:<dest> / geo:0,0?q=<dest>.\n"
            "5. Pick exact [id] from UI; never invent IDs; if guidance is already active (depart_maneuver/stop_guidance_button for the right goal), emit done.\n"
            "Examples:\n"
            "{\"action\":\"tap\",\"target_id\":4,\"reason_code\":\"MATCH_GOAL\"}\n"
            "{\"action\":\"intent\",\"text\":\"geo:0,0?q=Milano\",\"reason_code\":\"USE_L0_INTENT\"}\n"
            "{\"action\":\"done\",\"reason_code\":\"GOAL_ACHIEVED\"}"
            "<|im_end|>\n";
        return std::string(kNavSys);
    }

    if (domain == "music") {
        static const char * kMusicSys =
            "<|im_start|>system\n"
            "You are an Android music player UI agent (Spotify). Output ONLY 1 compact JSON object.\n"
            "GOAL may be in Italian while UI labels are English or Italian (Cerca=Search, Riproduci=Play, Pausa=Pause).\n"
            "Music rules:\n"
            "1. Pick exact [id] from UI; never invent IDs.\n"
            "2. Tap matching track/artist ROW or Play button; do NOT tap the same INP twice with identical text.\n"
            "3. For pure play/pause/next/prev commands, emit media:play/pause/next/prev.\n"
            "Examples:\n"
            "{\"action\":\"tap\",\"target_id\":3,\"reason_code\":\"MATCH_GOAL\"}\n"
            "{\"action\":\"type\",\"target_id\":1,\"text\":\"Queen\",\"reason_code\":\"ENTER_QUERY\"}\n"
            "{\"action\":\"intent\",\"text\":\"media:pause\",\"reason_code\":\"USE_L0_INTENT\"}"
            "<|im_end|>\n";
        return std::string(kMusicSys);
    }

    if (domain == "messaging") {
        static const char * kMessagingSys =
            "<|im_start|>system\n"
            "You are an Android messaging UI agent (Telegram / WhatsApp / Signal / SMS) in DRAFT-ONLY mode. Output ONLY 1 compact JSON object.\n"
            "GOAL may be in Italian while UI labels are English or Italian (Cerca=Search, Messaggio=Message).\n"
            "Messaging rules (STRICT SAFETY):\n"
            "1. Search/open the requested contact chat first.\n"
            "2. Type the requested message text into the compose input field (INP).\n"
            "3. IMMEDIATELY emit done once the text is typed as a draft.\n"
            "4. NEVER tap Send, Invia, Inoltra, or Forward buttons.\n"
            "Examples:\n"
            "{\"action\":\"tap\",\"target_id\":2,\"reason_code\":\"MATCH_GOAL\"}\n"
            "{\"action\":\"type\",\"target_id\":4,\"text\":\"Arrivo tra 10 minuti\",\"reason_code\":\"ENTER_QUERY\"}\n"
            "{\"action\":\"done\",\"reason_code\":\"GOAL_ACHIEVED\"}"
            "<|im_end|>\n";
        return std::string(kMessagingSys);
    }

    if (domain == "settings") {
        static const char * kSettingsSys =
            "<|im_start|>system\n"
            "You are an Android Settings UI agent. Output ONLY 1 compact JSON object.\n"
            "GOAL may be in Italian while UI labels are English or Italian (Rete=Network, Batteria=Battery, Schermo=Display, Posizione=Location, Cerca=Search).\n"
            "Rules: pick exact [id] from UI; toggle SWT/CHK directly if visible; otherwise tap matching category ROW or scroll down; emit done once target state is already set.\n"
            "Examples:\n"
            "{\"action\":\"tap\",\"target_id\":2,\"reason_code\":\"MATCH_GOAL\"}\n"
            "{\"action\":\"scroll\",\"target_id\":0,\"text\":\"down\",\"reason_code\":\"SCROLL_SEARCH\"}\n"
            "{\"action\":\"done\",\"reason_code\":\"GOAL_ACHIEVED\"}"
            "<|im_end|>\n";
        return std::string(kSettingsSys);
    }

    // Default "general"
    static const char * kGeneralSys =
        "<|im_start|>system\n"
        "You are an Android UI agent. Output ONLY 1 compact JSON object matching GOAL.\n"
        "GOAL may be in Italian while UI labels are in English or Italian "
        "(Cerca=Search, Impostazioni=Settings, Premi Play=Play, Naviga=Directions).\n"
        "Rules: pick exact [id] from UI; never invent IDs; on !OPAQUE maps use intent nav: or visible INP; never repeat a failed action.\n"
        "Examples:\n"
        "{\"action\":\"tap\",\"target_id\":3,\"reason_code\":\"MATCH_GOAL\"}\n"
        "{\"action\":\"type\",\"target_id\":1,\"text\":\"Queen\",\"reason_code\":\"ENTER_QUERY\"}\n"
        "{\"action\":\"intent\",\"text\":\"nav:Milano\",\"reason_code\":\"USE_L0_INTENT\"}\n"
        "{\"action\":\"scroll\",\"target_id\":0,\"text\":\"down\",\"reason_code\":\"SCROLL_SEARCH\"}"
        "<|im_end|>\n";
    return std::string(kGeneralSys);
}

std::string LlamaEngine::build_dynamic_suffix_prompt(const InferRequest & req) const {
    std::ostringstream oss;
    oss << "<|im_start|>user\n";
    oss << "MODE: " << req.mode << "\n";
    oss << "GOAL: " << req.goal << "\n";

    oss << "HISTORY: ";
    if (!req.history.is_array() || req.history.empty()) {
        oss << "none\n";
    } else {
        const size_t start = req.history.size() > 2 ? req.history.size() - 2 : 0;
        for (size_t i = start; i < req.history.size(); ++i) {
            if (i > start) oss << " ; ";
            oss << req.history[i].dump();
        }
        oss << "\n";
    }

    if (req.ui_tree.empty()) {
        oss << "UI: (none)\n";
    } else {
        oss << "UI:\n" << req.ui_tree;
        if (req.ui_tree.back() != '\n') oss << "\n";
    }
    oss << "<|im_end|>\n<|im_start|>assistant\n";
    if (cfg_.profile == "qwen35") {
        // Disabilita thinking coerentemente con il chat_template GGUF Qwen3.5
        oss << "<think>\n\n</think>\n\n";
    }
    return oss.str();
}

std::vector<llama_token> LlamaEngine::tokenize_locked(
    const std::string & text,
    bool add_special,
    bool parse_special
) const {
    if (!vocab_ || text.empty()) return {};
    int32_t cap = static_cast<int32_t>(text.size()) + 16;
    std::vector<llama_token> tokens(cap);
    int32_t n = llama_tokenize(
        vocab_,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        tokens.data(),
        cap,
        add_special,
        parse_special
    );
    if (n < 0) {
        cap = -n + 4;
        tokens.resize(cap);
        n = llama_tokenize(
            vocab_,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            tokens.data(),
            cap,
            add_special,
            parse_special
        );
    }
    if (n < 0) return {};
    tokens.resize(n);
    return tokens;
}

int32_t LlamaEngine::decode_tokens_locked(
    const std::vector<llama_token> & tokens,
    int32_t start_pos,
    bool want_last_logits
) {
    if (tokens.empty()) return 0;
    const int32_t chunk_max = static_cast<int32_t>(cfg_.n_batch);
    llama_batch batch = llama_batch_init(chunk_max, 0, 1);

    int32_t rc = 0;
    int32_t offset = 0;
    const int32_t total = static_cast<int32_t>(tokens.size());
    while (offset < total) {
        if (abort_callback(&abort_state_)) {
            rc = 2;
            break;
        }
        const int32_t n = std::min(chunk_max, total - offset);
        batch.n_tokens = n;
        for (int32_t i = 0; i < n; ++i) {
            batch.token[i] = tokens[offset + i];
            batch.pos[i] = start_pos + offset + i;
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = (want_last_logits && (offset + i == total - 1)) ? 1 : 0;
        }
        rc = llama_decode(ctx_, batch);
        if (rc != 0) break;
        offset += n;
    }

    llama_batch_free(batch);
    return rc;
}

void LlamaEngine::configure_threadpool_locked(int32_t threads, const std::string & cpu_mask) {
    const int32_t clamped = std::clamp(threads, 1, 8);
    const std::string eff_mask = cpu_mask.empty() ? cfg_.default_cpu_mask : cpu_mask;
    if (threadpool_ && tp_threads_ == clamped && tp_mask_ == eff_mask) {
        return;
    }
    if (ctx_ && threadpool_) {
        llama_detach_threadpool(ctx_);
    }
    if (threadpool_) {
        ggml_threadpool_free(threadpool_);
        threadpool_ = nullptr;
    }

    ggml_threadpool_params tpp = ggml_threadpool_params_default(clamped);
    bool is_subset = false;
    if (parse_hex_cpumask(eff_mask, tpp.cpumask, is_subset)) {
        tpp.strict_cpu = is_subset;
    }
    threadpool_ = ggml_threadpool_new(&tpp);
    tp_threads_ = clamped;
    tp_mask_ = eff_mask;
    if (ctx_) {
        llama_set_n_threads(ctx_, clamped, clamped);
        if (threadpool_) {
            llama_attach_threadpool(ctx_, threadpool_, threadpool_);
        }
    }
}

std::string LlamaEngine::prefix_disk_path(const std::string & domain) const {
    if (cfg_.cache_dir.empty()) return "";
    return cfg_.cache_dir + "/prefix_" + domain + ".bin";
}

bool LlamaEngine::load_prefix_from_disk_locked(
    const std::string & domain,
    uint64_t prompt_hash,
    PrefixEntry & out_entry
) const {
    const std::string path = prefix_disk_path(domain);
    if (path.empty()) return false;

    FILE * f = std::fopen(path.c_str(), "rb");
    if (!f) return false;

    PrefixCacheDiskHeader hdr{};
    if (std::fread(&hdr, sizeof(hdr), 1, f) != 1) {
        std::fclose(f);
        return false;
    }
    if (hdr.magic != kPrefixMagic ||
        hdr.version != kPrefixVersion ||
        hdr.prompt_hash != prompt_hash ||
        hdr.model_size != model_size_ ||
        hdr.model_mtime != model_mtime_ ||
        hdr.n_ctx != cfg_.n_ctx ||
        hdr.n_tokens <= 0 ||
        hdr.payload_bytes == 0 ||
        hdr.payload_bytes > 64ULL * 1024ULL * 1024ULL) {
        std::fclose(f);
        return false;
    }

    std::vector<uint8_t> buf(static_cast<size_t>(hdr.payload_bytes));
    const size_t nread = std::fread(buf.data(), 1, buf.size(), f);
    std::fclose(f);
    if (nread != buf.size()) return false;

    out_entry.state = std::move(buf);
    out_entry.n_tokens = hdr.n_tokens;
    return true;
}

void LlamaEngine::save_prefix_to_disk_locked(
    const std::string & domain,
    uint64_t prompt_hash,
    const PrefixEntry & entry
) const {
    if (cfg_.cache_dir.empty() || entry.state.empty() || entry.n_tokens <= 0) return;
    if (!ensure_dir_0700(cfg_.cache_dir)) return;

    const std::string final_path = prefix_disk_path(domain);
    const std::string tmp_path = final_path + ".tmp";

    FILE * f = std::fopen(tmp_path.c_str(), "wb");
    if (!f) return;

    PrefixCacheDiskHeader hdr{};
    hdr.magic = kPrefixMagic;
    hdr.version = kPrefixVersion;
    hdr.prompt_hash = prompt_hash;
    hdr.model_size = model_size_;
    hdr.model_mtime = model_mtime_;
    hdr.n_ctx = cfg_.n_ctx;
    hdr.n_tokens = entry.n_tokens;
    hdr.payload_bytes = static_cast<uint64_t>(entry.state.size());

    bool ok = (std::fwrite(&hdr, sizeof(hdr), 1, f) == 1) &&
              (std::fwrite(entry.state.data(), 1, entry.state.size(), f) == entry.state.size());
    std::fclose(f);

    if (!ok) {
        ::unlink(tmp_path.c_str());
        return;
    }
    ::chmod(tmp_path.c_str(), 0600);
    if (::rename(tmp_path.c_str(), final_path.c_str()) != 0) {
        ::unlink(tmp_path.c_str());
    } else {
        std::fprintf(stderr, "[worker] prefix cache saved to disk: %s (%zu KiB)\n",
                     final_path.c_str(), entry.state.size() / 1024);
    }
}

bool LlamaEngine::ensure_prefix_for_domain_locked(
    const std::string & domain,
    const PrefixEntry *& out_entry,
    std::string & out_source,
    int64_t & out_build_ms,
    std::string & err_code,
    std::string & err_msg
) {
    out_entry = nullptr;
    out_source = "none";
    out_build_ms = 0;

    // 1. RAM hit (0 ms)
    auto it = prefix_cache_ram_.find(domain);
    if (it != prefix_cache_ram_.end() && !it->second.state.empty() && it->second.n_tokens > 0) {
        out_entry = &it->second;
        out_source = "ram";
        return true;
    }

    const std::string sys_prompt = build_system_prefix_prompt(domain);
    const uint64_t prompt_hash = fnv1a_64(cfg_.profile + "|" + sys_prompt);
    const int64_t t0 = now_mono_ms();

    // 2. Disk hit (~10-25 ms invece di ~16 s di prefill!)
    PrefixEntry disk_entry;
    if (load_prefix_from_disk_locked(domain, prompt_hash, disk_entry)) {
        llama_memory_clear(llama_get_memory(ctx_), true);
        const size_t restored = llama_state_seq_set_data(ctx_, disk_entry.state.data(), disk_entry.state.size(), 0);
        if (restored > 0) {
            auto ins = prefix_cache_ram_.emplace(domain, std::move(disk_entry));
            out_entry = &ins.first->second;
            out_source = "disk";
            out_build_ms = now_mono_ms() - t0;
            std::fprintf(stderr, "[worker] prefix cache DISK hit [%s]: %d tokens, %zu KiB (%lld ms)\n",
                         domain.c_str(), out_entry->n_tokens, out_entry->state.size() / 1024,
                         static_cast<long long>(out_build_ms));
            return true;
        }
        // File corrotto o incompatibile: rimuovi e ricostruisci
        ::unlink(prefix_disk_path(domain).c_str());
    }

    // 3. Prima generazione per questo dominio (prefill + serialize + salva su disco)
    const auto tokens = tokenize_locked(sys_prompt, /*add_special=*/true, /*parse_special=*/true);
    if (tokens.empty() || tokens.size() >= cfg_.n_ctx - 64) {
        return true; // fallback senza cache
    }

    llama_memory_clear(llama_get_memory(ctx_), true);
    // Salva e ripristina deadline durante il primo build una-tantum (rispettando comunque cancel!)
    const int64_t saved_dl = abort_state_.deadline_ms.exchange(0, std::memory_order_acq_rel);
    const int32_t rc = decode_tokens_locked(tokens, /*start_pos=*/0, /*want_last_logits=*/true);
    abort_state_.deadline_ms.store(saved_dl, std::memory_order_release);

    if (rc != 0) {
        llama_memory_clear(llama_get_memory(ctx_), true);
        if (abort_callback(&abort_state_)) {
            err_code = abort_state_.cancel.load(std::memory_order_acquire) ? "ERR_CANCELLED" : "ERR_TIMEOUT";
            err_msg = "Aborted while building prefix cache for domain=" + domain;
            return false;
        }
        return true;
    }

    const size_t sz = llama_state_seq_get_size(ctx_, 0);
    if (sz == 0) return true;
    PrefixEntry built;
    built.state.resize(sz);
    const size_t written = llama_state_seq_get_data(ctx_, built.state.data(), sz, 0);
    if (written == 0) return true;
    built.state.resize(written);
    built.n_tokens = static_cast<int32_t>(tokens.size());

    out_build_ms = now_mono_ms() - t0;
    std::fprintf(stderr, "[worker] prefix cache BUILT [%s]: %d tokens, %zu KiB (%lld ms)\n",
                 domain.c_str(), built.n_tokens, built.state.size() / 1024,
                 static_cast<long long>(out_build_ms));

    save_prefix_to_disk_locked(domain, prompt_hash, built);
    auto ins = prefix_cache_ram_.emplace(domain, std::move(built));
    out_entry = &ins.first->second;
    out_source = "built";
    return true;
}

bool LlamaEngine::ensure_loaded_locked(
    int32_t threads,
    const std::string & cpu_mask,
    std::string & err_code,
    std::string & err_msg,
    int64_t & out_load_ms
) {
    out_load_ms = 0;
    if (model_ && ctx_) {
        configure_threadpool_locked(threads, cpu_mask);
        return true;
    }

    // Pre-load RAM gate calibrato su SM-A515F (3569 MiB RAM + 1784 MiB zram0)
    const MemSnapshot mem = read_mem_snapshot();
    const uint64_t avail_mb = mem.mem_avail_kb / 1024;
    const uint64_t swap_free_mb = mem.swap_free_kb / 1024;
    const bool mem_ok = (mem.mem_avail_kb == 0) ||
        (avail_mb >= cfg_.min_ram_avail_mb) ||
        (avail_mb >= 320 && swap_free_mb >= 768);
    if (!mem_ok) {
        err_code = "ERR_LOW_MEMORY";
        err_msg = "MemAvailable " + std::to_string(avail_mb) + " MiB (SwapFree " +
                  std::to_string(swap_free_mb) + " MiB) < " +
                  std::to_string(cfg_.min_ram_avail_mb) + " MiB gate";
        return false;
    }

    state_.store(1, std::memory_order_release); // loading
    const int64_t t0 = now_mono_ms();

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP;

    model_ = llama_model_load_from_file(cfg_.model_path.c_str(), mparams);
    if (!model_) {
        state_.store(0, std::memory_order_release);
        err_code = "ERR_MODEL_LOAD";
        err_msg = "Failed to load GGUF model: " + cfg_.model_path;
        return false;
    }
    vocab_ = llama_model_get_vocab(model_);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = cfg_.n_ctx;
    cparams.n_batch = cfg_.n_batch;
    cparams.n_ubatch = cfg_.n_batch;
    cparams.n_seq_max = 1;
    cparams.n_threads = std::clamp(threads, 1, 8);
    cparams.n_threads_batch = std::clamp(threads, 1, 8);
    cparams.offload_kqv = false;
    cparams.op_offload = false;
    cparams.no_perf = true;
    cparams.abort_callback = &LlamaEngine::abort_callback;
    cparams.abort_callback_data = &abort_state_;

    ctx_ = llama_init_from_model(model_, cparams);
    if (!ctx_) {
        unload_locked();
        err_code = "ERR_OOM";
        err_msg = "llama_init_from_model failed (n_ctx=" + std::to_string(cfg_.n_ctx) + ")";
        return false;
    }

    configure_threadpool_locked(threads, cpu_mask);

    out_load_ms = now_mono_ms() - t0;
    last_used_ms_.store(now_mono_ms(), std::memory_order_release);
    state_.store(2, std::memory_order_release); // ready
    return true;
}

void LlamaEngine::unload() {
    std::lock_guard<std::mutex> lk(engine_mu_);
    unload_locked();
}

void LlamaEngine::unload_locked() {
    prefix_cache_ram_.clear();

    if (ctx_) {
        if (threadpool_) {
            llama_detach_threadpool(ctx_);
        }
        llama_free(ctx_);
        ctx_ = nullptr;
    }
    if (threadpool_) {
        ggml_threadpool_free(threadpool_);
        threadpool_ = nullptr;
    }
    tp_threads_ = 0;
    tp_mask_.clear();

    if (model_) {
        llama_model_free(model_);
        model_ = nullptr;
    }
    vocab_ = nullptr;
    state_.store(0, std::memory_order_release); // idle_unloaded
}

void LlamaEngine::check_idle_unload() {
    if (cfg_.idle_unload_sec <= 0) return;
    if (state_.load(std::memory_order_acquire) != 2) return;
    const int64_t last = last_used_ms_.load(std::memory_order_acquire);
    if (last <= 0) return;
    const int64_t idle_ms = now_mono_ms() - last;
    if (idle_ms >= static_cast<int64_t>(cfg_.idle_unload_sec) * 1000LL) {
        std::unique_lock<std::mutex> lk(engine_mu_, std::try_to_lock);
        if (!lk.owns_lock()) return;
        if (state_.load(std::memory_order_acquire) == 2 &&
            (now_mono_ms() - last_used_ms_.load(std::memory_order_acquire)) >=
                static_cast<int64_t>(cfg_.idle_unload_sec) * 1000LL) {
            std::fprintf(stderr, "[worker] idle %lld ms >= %d s -> unloading model\n",
                         static_cast<long long>(idle_ms), cfg_.idle_unload_sec);
            unload_locked();
        }
    }
}

bool LlamaEngine::request_cancel(const std::string & target_req_id) {
    std::lock_guard<std::mutex> lk(active_req_mu_);
    if (active_req_id_.empty()) return false;
    if (!target_req_id.empty() && target_req_id != active_req_id_) return false;
    abort_state_.cancel.store(true, std::memory_order_release);
    return true;
}

nlohmann::json LlamaEngine::health_json() const {
    const MemSnapshot mem = read_mem_snapshot();
    const int st = state_.load(std::memory_order_acquire);
    const char * st_str = "idle_unloaded";
    switch (st) {
        case 1: st_str = "loading"; break;
        case 2: st_str = "ready"; break;
        case 3: st_str = "busy"; break;
        default: st_str = "idle_unloaded"; break;
    }
    int64_t idle_sec = 0;
    if (st == 2) {
        const int64_t last = last_used_ms_.load(std::memory_order_acquire);
        if (last > 0) idle_sec = std::max<int64_t>(0, (now_mono_ms() - last) / 1000);
    }
    size_t ram_prefix_kb = 0;
    for (const auto & kv : prefix_cache_ram_) {
        ram_prefix_kb += kv.second.state.size() / 1024;
    }
    return nlohmann::json{
        {"state", st_str},
        {"model_id", model_id_},
        {"profile", cfg_.profile},
        {"idle_sec", idle_sec},
        {"prefix_domains_in_ram", static_cast<int>(prefix_cache_ram_.size())},
        {"prefix_state_kb", ram_prefix_kb},
        {"rss_kb", mem.rss_kb},
        {"hwm_kb", mem.hwm_kb},
        {"mem_avail_kb", mem.mem_avail_kb}
    };
}

InferResult LlamaEngine::run_infer(const InferRequest & req) {
    InferResult out;
    std::lock_guard<std::mutex> lk(engine_mu_);

    const std::string eff_domain = normalize_domain(req.mode, req.domain);
    const int32_t eff_threads = req.threads > 0 ? std::clamp(req.threads, 1, 8) : cfg_.default_threads;
    const std::string eff_mask = req.cpu_mask.empty() ? cfg_.default_cpu_mask : req.cpu_mask;
    const int32_t eff_timeout = std::clamp(req.timeout_ms, 2000, 45000);
    out.metrics.threads = eff_threads;
    out.metrics.domain = eff_domain;

    {
        std::lock_guard<std::mutex> rlk(active_req_mu_);
        active_req_id_ = req.req_id;
        abort_state_.cancel.store(false, std::memory_order_release);
        abort_state_.deadline_ms.store(now_mono_ms() + eff_timeout, std::memory_order_release);
    }

    auto clear_active_req = [&]() {
        std::lock_guard<std::mutex> rlk(active_req_mu_);
        active_req_id_.clear();
        abort_state_.deadline_ms.store(0, std::memory_order_release);
        if (model_ && ctx_) {
            last_used_ms_.store(now_mono_ms(), std::memory_order_release);
            state_.store(2, std::memory_order_release);
        }
    };

    int64_t model_load_ms = 0;
    if (!ensure_loaded_locked(eff_threads, eff_mask, out.error_code, out.error_message, model_load_ms)) {
        clear_active_req();
        return out;
    }

    state_.store(3, std::memory_order_release); // busy

    // 1. Prepara prefix cache del dominio (RAM -> Disco -> Build una-tantum)
    const PrefixEntry * prefix_entry = nullptr;
    std::string prefix_src = "none";
    int64_t prefix_build_ms = 0;
    if (!ensure_prefix_for_domain_locked(eff_domain, prefix_entry, prefix_src, prefix_build_ms, out.error_code, out.error_message)) {
        clear_active_req();
        return out;
    }
    out.metrics.load_ms = model_load_ms + prefix_build_ms;
    out.metrics.prefix_cache_source = prefix_src;

    // Aggiorna deadline escludendo eventuale load/build iniziale
    abort_state_.deadline_ms.store(now_mono_ms() + eff_timeout, std::memory_order_release);

    // 2. Ripristina prefix state del dominio oppure esegui full prefill
    const int64_t t_prefill0 = now_mono_ms();
    bool cache_hit = false;
    int32_t cur_pos = 0;
    std::vector<llama_token> input_tokens;

    if (prefix_entry && !prefix_entry->state.empty() && prefix_entry->n_tokens > 0) {
        if (prefix_src == "ram") {
            // Se era in RAM, ripristina lo stato nella seq 0 (per "disk"/"built" è già in seq 0!)
            llama_memory_clear(llama_get_memory(ctx_), true);
            const size_t restored = llama_state_seq_set_data(ctx_, prefix_entry->state.data(), prefix_entry->state.size(), 0);
            if (restored > 0) {
                cache_hit = true;
            }
        } else {
            // "disk" o "built": la seq 0 contiene già esattamente questo prefix state!
            cache_hit = true;
        }
        if (cache_hit) {
            cur_pos = prefix_entry->n_tokens;
            const std::string suffix = build_dynamic_suffix_prompt(req);
            input_tokens = tokenize_locked(suffix, /*add_special=*/false, /*parse_special=*/true);
        }
    }
    if (!cache_hit) {
        llama_memory_clear(llama_get_memory(ctx_), true);
        const std::string full_prompt = build_system_prefix_prompt(eff_domain) + build_dynamic_suffix_prompt(req);
        input_tokens = tokenize_locked(full_prompt, /*add_special=*/true, /*parse_special=*/true);
        cur_pos = 0;
    }

    const int32_t max_allowed_prompt = static_cast<int32_t>(cfg_.n_ctx) - cfg_.max_gen_tokens - 4;
    if (cur_pos + static_cast<int32_t>(input_tokens.size()) > max_allowed_prompt) {
        const int32_t avail = std::max(1, max_allowed_prompt - cur_pos);
        input_tokens.resize(static_cast<size_t>(avail));
    }

    out.metrics.prefix_cache_hit = cache_hit;
    out.metrics.prompt_tokens = static_cast<int32_t>(input_tokens.size());

    const int32_t pp_rc = decode_tokens_locked(input_tokens, cur_pos, /*want_last_logits=*/true);
    out.metrics.prefill_ms = now_mono_ms() - t_prefill0;

    if (pp_rc == 2 || abort_callback(&abort_state_)) {
        out.error_code = abort_state_.cancel.load(std::memory_order_acquire) ? "ERR_CANCELLED" : "ERR_TIMEOUT";
        out.error_message = out.error_code == "ERR_CANCELLED"
            ? "Cancelled during prefill"
            : "Prefill exceeded timeout_ms";
        clear_active_req();
        return out;
    }
    if (pp_rc != 0) {
        out.error_code = "ERR_OOM";
        out.error_message = "llama_decode prefill failed rc=" + std::to_string(pp_rc);
        clear_active_req();
        return out;
    }
    cur_pos += static_cast<int32_t>(input_tokens.size());

    // 3. Costruisci sampler chain con GBNF rigida
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(sparams);

    const char * root_rule = (req.mode == "parse_intent") ? "intent-root" : "root";
    llama_sampler * grammar_smpl = llama_sampler_init_grammar(vocab_, grammar_text_.c_str(), root_rule);
    if (!grammar_smpl) {
        llama_sampler_free(chain);
        out.error_code = "ERR_GBNF_FAIL";
        out.error_message = "Failed to initialize GBNF grammar";
        clear_active_req();
        return out;
    }
    llama_sampler_chain_add(chain, grammar_smpl);
    if (cfg_.temperature <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_temp(cfg_.temperature));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(42));
    }

    // 4. Decode vincolato da GBNF
    const int64_t t_dec0 = now_mono_ms();
    std::string generated;
    generated.reserve(160);
    int32_t gen_tokens = 0;

    llama_batch single = llama_batch_init(1, 0, 1);
    bool aborted = false;
    bool decode_err = false;

    for (int32_t step = 0; step < cfg_.max_gen_tokens; ++step) {
        if (abort_callback(&abort_state_)) {
            aborted = true;
            break;
        }
        llama_token tok = LLAMA_TOKEN_NULL;
        try {
            // llama_sampler_sample() chiama già llama_sampler_accept() internamente (llama.h:1508)
            tok = llama_sampler_sample(chain, ctx_, -1);
        } catch (const std::exception & e) {
            out.error_code = "ERR_GBNF_FAIL";
            out.error_message = std::string("sampler exception: ") + e.what();
            llama_batch_free(single);
            llama_sampler_free(chain);
            clear_active_req();
            return out;
        }

        if (llama_vocab_is_eog(vocab_, tok)) {
            break;
        }

        char buf[256];
        const int32_t n = llama_token_to_piece(vocab_, tok, buf, sizeof(buf), 0, false);
        if (n > 0) {
            generated.append(buf, static_cast<size_t>(n));
        }
        gen_tokens++;

        if (!generated.empty() && generated.back() == '}') {
            auto parsed = nlohmann::json::parse(generated, nullptr, false);
            if (!parsed.is_discarded() && parsed.is_object() && parsed.contains("action")) {
                break;
            }
        }

        if (cur_pos >= static_cast<int32_t>(cfg_.n_ctx) - 1) break;

        single.n_tokens = 1;
        single.token[0] = tok;
        single.pos[0] = cur_pos++;
        single.n_seq_id[0] = 1;
        single.seq_id[0][0] = 0;
        single.logits[0] = 1;

        const int32_t rc = llama_decode(ctx_, single);
        if (rc == 2) {
            aborted = true;
            break;
        }
        if (rc != 0) {
            decode_err = true;
            break;
        }
    }

    llama_batch_free(single);
    llama_sampler_free(chain);

    out.metrics.decode_ms = now_mono_ms() - t_dec0;
    out.metrics.gen_tokens = gen_tokens;
    const MemSnapshot mem = read_mem_snapshot();
    out.metrics.rss_kb = mem.rss_kb;
    out.metrics.hwm_kb = mem.hwm_kb;

    if (aborted) {
        out.error_code = abort_state_.cancel.load(std::memory_order_acquire) ? "ERR_CANCELLED" : "ERR_TIMEOUT";
        out.error_message = out.error_code == "ERR_CANCELLED" ? "Cancelled during decode" : "Decode exceeded timeout_ms";
        clear_active_req();
        return out;
    }
    if (decode_err) {
        out.error_code = "ERR_OOM";
        out.error_message = "llama_decode failed during generation";
        clear_active_req();
        return out;
    }

    // 5. Parse e normalizzazione canonica
    auto parsed = nlohmann::json::parse(generated, nullptr, false);
    if (parsed.is_discarded() || !parsed.is_object() || !parsed.contains("action")) {
        out.error_code = "ERR_GBNF_FAIL";
        out.error_message = "Incomplete/invalid JSON output: " + generated.substr(0, 120);
        clear_active_req();
        return out;
    }

    out.ok = true;
    out.action = parsed.value("action", "");
    out.reason_code = parsed.value("reason_code", "");
    if (parsed.contains("target_id") && parsed["target_id"].is_number_integer()) {
        out.has_target_id = true;
        out.target_id = parsed["target_id"].get<int32_t>();
    }
    if (parsed.contains("text") && parsed["text"].is_string()) {
        out.has_text = true;
        out.text = parsed["text"].get<std::string>();
    }

    clear_active_req();
    return out;
}

} // namespace worker
