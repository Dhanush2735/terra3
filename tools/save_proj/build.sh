#!/bin/bash
# Rebuild the standalone block<->lat/lon converter for a BTE Terra world.
# Needs only a JDK (javac). The projection classes are copies of the ones that
# ship in src/main/java/net/buildtheearth/terraminusminus (vendored), with the
# jackson/lombok/netty/daporkchop imports replaced by tiny stubs in ./src/stubs.
# conformal.gz is read from build/resources/main, so run processResources first.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
javac -nowarn -d "$HERE/classes" $(find "$HERE/src" -name "*.java")
echo "built $HERE/classes"
