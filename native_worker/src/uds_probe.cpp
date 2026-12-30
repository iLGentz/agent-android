#include <cerrno>
#include <cstdio>
#include <cstring>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

// Client minimale AF_UNIX NDJSON per test standalone via ADB (nessuna dipendenza esterna).
int main(int argc, char ** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "Uso: %s <socket_path> <json_line>\n", argv[0]);
        return 2;
    }
    const char * sock_path = argv[1];
    std::string payload = argv[2];
    payload.push_back('\n');

    const int fd = ::socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        std::fprintf(stderr, "socket error: %s\n", std::strerror(errno));
        return 1;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    if (::connect(fd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) != 0) {
        std::fprintf(stderr, "connect(%s) error: %s\n", sock_path, std::strerror(errno));
        ::close(fd);
        return 1;
    }

    const char * p = payload.data();
    size_t left = payload.size();
    while (left > 0) {
        const ssize_t n = ::send(fd, p, left, 0);
        if (n <= 0) {
            std::fprintf(stderr, "send error: %s\n", std::strerror(errno));
            ::close(fd);
            return 1;
        }
        p += n;
        left -= static_cast<size_t>(n);
    }

    std::string resp;
    char buf[1024];
    while (true) {
        const ssize_t n = ::recv(fd, buf, sizeof(buf), 0);
        if (n <= 0) break;
        resp.append(buf, static_cast<size_t>(n));
        if (resp.find('\n') != std::string::npos) break;
    }
    ::close(fd);

    if (resp.empty()) {
        std::fprintf(stderr, "empty response\n");
        return 1;
    }
    std::fwrite(resp.data(), 1, resp.size(), stdout);
    if (resp.back() != '\n') std::fputc('\n', stdout);
    return 0;
}
