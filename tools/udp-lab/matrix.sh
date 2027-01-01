#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ -x /opt/homebrew/opt/openjdk@17/bin/java ]]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17
fi
export PATH="${JAVA_HOME:?Set JAVA_HOME to JDK 17}/bin:$PATH"
./gradlew -q :scrcpy:bundleLibRuntimeToJarDebug >&2
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jar=$(find scrcpy/build/intermediates -path '*/bundleLibRuntimeToJarDebug/classes.jar' -print -quit)
stdlib=$(find "$cache/org.jetbrains.kotlin/kotlin-stdlib" -name 'kotlin-stdlib-[0-9]*.jar' | sort -V | tail -1)
coroutines=$(find "$cache/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" -name 'kotlinx-coroutines-core-jvm-*.jar' | sort -V | tail -1)
export LAB_CP="$PWD/$jar:$stdlib:$coroutines"
cd tools/udp-lab
node matrix.js "$@"
