#!/bin/bash
# JVM harness：用 stub Android 类编译并运行真实的 Markdown.kt。
# 用法：bash tests/jvm/run.sh
set -e
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JAVA_HOME="${JAVA_HOME:-$HOME/workspace/android-build/jdk17}"
export PATH="$JAVA_HOME/bin:$PATH"
KOTLINC="$HOME/workspace/android-build/kotlin-compiler/kotlinc/bin/kotlinc"
OUT=/tmp/deepchatai-jvm-test
rm -rf "$OUT" && mkdir -p "$OUT/classes"
find "$ROOT/tests/jvm/stubs" -name "*.java" > /tmp/deepchatai-stub-sources.txt
"$JAVA_HOME/bin/javac" -encoding UTF-8 -d "$OUT/classes" @/tmp/deepchatai-stub-sources.txt
"$KOTLINC" -cp "$OUT/classes" -d "$OUT/classes" \
  "$ROOT/app/src/main/java/com/kristian/deepchatai/Markdown.kt" \
  "$ROOT/tests/jvm/TestMarkdown.kt"
"$JAVA_HOME/bin/java" -cp "$OUT/classes:$HOME/workspace/android-build/kotlin-compiler/kotlinc/lib/kotlin-stdlib.jar" TestMarkdownKt
