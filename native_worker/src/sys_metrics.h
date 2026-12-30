#pragma once

#include <cstdint>
#include <cstdio>
#include <cstring>

namespace worker {

struct MemSnapshot {
    uint64_t rss_kb = 0;
    uint64_t hwm_kb = 0;
    uint64_t mem_avail_kb = 0;
    uint64_t swap_free_kb = 0;
};

inline uint64_t parse_proc_kb_field(const char * path, const char * key) {
    FILE * f = std::fopen(path, "r");
    if (!f) return 0;
    char line[256];
    const size_t klen = std::strlen(key);
    uint64_t val = 0;
    while (std::fgets(line, sizeof(line), f)) {
        if (std::strncmp(line, key, klen) == 0) {
            unsigned long long parsed = 0;
            if (std::sscanf(line + klen, "%llu", &parsed) == 1) {
                val = static_cast<uint64_t>(parsed);
            }
            break;
        }
    }
    std::fclose(f);
    return val;
}

inline MemSnapshot read_mem_snapshot() {
    MemSnapshot m;
    FILE * f = std::fopen("/proc/self/status", "r");
    if (f) {
        char line[256];
        while (std::fgets(line, sizeof(line), f)) {
            if (std::strncmp(line, "VmRSS:", 6) == 0) {
                unsigned long long v = 0;
                if (std::sscanf(line + 6, "%llu", &v) == 1) m.rss_kb = v;
            } else if (std::strncmp(line, "VmHWM:", 6) == 0) {
                unsigned long long v = 0;
                if (std::sscanf(line + 6, "%llu", &v) == 1) m.hwm_kb = v;
            }
        }
        std::fclose(f);
    }
    m.mem_avail_kb = parse_proc_kb_field("/proc/meminfo", "MemAvailable:");
    m.swap_free_kb = parse_proc_kb_field("/proc/meminfo", "SwapFree:");
    return m;
}

} // namespace worker
