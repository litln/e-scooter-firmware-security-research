#!/usr/bin/env bash
# Builds dist/NinebotBLEToolkit.exe -- a standalone Windows executable for server.cjs, using
# Node's built-in "single executable application" (SEA) feature instead of a third-party
# bundler, so the only thing downloaded is an official Node.js build from nodejs.org.
#
# Why this exists instead of just using `pkg`/`@yao-pkg/pkg`: those tools fetch their own
# prebuilt Node base binaries from GitHub Releases, which is a reasonable approach in general
# but wasn't reachable in the sandbox this was first built in -- nodejs.org was reachable, so
# this script downloads the *official* Windows Node.js build directly from there and reuses
# Node's own SEA injection tool (`postject`) instead.
#
# Requirements: Node.js installed locally (to generate the SEA blob -- ideally the SAME major
# version as NODE_VERSION below, since the blob is produced by whatever `node` is on PATH).
#
# Usage: ./build-exe.sh [node-version]   (default: 22.23.5)
set -euo pipefail
cd "$(dirname "$0")"

NODE_VERSION="${1:-22.23.5}"
WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT

echo "== Downloading official Node.js v$NODE_VERSION (win-x64) from nodejs.org =="
curl -sS -L -o "$WORKDIR/node-win-x64.zip" \
  "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-win-x64.zip"
unzip -q "$WORKDIR/node-win-x64.zip" -d "$WORKDIR"

echo "== Generating the SEA blob from server.cjs =="
node --experimental-sea-config sea-config.json

echo "== Injecting the blob into a copy of the official node.exe =="
mkdir -p dist
cp "$WORKDIR/node-v${NODE_VERSION}-win-x64/node.exe" dist/NinebotBLEToolkit.exe
npx --yes postject dist/NinebotBLEToolkit.exe NODE_SEA_BLOB sea-prep.blob \
  --sentinel-fuse NODE_SEA_FUSE_fce680ab2cc467b6e072b8b5df1996b2 \
  --overwrite

echo "== Copying the web app's own files next to the exe =="
cp -r index.html css js dist/

echo
echo "Done: dist/NinebotBLEToolkit.exe (+ index.html, css/, js/ alongside it)."
echo "Note: this re-signs nothing, so Windows SmartScreen / antivirus may flag the exe as"
echo "'unrecognized publisher' the first time it's run -- that's expected for an unsigned,"
echo "locally-built binary, not a sign of tampering. 'Keep anyway' / 'More info -> Run anyway'."
