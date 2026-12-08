#!/usr/bin/env bash
# End-to-end test: Kotlin relay + simulated phone sender  <->  C# ReceiverSession, over real sockets with injected packet loss.
# Usage: tools/e2e.sh   (needs kotlinc + dotnet 8)
set -uo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"; KOTLINC=${KOTLINC:-kotlinc}; OUT=$(mktemp -d)
RESTORE=${DOTNET_RESTORE_SOURCES:+-p:RestoreSources=$DOTNET_RESTORE_SOURCES}
$KOTLINC "$HERE/android/protocol/src/main/kotlin" "$HERE/android/protocol/src/test/kotlin/E2E.kt" -d "$OUT/e2e.jar" 2>&1 | grep -v '^warning'
STDLIB=$(dirname "$(readlink -f "$(which $KOTLINC)")")/../lib/kotlin-stdlib.jar
dotnet build "$HERE/windows/AirLink.E2E" -c Release -p:UseAppHost=false $RESTORE -o "$OUT/rx" 2>&1 | grep -E "error|rror\(s\)"
fail=0
run() { # name dropPermille minPct
  local port=$((50000 + RANDOM % 2000)); local uri="$OUT/uri-$1.txt"; rm -f "$uri"
  java -cp "$OUT/e2e.jar:$STDLIB" E2EKt relay 127.0.0.1 127.0.0.2 $port $((port+1)) $((port+2)) $2 > "$OUT/relay-$1.log" 2>&1 < <(sleep 60) & local rp=$!
  sleep 1.5
  java -cp "$OUT/e2e.jar:$STDLIB" E2EKt sender "$uri" 300 60 > "$OUT/sender-$1.log" 2>&1 & local sp=$!
  echo "=== scenario: $1 (relay drops ${2}‰ of video packets)"
  dotnet "$OUT/rx/AirLink.E2E.dll" 127.0.0.2 $((port+2)) "$uri" 300 25 $3 2>"$OUT/rx-$1.err" | sed 's/^/  /'; local rc=${PIPESTATUS[0]}
  wait $sp 2>/dev/null; sed 's/^/  /' "$OUT/sender-$1.log" | grep -E "done|FAIL"
  kill $rp 2>/dev/null; wait $rp 2>/dev/null; [ $rc -ne 0 ] && fail=1
}
run clean 0 99
run loss3 30 95
run loss10 100 80
echo; [ $fail -eq 0 ] && echo "E2E: ALL SCENARIOS PASSED" || echo "E2E: FAILURES"; exit $fail
