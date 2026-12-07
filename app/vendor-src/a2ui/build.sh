#!/bin/sh
# Rebuilds the vendored A2UI renderer bundle. Run from anywhere; needs Node. The app itself has no JS build step:
# the output is committed like the other files in static/vendor.
set -eu
cd "$(dirname "$0")"
npm ci
V=$(node -p "JSON.parse(require('fs').readFileSync('node_modules/@a2ui/lit/package.json')).version")
OUT=../../src/main/resources/static/vendor/a2ui
mkdir -p "$OUT"
npx esbuild entry.js --bundle --minify --format=iife --target=es2022 --legal-comments=eof \
  --outfile="$OUT/a2ui.min.js"
sed -i.bak "s/__A2UI_VERSION__/$V/" "$OUT/a2ui.min.js" && rm -f "$OUT/a2ui.min.js.bak"
echo "built $OUT/a2ui.min.js (@a2ui/lit $V)"
