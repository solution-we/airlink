
#!/usr/bin/env bash

# AirLink automated test runner
# Requires: Kotlin, .NET 8, FFmpeg, ZBar and Python OpenCV.

set -uo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"
RESTORE=()

if [[ -n "${DOTNET_RESTORE_SOURCES:-}" ]]; then
    RESTORE+=("-p:RestoreSources=$DOTNET_RESTORE_SOURCES")
fi

fail=0

step() {
    echo
    echo "######## $1"
    shift

    if "$@"; then
        echo ">>> PASSED"
    else
        echo ">>> FAILED"
        fail=1
    fi
}

export KOTLINC="${KOTLINC:-kotlinc}"

step "Kotlin protocol + relay + adaptive tests" \
    bash "$HERE/tools/run-protocol-tests.sh"

echo
echo "######## C# core build"

if dotnet build "$HERE/windows/AirLink.Core.Tests" \
    -p:UseAppHost=false "${RESTORE[@]}" -v q; then
    echo ">>> PASSED"
else
    echo ">>> FAILED"
    fail=1
fi

step "C# core tests" \
    dotnet "$HERE/windows/AirLink.Core.Tests/bin/Debug/net8.0/AirLink.Core.Tests.dll"

rm -rf /tmp/airlink-qr

step "Generate QR test files" \
    dotnet "$HERE/windows/AirLink.Core.Tests/bin/Debug/net8.0/AirLink.Core.Tests.dll" \
    --emit-qr /tmp/airlink-qr

step "QR codes decoded by independent decoders" \
    python3 "$HERE/tools/verify_qr.py" /tmp/airlink-qr

step "End-to-end Kotlin relay + C# receiver tests" \
    bash "$HERE/tools/e2e.sh"

echo
echo "######## FfmpegDecoder build"

if dotnet build "$HERE/windows/AirLink.DecoderCheck" \
    -p:UseAppHost=false "${RESTORE[@]}" -v q; then
    echo ">>> PASSED"
else
    echo ">>> FAILED"
    fail=1
fi

step "FfmpegDecoder on real streams" \
    dotnet "$HERE/windows/AirLink.DecoderCheck/bin/Debug/net8.0/AirLink.DecoderCheck.dll"

echo

if [[ "$fail" -eq 0 ]]; then
    echo "ALL AUTOMATED TESTS PASSED"
else
    echo "SOME TESTS FAILED"
fi

exit "$fail"
