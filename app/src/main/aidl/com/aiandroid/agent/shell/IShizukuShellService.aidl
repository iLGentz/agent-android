package com.aiandroid.agent.shell;

interface IShizukuShellService {
    // Transaction code riservato richiesto da Shizuku 13.x per cleanup/unbind
    void destroy() = 16777114;

    // Esegue un comando shell nell'ambiente privilegiato Shizuku (es. uid=2000 shell / root)
    String execCommand(String command, int timeoutMs) = 1;
}
