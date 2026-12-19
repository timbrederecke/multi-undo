#!/usr/bin/env bash
# Builds the plugin and the release zip:
#   dist/Multi_Undo-<version>.zip
#     Multi_Undo-<version>/plugins/Multi_Undo-<version>.jar
#     Multi_Undo-<version>/macros/AutoRun/Multi_Undo.ijm
#     Multi_Undo-<version>/USER_GUIDE.md, README.md, LICENSE
# Usage: scripts/package.sh            (uses mvn from PATH, or $MVN)
#        SKIP_BUILD=1 scripts/package.sh   (package an existing target/ build)
set -euo pipefail
cd "$(dirname "$0")/.."
MVN="${MVN:-mvn}"

if [ "${SKIP_BUILD:-}" != "1" ]; then
	"$MVN" -B -q package
fi

VERSION=$("$MVN" -B -q help:evaluate -Dexpression=project.version -DforceStdout)
NAME="Multi_Undo-$VERSION"
JAR="target/$NAME.jar"
[ -f "$JAR" ] || { echo "missing $JAR" >&2; exit 1; }

STAGE="dist/$NAME"
rm -rf "$STAGE" "dist/$NAME.zip"
mkdir -p "$STAGE/plugins" "$STAGE/macros/AutoRun"
cp "$JAR" "$STAGE/plugins/"
cp src/main/fiji/macros/AutoRun/Multi_Undo.ijm "$STAGE/macros/AutoRun/"
cp docs/USER_GUIDE.md README.md LICENSE "$STAGE/"
(cd dist && zip -q -r -X "$NAME.zip" "$NAME")
echo "dist/$NAME.zip"
