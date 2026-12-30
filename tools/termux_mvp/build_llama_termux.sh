#!/data/data/com.termux/files/usr/bin/bash
# Compila llama.cpp direttamente in Termux per Samsung Galaxy A51 (Exynos 9611)
# Architettura target: ARMv8.0-A + NEON (NO dotprod, NO i8mm, NO fp16, NO KleidiAI)
# Non richiede root. Modifica solo $WORK_DIR (default: $HOME/llama_a51).
#
# Reference baseline llama.cpp:
#   Repository: https://github.com/ggml-org/llama.cpp
#   Commit verificato su SM-A515F (LineageOS 23.2 / Android 16 API 36): d2f83055d
#   Requisiti minimi:
#     - PR #14620 (supporto architettura lfm2 / LFM2.5)
#     - PR #17824 (tool llama-completion)
#     - PR #19468 / commit fc0fe40+ (supporto architettura qwen35 / Qwen3.5)
#     - PR #26838 / commit d2f83055d (fix CPU affinity mask su Android)

set -euo pipefail

WORK_DIR="${WORK_DIR:-$HOME/llama_a51}"
SRC_DIR="$WORK_DIR/llama.cpp"
BUILD_DIR="$WORK_DIR/build-armv8.0"
# Imposta LLAMA_REF a uno specifico tag/commit per build 100% riproducibile (es. LLAMA_REF=<commit_sha>)
LLAMA_REF="${LLAMA_REF:-master}"
JOBS="${JOBS:-4}"

echo "=== [1/5] Verifica CPU target (Exynos 9611 / ARMv8.0-A) ==="
uname -m
if [ "$(uname -m)" != "aarch64" ]; then
  echo "ERRORE: architettura $(uname -m) non supportata (atteso aarch64)." >&2
  exit 1
fi

CPU_FEATURES="$(grep -m1 '^Features' /proc/cpuinfo || true)"
echo "CPU $CPU_FEATURES"
if echo "$CPU_FEATURES" | grep -Eq '\b(asimddp|i8mm)\b'; then
  echo "NOTA: la CPU corrente riporta dotprod/i8mm, ma la build resta vincolata ad ARMv8.0-A (compatibilita Exynos 9611)."
else
  echo "OK: confermata assenza di dotprod/i8mm (ARMv8.0-A puro)."
fi

echo "=== [2/5] Verifica/installazione pacchetti Termux (no root) ==="
MISSING_PKGS=()
for cmd_pkg in "clang:clang" "cmake:cmake" "ninja:ninja" "git:git" "python3:python"; do
  cmd="${cmd_pkg%%:*}"
  pkg_name="${cmd_pkg##*:}"
  if ! command -v "$cmd" >/dev/null 2>&1; then
    MISSING_PKGS+=("$pkg_name")
  fi
done

if [ "${#MISSING_PKGS[@]}" -gt 0 ]; then
  echo "Installazione pacchetti mancanti: ${MISSING_PKGS[*]}"
  pkg update -y
  pkg install -y "${MISSING_PKGS[@]}"
fi

echo "=== [3/5] Clone/update llama.cpp (ref: $LLAMA_REF) ==="
mkdir -p "$WORK_DIR"
if [ ! -d "$SRC_DIR/.git" ]; then
  git clone --depth 1 --branch "$LLAMA_REF" https://github.com/ggml-org/llama.cpp.git "$SRC_DIR" 2>/dev/null \
    || { git clone https://github.com/ggml-org/llama.cpp.git "$SRC_DIR" && git -C "$SRC_DIR" checkout "$LLAMA_REF"; }
else
  git -C "$SRC_DIR" fetch --tags origin
  git -C "$SRC_DIR" checkout "$LLAMA_REF"
fi

RESOLVED_COMMIT="$(git -C "$SRC_DIR" rev-parse --short HEAD)"
echo "llama.cpp commit attivo: $RESOLVED_COMMIT"

echo "=== [4/5] Configurazione CMake ARMv8.0-A sicura (zero SIGILL) ==="
rm -rf "$BUILD_DIR"
cmake -S "$SRC_DIR" -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=OFF \
  -DGGML_NATIVE=OFF \
  -DGGML_CPU_ARM_ARCH=armv8-a \
  -DGGML_CPU_KLEIDIAI=OFF \
  -DGGML_OPENMP=OFF \
  -DGGML_LLAMAFILE=OFF \
  -DGGML_VULKAN=OFF \
  -DLLAMA_BUILD_TESTS=OFF \
  -DLLAMA_BUILD_EXAMPLES=OFF \
  -DLLAMA_BUILD_SERVER=OFF \
  -DLLAMA_BUILD_TOOLS=ON \
  -DCMAKE_C_FLAGS="-O3 -march=armv8-a -mtune=cortex-a73" \
  -DCMAKE_CXX_FLAGS="-O3 -march=armv8-a -mtune=cortex-a73"

echo "=== [5/5] Compilazione target llama-completion e llama-bench (-j$JOBS) ==="
cmake --build "$BUILD_DIR" --target llama-completion llama-bench -j "$JOBS"

BIN_COMPLETION="$BUILD_DIR/bin/llama-completion"
BIN_BENCH="$BUILD_DIR/bin/llama-bench"

echo "=== Smoke test anti-SIGILL ==="
"$BIN_COMPLETION" --version
"$BIN_BENCH" --help >/dev/null

echo ""
echo "BUILD COMPLETATA (commit $RESOLVED_COMMIT)"
echo "  llama-completion: $BIN_COMPLETION"
echo "  llama-bench:      $BIN_BENCH"
