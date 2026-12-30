#include "whisper.h"

#include <sched.h>
#include <algorithm>
#include <cctype>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

namespace {

void whisper_silent_log(enum ggml_log_level /*level*/, const char * /*text*/, void * /*user_data*/) {
    // Mantiene stdout 100% pulito (solo 1 riga JSON).
}

uint64_t read_self_kb(const char * key) {
    FILE * f = std::fopen("/proc/self/status", "r");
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

void apply_cpu_mask(const std::string & mask_str) {
    if (mask_str.empty()) return;
    char * end = nullptr;
    unsigned long mask = std::strtoul(mask_str.c_str(), &end, 0);
    if (mask == 0 || end == mask_str.c_str()) return;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int cpu = 0; cpu < 64; ++cpu) {
        if ((mask >> cpu) & 1UL) {
            CPU_SET(cpu, &set);
        }
    }
    sched_setaffinity(0, sizeof(set), &set);
}

std::string json_escape(const std::string & s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    return out;
}

void emit_error(const std::string & code, const std::string & msg) {
    std::printf("{\"ok\":false,\"error_code\":\"%s\",\"error\":\"%s\"}\n",
                json_escape(code).c_str(),
                json_escape(msg).c_str());
    std::fflush(stdout);
}

uint16_t read_u16(const uint8_t * p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint32_t read_u32(const uint8_t * p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

bool load_wav_pcm16_mono_16k(const std::string & path, std::vector<float> & out_pcm, std::string & err) {
    FILE * f = std::fopen(path.c_str(), "rb");
    if (!f) {
        err = "cannot open wav file";
        return false;
    }
    std::fseek(f, 0, SEEK_END);
    long fsize = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    if (fsize < 44) {
        std::fclose(f);
        err = "wav too small";
        return false;
    }
    std::vector<uint8_t> buf(static_cast<size_t>(fsize));
    size_t nread = std::fread(buf.data(), 1, buf.size(), f);
    std::fclose(f);
    if (nread != buf.size()) {
        err = "short wav read";
        return false;
    }
    if (std::memcmp(buf.data(), "RIFF", 4) != 0 || std::memcmp(buf.data() + 8, "WAVE", 4) != 0) {
        err = "not a RIFF/WAVE file";
        return false;
    }

    uint16_t audio_fmt = 0;
    uint16_t num_channels = 0;
    uint32_t sample_rate = 0;
    uint16_t bits_per_sample = 0;
    const uint8_t * data_ptr = nullptr;
    uint32_t data_size = 0;

    size_t off = 12;
    while (off + 8 <= buf.size()) {
        const char * cid = reinterpret_cast<const char *>(buf.data() + off);
        uint32_t csize = read_u32(buf.data() + off + 4);
        off += 8;
        if (off + csize > buf.size()) {
            // Tollera data chunk troncato in edge case di registrazione interrotta
            if (std::memcmp(cid, "data", 4) == 0) {
                csize = static_cast<uint32_t>(buf.size() - off);
            } else {
                break;
            }
        }
        if (std::memcmp(cid, "fmt ", 4) == 0 && csize >= 16) {
            audio_fmt = read_u16(buf.data() + off);
            num_channels = read_u16(buf.data() + off + 2);
            sample_rate = read_u32(buf.data() + off + 4);
            bits_per_sample = read_u16(buf.data() + off + 14);
        } else if (std::memcmp(cid, "data", 4) == 0) {
            data_ptr = buf.data() + off;
            data_size = csize;
            break;
        }
        off += csize + (csize & 1U);
    }

    if (audio_fmt != 1 || bits_per_sample != 16 || num_channels == 0 || data_ptr == nullptr) {
        err = "unsupported wav format (expected PCM16)";
        return false;
    }
    if (sample_rate != 16000) {
        err = "expected 16000 Hz sample rate";
        return false;
    }

    const size_t bytes_per_frame = static_cast<size_t>(num_channels) * 2U;
    const size_t n_frames = data_size / bytes_per_frame;
    out_pcm.resize(n_frames);
    for (size_t i = 0; i < n_frames; ++i) {
        int32_t sum = 0;
        for (uint16_t ch = 0; ch < num_channels; ++ch) {
            const uint8_t * s = data_ptr + i * bytes_per_frame + ch * 2U;
            int16_t val = static_cast<int16_t>(read_u16(s));
            sum += val;
        }
        out_pcm[i] = static_cast<float>(sum) / (32768.0f * static_cast<float>(num_channels));
    }
    return true;
}

std::string strip_noise_markers(std::string s) {
    const char * markers[] = {
        "[BLANK_AUDIO]", "[blank_audio]", "[SILENCE]", "[silence]",
        "[Musica]", "[musica]", "[MUSIC]", "[music]",
        "(silenzio)", "(musica)", "(music)", "(silence)",
    };
    for (const char * mk : markers) {
        size_t pos = 0;
        const size_t len = std::strlen(mk);
        while ((pos = s.find(mk, pos)) != std::string::npos) {
            s.erase(pos, len);
        }
    }
    std::string out;
    out.reserve(s.size());
    bool prev_space = true;
    for (char ch : s) {
        if (std::isspace(static_cast<unsigned char>(ch))) {
            if (!prev_space) {
                out.push_back(' ');
                prev_space = true;
            }
        } else {
            out.push_back(ch);
            prev_space = false;
        }
    }
    while (!out.empty() && out.back() == ' ') out.pop_back();
    return out;
}

} // namespace

int main(int argc, char ** argv) {
    std::string model_path;
    std::string wav_path;
    std::string lang = "it";
    std::string cpu_mask = "0xf0";
    std::string prompt;
    int threads = 4;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--model" && i + 1 < argc) {
            model_path = argv[++i];
        } else if (arg == "--wav" && i + 1 < argc) {
            wav_path = argv[++i];
        } else if (arg == "--lang" && i + 1 < argc) {
            lang = argv[++i];
        } else if (arg == "--threads" && i + 1 < argc) {
            threads = std::max(1, std::min(8, std::atoi(argv[++i])));
        } else if (arg == "--cpu-mask" && i + 1 < argc) {
            cpu_mask = argv[++i];
        } else if (arg == "--prompt" && i + 1 < argc) {
            prompt = argv[++i];
        }
    }

    if (model_path.empty() || wav_path.empty()) {
        emit_error("BAD_ARGS", "Usage: --model <path> --wav <path> [--lang it] [--threads 4] [--cpu-mask 0xf0] [--prompt text]");
        return 2;
    }

    whisper_log_set(whisper_silent_log, nullptr);
    apply_cpu_mask(cpu_mask);

    const auto t_start = std::chrono::steady_clock::now();

    std::vector<float> pcm;
    std::string wav_err;
    if (!load_wav_pcm16_mono_16k(wav_path, pcm, wav_err)) {
        emit_error("WAV_ERROR", wav_err);
        return 3;
    }
    const int64_t audio_ms = static_cast<int64_t>((pcm.size() * 1000ULL) / 16000ULL);
    if (pcm.empty()) {
        std::printf("{\"ok\":true,\"text\":\"\",\"audio_ms\":0,\"load_ms\":0,\"asr_ms\":0,\"total_ms\":0,\"rss_kb\":%llu,\"hwm_kb\":%llu}\n",
                    static_cast<unsigned long long>(read_self_kb("VmRSS:")),
                    static_cast<unsigned long long>(read_self_kb("VmHWM:")));
        return 0;
    }

    const auto t_load0 = std::chrono::steady_clock::now();
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;
    whisper_context * ctx = whisper_init_from_file_with_params(model_path.c_str(), cparams);
    const auto t_load1 = std::chrono::steady_clock::now();
    if (!ctx) {
        emit_error("MODEL_LOAD_FAILED", model_path);
        return 4;
    }

    whisper_full_params wparams = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wparams.n_threads = threads;
    wparams.language = lang.c_str();
    wparams.translate = false;
    wparams.no_context = true;
    wparams.single_segment = true;
    wparams.no_timestamps = true;
    wparams.print_special = false;
    wparams.print_progress = false;
    wparams.print_realtime = false;
    wparams.print_timestamps = false;
    wparams.suppress_blank = true;
    wparams.temperature = 0.0f;
    // Ottimizzazione critica Exynos 9611: dimensiona audio_ctx alla durata reale (20 ms/frame, min 256, max 1500)
    // invece di encodare sempre 30 s pieni di silenzio (riduce encoder FLOPs ~3-5x sui comandi brevi).
    const int needed_frames = static_cast<int>((audio_ms + 1500) / 20);
    const int rounded_ctx = ((needed_frames + 63) / 64) * 64;
    wparams.audio_ctx = std::max(256, std::min(1500, rounded_ctx));
    if (!prompt.empty()) {
        wparams.initial_prompt = prompt.c_str();
    }

    const auto t_asr0 = std::chrono::steady_clock::now();
    const int rc = whisper_full(ctx, wparams, pcm.data(), static_cast<int>(pcm.size()));
    const auto t_asr1 = std::chrono::steady_clock::now();

    if (rc != 0) {
        whisper_free(ctx);
        emit_error("ASR_FAILED", "whisper_full returned non-zero");
        return 5;
    }

    std::string combined;
    const int n_seg = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_seg; ++i) {
        const char * seg = whisper_full_get_segment_text(ctx, i);
        if (seg) combined += seg;
    }
    const uint64_t rss_kb = read_self_kb("VmRSS:");
    const uint64_t hwm_kb = read_self_kb("VmHWM:");
    whisper_free(ctx);

    const std::string cleaned = strip_noise_markers(combined);
    const auto load_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_load1 - t_load0).count();
    const auto asr_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_asr1 - t_asr0).count();
    const auto total_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_asr1 - t_start).count();

    std::printf(
        "{\"ok\":true,\"text\":\"%s\",\"audio_ms\":%lld,\"load_ms\":%lld,\"asr_ms\":%lld,\"total_ms\":%lld,\"rss_kb\":%llu,\"hwm_kb\":%llu}\n",
        json_escape(cleaned).c_str(),
        static_cast<long long>(audio_ms),
        static_cast<long long>(load_ms),
        static_cast<long long>(asr_ms),
        static_cast<long long>(total_ms),
        static_cast<unsigned long long>(rss_kb),
        static_cast<unsigned long long>(hwm_kb)
    );
    std::fflush(stdout);
    return 0;
}
