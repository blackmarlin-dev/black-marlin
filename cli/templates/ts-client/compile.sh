#!/usr/bin/env bash
# Rebuilds runtime.js, cache.js and react.js, with their .d.ts files, from the .ts files here, for
# `marlin ts-client --package`, which ships JavaScript and declarations without needing TypeScript
# itself. Run it after changing a .ts file here, with the TypeScript compiler as the argument; its
# node_modules also needs @types/react:
#   cli/templates/ts-client/compile.sh path/to/node_modules/.bin/tsc
# The end-to-end script runs it into a temporary folder and fails if the files here differ.
set -euo pipefail
tsc="$1"
here="$(cd "$(dirname "$0")" && pwd)"
out="${2:-$here}"
work="$(mktemp -d)"
cp "$here/runtime.ts" "$here/cache.ts" "$here/react.ts" "$work/"
# react.ts imports React's types from the compiler's node_modules.
ln -s "$(cd "$(dirname "$tsc")/.." && pwd)" "$work/node_modules"
"$tsc" --strict --target es2022 --lib es2022,dom --module es2022 --moduleResolution bundler --declaration \
  --outDir "$work/out" "$work/runtime.ts" "$work/cache.ts" "$work/react.ts"
for f in runtime cache react; do
  cp "$work/out/$f.js" "$work/out/$f.d.ts" "$out/"
done
rm -r "$work"
