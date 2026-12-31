#!/usr/bin/env bash
# Puts the release files in target/release. Run after "mvn package".
# Usage: scripts/build_release.sh 0.1.0
set -euo pipefail
cd "$(dirname "$0")/.."
version="${1:?usage: build_release.sh <version>}"
jar="target/shadowfork-mcp-$version.jar"
out=target/release
test -f "$jar" || { echo "$jar not found; does the tag match the version in pom.xml?" >&2; exit 1; }
for file in packaging/manifest.json server.json; do
  test "$(jq -r .version "$file")" = "$version" || { echo "$file is not at version $version" >&2; exit 1; }
done

rm -rf "$out" target/mcpb
mkdir -p "$out" target/mcpb/server
cp packaging/manifest.json LICENSE target/mcpb/
cp "$jar" target/mcpb/server/shadowfork-mcp.jar
cp "$jar" "$out/"
npx --yes @anthropic-ai/mcpb@2.1.2 pack target/mcpb "$out/shadowfork-mcp-$version.mcpb"

sha=$(sha256sum "$out/shadowfork-mcp-$version.mcpb" | cut -d' ' -f1)
jq --arg sha "$sha" '.packages[0].fileSha256 = $sha' server.json > "$out/server.json"
(cd "$out" && sha256sum ./*.jar ./*.mcpb > SHA256SUMS)
