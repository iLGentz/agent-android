#include "llama_engine.h"
#include "uds_server.h"

#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace {

worker::UdsServer * g_server = nullptr;

void handle_signal(int) {
    if (g_server) g_server->request_shutdown();
}

void print_usage(const char * argv0) {
    std::fprintf(
        stderr,
        "Uso: %s --socket <path> --model <file.gguf> [opzioni]\n"
        "  --grammar <file.gbnf>   Grammatica GBNF esterna (default: embedded v1)\n"
        "  --cache-dir <dir>       Directory persistente 0700 per prefix_<domain>.bin\n"
        "  --profile <p>           lfm25 (default) | qwen35\n"
        "  --ctx <N>               Context size (default: 1024)\n"
        "  --threads <N>           Thread default (default: 8)\n"
        "  --cpu-mask <hex>        Affinity mask hex default (default: 0xff)\n"
        "  --temp <float>          Temperatura (default: 0.0)\n"
        "  --max-tokens <N>        Max token output (default: 48)\n"
        "  --idle-sec <N>          Auto-unload dopo N sec inattivita (default: 45)\n"
        "  --min-ram-mb <N>        RAM gate MemAvailable minimo MiB (default: 450)\n"
        "  --version               Stampa versione worker ed esce (smoke test anti-SIGILL)\n",
        argv0
    );
}

} // namespace

int main(int argc, char ** argv) {
    std::signal(SIGPIPE, SIG_IGN);
    std::signal(SIGINT, handle_signal);
    std::signal(SIGTERM, handle_signal);

    worker::WorkerConfig cfg;
    for (int i = 1; i < argc; ++i) {
        const char * a = argv[i];
        auto need_val = [&](const char * flag) -> const char * {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "Missing value for %s\n", flag);
                std::exit(2);
            }
            return argv[++i];
        };

        if (std::strcmp(a, "--version") == 0) {
            std::printf("agent_worker 0.2.0-phase2 (ARMv8.0-A, llama.cpp d2f83055d)\n");
            return 0;
        } else if (std::strcmp(a, "--socket") == 0) {
            cfg.socket_path = need_val(a);
        } else if (std::strcmp(a, "--model") == 0) {
            cfg.model_path = need_val(a);
        } else if (std::strcmp(a, "--grammar") == 0) {
            cfg.grammar_path = need_val(a);
        } else if (std::strcmp(a, "--cache-dir") == 0) {
            cfg.cache_dir = need_val(a);
        } else if (std::strcmp(a, "--profile") == 0) {
            cfg.profile = need_val(a);
        } else if (std::strcmp(a, "--ctx") == 0) {
            cfg.n_ctx = static_cast<uint32_t>(std::atoi(need_val(a)));
        } else if (std::strcmp(a, "--threads") == 0) {
            cfg.default_threads = std::atoi(need_val(a));
        } else if (std::strcmp(a, "--cpu-mask") == 0) {
            cfg.default_cpu_mask = need_val(a);
        } else if (std::strcmp(a, "--temp") == 0) {
            cfg.temperature = std::strtof(need_val(a), nullptr);
        } else if (std::strcmp(a, "--max-tokens") == 0) {
            cfg.max_gen_tokens = std::atoi(need_val(a));
        } else if (std::strcmp(a, "--idle-sec") == 0) {
            cfg.idle_unload_sec = std::atoi(need_val(a));
        } else if (std::strcmp(a, "--min-ram-mb") == 0) {
            cfg.min_ram_avail_mb = static_cast<uint64_t>(std::atoll(need_val(a)));
        } else if (std::strcmp(a, "-h") == 0 || std::strcmp(a, "--help") == 0) {
            print_usage(argv[0]);
            return 0;
        } else {
            std::fprintf(stderr, "Unknown argument: %s\n", a);
            print_usage(argv[0]);
            return 2;
        }
    }

    if (cfg.socket_path.empty() || cfg.model_path.empty()) {
        std::fprintf(stderr, "ERROR: --socket and --model are required\n");
        print_usage(argv[0]);
        return 2;
    }

    worker::LlamaEngine engine(cfg);
    worker::UdsServer server(cfg, engine);
    g_server = &server;
    const bool ok = server.start_and_run();
    g_server = nullptr;
    return ok ? 0 : 1;
}
