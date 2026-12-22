#!/usr/bin/env bash
# Fuzzes the parsers Marlin runs on request input (ADR 0044) with Jazzer, one target at a time.
#
#   scripts/fuzz.sh            # 30 seconds per target, as CI does on every build
#   scripts/fuzz.sh 10m        # longer, as the nightly run does
#   scripts/fuzz.sh 2m paths   # one target
#
# A crash, hang or unbounded allocation fails the target, and Jazzer saves the input under
# tests/fuzz/src/test/resources. Commit it with the fix: `./gradlew build` replays it from then on.
set -u
cd "$(dirname "$0")/.."

duration="${1:-30s}"
only="${2:-}"
targets=(
  http.HttpParsersFuzzTest.paths
  http.HttpParsersFuzzTest.ranges
  http.HttpParsersFuzzTest.multipart
  http.HttpParsersFuzzTest.queries
  http.HttpParsersFuzzTest.cookies
  http.HttpParsersFuzzTest.mediaTypes
  http.HttpParsersFuzzTest.forwardedFor
  json.JsonFuzzTest.requestBodies
)

failed=()
for target in "${targets[@]}"; do
  if [[ -n "$only" && "$target" != *"$only"* ]]; then
    continue
  fi
  echo "==> Fuzzing $target for $duration"
  if ! JAZZER_FUZZ=1 JAZZER_MAX_DURATION="$duration" ./gradlew -q :tests:fuzz:test \
      --tests "dev.blackmarlin.core.$target" --rerun; then
    failed+=("$target")
  fi
done

if (( ${#failed[@]} )); then
  echo "==> FAILED: ${failed[*]}"
  echo "    The inputs are saved under tests/fuzz/src/test/resources. Fix the parser, commit the input with the"
  echo "    fix, and ./gradlew build replays it."
  exit 1
fi
echo "==> OK: no findings"
