#pragma once

#include <atomic>
#include <mutex>
#include <string>
#include <thread>

#include "llama_engine.h"

namespace worker {

/**
 * Server Unix Domain Socket (AF_UNIX SOCK_STREAM pathname):
 * - Permessi 0700 directory + 0600 socket (critico con SELinux Permissive)
 * - Verifica peer UID via SO_PEERCRED (rifiuta connessioni da altri UID)
 * - Protocollo NDJSON (max 8192 byte/riga)
 * - Control ops (health, cancel, unload, shutdown) non bloccanti anche durante infer attivo
 */
class UdsServer {
public:
    UdsServer(const WorkerConfig & cfg, LlamaEngine & engine);
    ~UdsServer();

    bool start_and_run();
    void request_shutdown();

private:
    static constexpr size_t kMaxLineBytes = 8192;

    bool setup_socket();
    bool verify_peer_uid(int client_fd) const;
    bool read_json_line(int fd, std::string & out_line, bool & payload_too_large);
    void write_json_line(int fd, const nlohmann::json & obj);
    void handle_client(int client_fd);
    void handle_infer_async(int client_fd, const nlohmann::json & req_json);

    WorkerConfig cfg_;
    LlamaEngine & engine_;
    int listen_fd_ = -1;
    std::atomic<bool> stop_requested_{false};

    std::mutex infer_mu_;
    std::atomic<bool> infer_running_{false};
    std::thread infer_thread_;
};

} // namespace worker
