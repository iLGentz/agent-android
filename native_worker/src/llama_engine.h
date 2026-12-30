#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "llama.h"
#include "ggml-cpu.h"
#include "nlohmann/json.hpp"

namespace worker {

struct WorkerConfig {
    std::string socket_path;
    std::string model_path;
    std::string grammar_path;
    std::string cache_dir;             // Directory persistente 0700 per prefix_<domain>.bin
    std::string profile = "lfm25";     // "lfm25" | "qwen35"
    uint32_t    n_ctx = 1024;
    uint32_t    n_batch = 512;
    int32_t     default_threads = 8;   // Calibrato su Exynos 9611 ARMv8.0-A (+29% pp vs 4)
    std::string default_cpu_mask = "0xff";
    float       temperature = 0.0f;
    int32_t     max_gen_tokens = 48;
    int32_t     idle_unload_sec = 45;
    uint64_t    min_ram_avail_mb = 450;
};

struct InferRequest {
    std::string req_id;
    uint64_t    snapshot_id = 0;
    std::string mode = "step";         // "step" | "parse_intent"
    std::string domain = "";           // "parse_intent" | "nav" | "music" | "settings" | "general"
    std::string goal;
    std::string ui_tree;
    nlohmann::json history = nlohmann::json::array();
    int32_t     threads = 8;
    std::string cpu_mask = "0xff";
    int32_t     timeout_ms = 30000;
};

struct InferMetrics {
    int64_t     load_ms = 0;
    int64_t     prefill_ms = 0;
    int64_t     decode_ms = 0;
    int32_t     prompt_tokens = 0;
    int32_t     gen_tokens = 0;
    bool        prefix_cache_hit = false;
    std::string prefix_cache_source = "none"; // "ram" | "disk" | "built" | "none"
    std::string domain = "general";
    int32_t     threads = 8;
    uint64_t    rss_kb = 0;
    uint64_t    hwm_kb = 0;
};

struct InferResult {
    bool        ok = false;
    std::string error_code;
    std::string error_message;
    std::string action;
    bool        has_target_id = false;
    int32_t     target_id = 0;
    bool        has_text = false;
    std::string text;
    std::string reason_code;
    InferMetrics metrics;
};

class LlamaEngine {
public:
    explicit LlamaEngine(const WorkerConfig & cfg);
    ~LlamaEngine();

    LlamaEngine(const LlamaEngine &) = delete;
    LlamaEngine & operator=(const LlamaEngine &) = delete;

    // Esegue una inferenza single-slot (thread-safe tramite mutex interno; abortabile via request_cancel)
    InferResult run_infer(const InferRequest & req);

    // Interrompe immediatamente un'inferenza in corso (mid-prefill e mid-decode via ggml_abort_callback)
    bool request_cancel(const std::string & target_req_id);

    // Rilascia modello, contesto, threadpool e buffer prefix state in RAM (preserva file su disco)
    void unload();

    // Chiamato periodicamente dal loop poll(): scarica se inattivo >= idle_unload_sec
    void check_idle_unload();

    // Stato attuale per op="health"
    nlohmann::json health_json() const;

private:
    struct AbortState {
        std::atomic<bool> cancel{false};
        std::atomic<int64_t> deadline_ms{0};
    };

    struct PrefixEntry {
        std::vector<uint8_t> state;
        int32_t n_tokens = 0;
    };

    static bool abort_callback(void * data);
    static int64_t now_mono_ms();
    static bool parse_hex_cpumask(const std::string & hex, bool out_mask[GGML_MAX_N_THREADS], bool & is_subset);
    static std::string normalize_domain(const std::string & mode, const std::string & requested_domain);
    static uint64_t fnv1a_64(const std::string & s);

    bool ensure_loaded_locked(int32_t threads, const std::string & cpu_mask, std::string & err_code, std::string & err_msg, int64_t & out_load_ms);
    void configure_threadpool_locked(int32_t threads, const std::string & cpu_mask);

    bool ensure_prefix_for_domain_locked(
        const std::string & domain,
        const PrefixEntry *& out_entry,
        std::string & out_source,
        int64_t & out_build_ms,
        std::string & err_code,
        std::string & err_msg
    );
    bool load_prefix_from_disk_locked(const std::string & domain, uint64_t prompt_hash, PrefixEntry & out_entry) const;
    void save_prefix_to_disk_locked(const std::string & domain, uint64_t prompt_hash, const PrefixEntry & entry) const;
    std::string prefix_disk_path(const std::string & domain) const;

    void unload_locked();

    std::vector<llama_token> tokenize_locked(const std::string & text, bool add_special, bool parse_special) const;
    int32_t decode_tokens_locked(const std::vector<llama_token> & tokens, int32_t start_pos, bool want_last_logits);
    std::string build_system_prefix_prompt(const std::string & domain) const;
    std::string build_dynamic_suffix_prompt(const InferRequest & req) const;
    std::string load_grammar_text() const;

    WorkerConfig cfg_;
    std::string  grammar_text_;
    std::string  model_id_;
    uint64_t     model_size_ = 0;
    int64_t      model_mtime_ = 0;

    mutable std::mutex engine_mu_;
    llama_model *      model_ = nullptr;
    llama_context *    ctx_ = nullptr;
    const llama_vocab * vocab_ = nullptr;
    ggml_threadpool_t  threadpool_ = nullptr;
    int32_t            tp_threads_ = 0;
    std::string        tp_mask_;

    // Prefix cache multi-dominio in RAM (key = domain; ~3 MiB ciascuno su LFM2.5-1.2B)
    std::unordered_map<std::string, PrefixEntry> prefix_cache_ram_;

    std::atomic<int>     state_{0}; // 0=idle_unloaded, 1=loading, 2=ready, 3=busy
    std::atomic<int64_t> last_used_ms_{0};

    mutable std::mutex active_req_mu_;
    std::string        active_req_id_;
    AbortState         abort_state_;
};

} // namespace worker
