#!/usr/bin/env bash
# Compiles and runs the Kotlin protocol + relay tests with a plain kotlinc (no Gradle needed).
set -euo pipefail
KOTLINC=${KOTLINC:-kotlinc}; HERE="$(cd "$(dirname "$0")/.." && pwd)"; OUT=$(mktemp -d)
$KOTLINC "$HERE/android/protocol/src/main/kotlin" "$HERE/android/protocol/src/test/kotlin" -d "$OUT/t.jar" 2>&1 | grep -v '^warning' || true
STDLIB=$(dirname "$(readlink -f "$(which $KOTLINC)")")/../lib/kotlin-stdlib.jar
java -cp "$OUT/t.jar:$STDLIB" ProtocolTestsKt
