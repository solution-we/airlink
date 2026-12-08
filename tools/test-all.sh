#!/usr/bin/env bash
# Runs every automated test that works without phones or Windows:
#   1 Kotlin protocol/relay/adaptive tests   2 C# core tests (incl. Kotlin cross-vectors)
#   3 QR encoder verified by ZBar + OpenCV   4 Kotlin relay <-> C# receiver end-to-end with packet loss
#   5 FfmpegDecoder against real H.264/HEVC streams
# Needs: kotlinc, dotnet 8, ffmpeg, zbarimg, python3 + opencv-python-headless.   Env: KOTLINC, DOTNET_RESTORE_SOURCES (offline only)
set -uo pipefail; HERE="$(cd "$(dirname "$0")/.." && pwd)"; RESTORE=${DOTNET_RESTORE_SOURCES:+-p:RestoreSources=$DOTNET_RESTORE_SOURCES}; fail=0
step() { echo; echo "######## $1"; shift; "$@" || { echo ">>> FAILED"; fail=1; }; }
export KOTLINC=${KOTLINC:-kotlinc}
step "Kotlin protocol + relay + adaptive tests" "$HERE/tools/run-protocol-tests.sh"
dotnet build "$HERE/windows/AirLink.Core.Tests" -p:UseAppHost=false $RESTORE -v q 2>&1 | grep -E "error|rror\(s\)"
step "C# core tests" dotnet "$HERE/windows/AirLink.Core.Tests/bin/Debug/net8.0/AirLink.Core.Tests.dll"
rm -rf /tmp/airlink-qr; dotnet "$HERE/windows/AirLink.Core.Tests/bin/Debug/net8.0/AirLink.Core.Tests.dll" --emit-qr /tmp/airlink-qr >/dev/null
step "QR codes decoded by independent decoders" python3 "$HERE/tools/verify_qr.py" /tmp/airlink-qr
step "End-to-end (Kotlin relay + sender simulator <-> C# receiver, with injected loss)" "$HERE/tools/e2e.sh"
dotnet build "$HERE/windows/AirLink.DecoderCheck" -p:UseAppHost=false $RESTORE -v q 2>&1 | grep -E "error|rror\(s\)"
step "FfmpegDecoder on real streams" dotnet "$HERE/windows/AirLink.DecoderCheck/bin/Debug/net8.0/AirLink.DecoderCheck.dll"
echo; [ $fail -eq 0 ] && echo "ALL AUTOMATED TESTS PASSED" || echo "SOME TESTS FAILED"; exit $fail
