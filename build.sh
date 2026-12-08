#!/usr/bin/env bash
# Builds EPDeathLoot.jar with plain javac (no Gradle/Maven needed).
# Usage: ./build.sh /path/to/paper-api-26.3.jar[:other/library.jar...]
# Needs JDK 25. On a normal dev machine you can instead use Gradle/Maven with
# io.papermc.paper:paper-api:26.3.build.253-stable as a compileOnly dependency.
set -euo pipefail
CP="${1:?pass the Paper API classpath}"
rm -rf build && mkdir -p build/classes
javac --release 25 -cp "$CP" -d build/classes $(find src/main/java -name '*.java')
cp src/main/resources/* build/classes/
(cd build/classes && jar --create --file ../EPDeathLoot.jar .)
echo "Built build/EPDeathLoot.jar"
