#!/usr/bin/env bash
# Android repo tests: shared-copy check, protocol + Python reference, Android unit/interop tests (JVM).
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"

echo "== shared protocol/ and tools/"
scripts/check-shared.sh

echo "== protocol + Python reference"
tools/run_tests.sh

echo "== Android unit tests (fixtures, vectors, Kotlin <-> Python interop)"
./gradlew -q --console=plain :app:testDebugUnitTest
echo "ANDROID TESTS PASSED"
