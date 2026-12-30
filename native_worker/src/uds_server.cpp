#include "uds_server.h"
#include "sys_metrics.h"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

namespace worker {

namespace {

bool ensure_parent_dir_0700(const std::string & sock_path) {
    const size_t slash = sock_path.find_last_of('/');
    if (slash == std::string::npos || slash == 0) return true;
    const std::string dir = sock_path.substr(0, slash);
    if (::mkdir(dir.c_str(), 0700) != 0 && errno != EEXIST) {
        return false;
    }
    ::chmod(dir.c_str(), 0700);
    return true;
}

} // namespace

UdsServer::UdsServer(const WorkerConfig & cfg, LlamaEngine & engine)
    : cfg_(cfg), engine_(engine) {}

UdsServer::~UdsServer() {
    request_shutdown();
    if (infer_thread_.joinable()) {
        infer_thread_.join();
    }
    if (listen_fd_ >= 0) {
        ::close(listen_fd_);
        listen_fd_ = -1;
    }
    if (!cfg_.socket_path.empty()) {
        ::unlink(cfg_.socket_path.c_str());
    }
}

void UdsServer::request_shutdown() {
    stop_requested_.store(true, std::memory_order_release);
    engine_.request_cancel("");
}

bool UdsServer::setup_socket() {
    if (cfg_.socket_path.empty() || cfg_.socket_path.size() >= sizeof(sockaddr_un::sun_path)) {
        std::fprintf(stderr, "[worker] invalid socket path: %s\n", cfg_.socket_path.c_str());
        return false;
    }
    if (!ensure_parent_dir_0700(cfg_.socket_path)) {
        std::fprintf(stderr, "[worker] failed to create parent dir for %s: %s\n",
                     cfg_.socket_path.c_str(), std::strerror(errno));
        return false;
    }

    ::unlink(cfg_.socket_path.c_str());

    listen_fd_ = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listen_fd_ < 0) {
        std::fprintf(stderr, "[worker] socket() failed: %s\n", std::strerror(errno));
        return false;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path, cfg_.socket_path.c_str(), sizeof(addr.sun_path) - 1);

    // Restrictive umask before bind() avoids TOCTOU permission window
    const mode_t prev_umask = ::umask(0177);
    const int bind_rc = ::bind(listen_fd_, reinterpret_cast<sockaddr *>(&addr), sizeof(addr));
    ::umask(prev_umask);

    if (bind_rc != 0) {
        std::fprintf(stderr, "[worker] bind(%s) failed: %s\n", cfg_.socket_path.c_str(), std::strerror(errno));
        ::close(listen_fd_);
        listen_fd_ = -1;
        return false;
    }

    if (::chmod(cfg_.socket_path.c_str(), 0600) != 0) {
        std::fprintf(stderr, "[worker] chmod(0600) failed: %s\n", std::strerror(errno));
        ::close(listen_fd_);
        listen_fd_ = -1;
        ::unlink(cfg_.socket_path.c_str());
        return false;
    }

    if (::listen(listen_fd_, 8) != 0) {
        std::fprintf(stderr, "[worker] listen() failed: %s\n", std::strerror(errno));
        ::close(listen_fd_);
        listen_fd_ = -1;
        ::unlink(cfg_.socket_path.c_str());
        return false;
    }

    std::fprintf(stderr, "[worker] UDS listening on %s (mode 0600, uid=%u)\n",
                 cfg_.socket_path.c_str(), static_cast<unsigned>(::getuid()));
    return true;
}

bool UdsServer::verify_peer_uid(int client_fd) const {
    ucred cred{};
    socklen_t len = sizeof(cred);
    if (::getsockopt(client_fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0) {
        std::fprintf(stderr, "[worker] SO_PEERCRED failed: %s\n", std::strerror(errno));
        return false;
    }
    const uid_t my_uid = ::getuid();
    if (cred.uid != my_uid) {
        std::fprintf(stderr, "[worker] SECURITY REJECT: peer uid=%u != self uid=%u (pid=%d)\n",
                     static_cast<unsigned>(cred.uid), static_cast<unsigned>(my_uid), static_cast<int>(cred.pid));
        return false;
    }
    return true;
}

bool UdsServer::read_json_line(int fd, std::string & out_line, bool & payload_too_large) {
    out_line.clear();
    payload_too_large = false;
    char ch = 0;

    // Breve timeout di lettura sulla richiesta iniziale per evitare connessioni appese
    timeval tv{};
    tv.tv_sec = 5;
    tv.tv_usec = 0;
    ::setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    while (true) {
        const ssize_t n = ::recv(fd, &ch, 1, 0);
        if (n <= 0) {
            return !out_line.empty();
        }
        if (ch == '\n') {
            return true;
        }
        if (ch != '\r') {
            out_line.push_back(ch);
            if (out_line.size() > kMaxLineBytes) {
                payload_too_large = true;
                return false;
            }
        }
    }
}

void UdsServer::write_json_line(int fd, const nlohmann::json & obj) {
    std::string payload = obj.dump();
    payload.push_back('\n');
    const char * ptr = payload.data();
    size_t left = payload.size();
    while (left > 0) {
        const ssize_t n = ::send(fd, ptr, left, MSG_NOSIGNAL);
        if (n <= 0) break;
        ptr += n;
        left -= static_cast<size_t>(n);
    }
}

void UdsServer::handle_infer_async(int client_fd, const nlohmann::json & req_json) {
    InferRequest req;
    req.req_id = req_json.value("req_id", "");
    req.snapshot_id = req_json.value("snapshot_id", static_cast<uint64_t>(0));
    req.mode = req_json.value("mode", "step");
    req.domain = req_json.value("domain", "");
    req.goal = req_json.value("goal", "");
    req.ui_tree = req_json.value("ui_tree", "");
    if (req_json.contains("history") && req_json["history"].is_array()) {
        req.history = req_json["history"];
    }
    req.threads = req_json.value("threads", cfg_.default_threads);
    req.cpu_mask = req_json.value("cpu_mask", cfg_.default_cpu_mask);
    req.timeout_ms = req_json.value("timeout_ms", 30000);

    const InferResult res = engine_.run_infer(req);

    nlohmann::json resp;
    resp["v"] = 1;
    resp["req_id"] = req.req_id;
    resp["snapshot_id"] = req.snapshot_id;
    if (res.ok) {
        resp["status"] = "ok";
        resp["action"] = res.action;
        resp["target_id"] = res.has_target_id ? nlohmann::json(res.target_id) : nlohmann::json(nullptr);
        resp["text"] = res.has_text ? nlohmann::json(res.text) : nlohmann::json(nullptr);
        resp["reason_code"] = res.reason_code;
        resp["metrics"] = {
            {"load_ms", res.metrics.load_ms},
            {"prefill_ms", res.metrics.prefill_ms},
            {"decode_ms", res.metrics.decode_ms},
            {"prompt_tokens", res.metrics.prompt_tokens},
            {"gen_tokens", res.metrics.gen_tokens},
            {"prefix_cache_hit", res.metrics.prefix_cache_hit},
            {"prefix_cache_source", res.metrics.prefix_cache_source},
            {"domain", res.metrics.domain},
            {"threads", res.metrics.threads},
            {"rss_kb", res.metrics.rss_kb},
            {"hwm_kb", res.metrics.hwm_kb}
        };
    } else {
        resp["status"] = "error";
        resp["error_code"] = res.error_code.empty() ? "ERR_INTERNAL" : res.error_code;
        resp["message"] = res.error_message;
    }

    write_json_line(client_fd, resp);
    ::close(client_fd);
    infer_running_.store(false, std::memory_order_release);
}

void UdsServer::handle_client(int client_fd) {
    if (!verify_peer_uid(client_fd)) {
        ::close(client_fd);
        return;
    }

    std::string line;
    bool too_large = false;
    if (!read_json_line(client_fd, line, too_large)) {
        if (too_large) {
            write_json_line(client_fd, {
                {"v", 1}, {"status", "error"},
                {"error_code", "ERR_PAYLOAD_TOO_LARGE"},
                {"message", "Request exceeds 8192 byte line limit"}
            });
        }
        ::close(client_fd);
        return;
    }

    auto j = nlohmann::json::parse(line, nullptr, false);
    if (j.is_discarded() || !j.is_object() || !j.contains("op") || !j["op"].is_string()) {
        write_json_line(client_fd, {
            {"v", 1}, {"status", "error"},
            {"error_code", "ERR_BAD_REQUEST"},
            {"message", "Invalid JSON or missing op"}
        });
        ::close(client_fd);
        return;
    }

    const std::string op = j["op"].get<std::string>();
    const std::string req_id = j.value("req_id", "");

    if (op == "health") {
        nlohmann::json resp = engine_.health_json();
        resp["v"] = 1;
        resp["req_id"] = req_id;
        resp["status"] = "ok";
        write_json_line(client_fd, resp);
        ::close(client_fd);
        return;
    }

    if (op == "cancel") {
        const std::string target = j.value("target_req_id", "");
        const bool cancelled = engine_.request_cancel(target);
        write_json_line(client_fd, {
            {"v", 1}, {"req_id", req_id}, {"status", "ok"}, {"cancelled", cancelled}
        });
        ::close(client_fd);
        return;
    }

    if (op == "unload") {
        engine_.request_cancel("");
        {
            std::lock_guard<std::mutex> lk(infer_mu_);
            if (infer_thread_.joinable()) infer_thread_.join();
        }
        engine_.unload();
        const MemSnapshot mem = read_mem_snapshot();
        write_json_line(client_fd, {
            {"v", 1}, {"req_id", req_id}, {"status", "ok"},
            {"state", "idle_unloaded"}, {"rss_kb", mem.rss_kb}
        });
        ::close(client_fd);
        return;
    }

    if (op == "shutdown") {
        write_json_line(client_fd, {{"v", 1}, {"req_id", req_id}, {"status", "ok"}});
        ::close(client_fd);
        request_shutdown();
        return;
    }

    if (op == "infer") {
        if (!j.contains("goal") || !j["goal"].is_string() || j["goal"].get<std::string>().empty()) {
            write_json_line(client_fd, {
                {"v", 1}, {"req_id", req_id}, {"status", "error"},
                {"error_code", "ERR_BAD_REQUEST"}, {"message", "Missing non-empty goal"}
            });
            ::close(client_fd);
            return;
        }
        bool expected = false;
        if (!infer_running_.compare_exchange_strong(expected, true, std::memory_order_acq_rel)) {
            write_json_line(client_fd, {
                {"v", 1}, {"req_id", req_id},
                {"snapshot_id", j.value("snapshot_id", static_cast<uint64_t>(0))},
                {"status", "error"},
                {"error_code", "ERR_BUSY"},
                {"message", "Another infer request is already in flight"}
            });
            ::close(client_fd);
            return;
        }
        std::lock_guard<std::mutex> lk(infer_mu_);
        if (infer_thread_.joinable()) {
            infer_thread_.join();
        }
        // Il thread infer possiede client_fd e lo chiude dopo la risposta
        infer_thread_ = std::thread(&UdsServer::handle_infer_async, this, client_fd, std::move(j));
        return;
    }

    write_json_line(client_fd, {
        {"v", 1}, {"req_id", req_id}, {"status", "error"},
        {"error_code", "ERR_BAD_REQUEST"}, {"message", "Unknown op: " + op}
    });
    ::close(client_fd);
}

bool UdsServer::start_and_run() {
    if (!setup_socket()) return false;

    pollfd pfd{};
    pfd.fd = listen_fd_;
    pfd.events = POLLIN;

    while (!stop_requested_.load(std::memory_order_acquire)) {
        const int prc = ::poll(&pfd, 1, 500); // tick 500 ms per auto-unload idle
        if (prc < 0) {
            if (errno == EINTR) continue;
            std::fprintf(stderr, "[worker] poll() error: %s\n", std::strerror(errno));
            break;
        }
        if (prc > 0 && (pfd.revents & POLLIN)) {
            const int cfd = ::accept4(listen_fd_, nullptr, nullptr, SOCK_CLOEXEC);
            if (cfd >= 0) {
                handle_client(cfd);
            }
        }
        if (!infer_running_.load(std::memory_order_acquire)) {
            engine_.check_idle_unload();
        }
    }

    engine_.request_cancel("");
    {
        std::lock_guard<std::mutex> lk(infer_mu_);
        if (infer_thread_.joinable()) infer_thread_.join();
    }
    engine_.unload();
    return true;
}

} // namespace worker
