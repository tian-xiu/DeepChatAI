#!/bin/bash
# Manual Android build: kotlinc + aapt2 + d8 + zipalign + apksigner.
# Used because Java processes cannot open TCP connections in this sandbox
# (Gradle daemon IPC and dependency downloads are both blocked), while
# curl, kotlinc, aapt2 and d8 work fine locally.
set -e
APP=~/workspace/deepseek-chat-app
SDK=~/workspace/android-build/android-sdk
BT=$SDK/build-tools/34.0.0
KOTLINC=~/workspace/android-build/kotlin-compiler/kotlinc
REPO=~/workspace/android-build/aar-repo
ANDROID_JAR=$SDK/platforms/android-34/android.jar
BUILD=$APP/build-manual

export JAVA_HOME=~/workspace/android-build/jdk17
export PATH=$JAVA_HOME/bin:$PATH

echo "=== 1. prepare dirs ==="
rm -rf "$BUILD"
mkdir -p "$BUILD/compiled" "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/aars"

echo "=== 2. select newest artifact per (group, artifact) ==="
python3 - "$REPO" "$BUILD" <<'PYEOF'
import os, re, sys
repo, build = sys.argv[1], sys.argv[2]

def vkey(v):
    parts = []
    for p in re.split(r"[.\-]", v):
        parts.append((0, int(p), "") if p.isdigit() else (1, 0, p))
    return parts

best = {}  # (group, artifact) -> (version, type, path)
for root, dirs, files in os.walk(repo):
    for f in files:
        if not (f.endswith(".aar") or f.endswith(".jar")):
            continue
        path = os.path.join(root, f)
        rel = os.path.relpath(path, repo)
        segs = rel.split(os.sep)
        # .../group/path/artifact/version/artifact-version.ext
        version = segs[-2]
        artifact = segs[-3]
        group = ".".join(segs[:-3])
        typ = "aar" if f.endswith(".aar") else "jar"
        key = (group, artifact)
        if key not in best or vkey(version) > vkey(best[key][0]):
            best[key] = (version, typ, path)

with open(os.path.join(build, "artifacts.txt"), "w") as fh:
    for (g, a) in sorted(best):
        v, t, p = best[(g, a)]
        fh.write(f"{g}:{a}:{v}:{t}:{p}\n")
        print(f"  {g}:{a}:{v} [{t}]")
print(f"selected {len(best)} artifacts")
PYEOF

echo "=== 3. extract AARs, collect classes jars ==="
CP_JARS=()
AAR_PKGS=()
FLAT_FILES=()
while IFS=: read -r g a v t p; do
  if [ "$t" = "aar" ]; then
    dest="$BUILD/aars/$a-$v"
    mkdir -p "$dest"
    unzip -q -o "$p" -d "$dest"
    if [ -f "$dest/classes.jar" ]; then CP_JARS+=("$dest/classes.jar"); fi
    if [ -d "$dest/res" ] && [ -n "$(ls -A "$dest/res" 2>/dev/null)" ]; then
      pkg=$(grep -o 'package="[^"]*"' "$dest/AndroidManifest.xml" | head -1 | cut -d'"' -f2)
      if [ -n "$pkg" ]; then AAR_PKGS+=("$pkg"); fi
      # compile this AAR's resources into its OWN dir: different AARs have
      # same-named files (values.xml, values-v21.xml, ...) which would
      # overwrite each other in a shared output dir.
      mkdir -p "$BUILD/compiled/$a-$v"
      find "$dest/res" -type f > "$BUILD/aars/$a-$v-files.txt"
      "$BT/aapt2" compile $(cat "$BUILD/aars/$a-$v-files.txt" | tr '\n' ' ') -o "$BUILD/compiled/$a-$v"
    fi
  else
    CP_JARS+=("$p")
  fi
done < "$BUILD/artifacts.txt"
echo "aar packages: ${AAR_PKGS[*]}"
echo "classpath jars: ${#CP_JARS[@]}"

echo "=== 4. compile app resources ==="
find "$APP/app/src/main/res" -type f > "$BUILD/app-res-files.txt"
mkdir -p "$BUILD/compiled/app"
"$BT/aapt2" compile $(cat "$BUILD/app-res-files.txt" | tr '\n' ' ') -o "$BUILD/compiled/app"

echo "=== 5. build manifest with package name ==="
sed 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android">|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.kristian.deepchatai">|' \
  "$APP/app/src/main/AndroidManifest.xml" > "$BUILD/AndroidManifest.xml"

echo "=== 6. aapt2 link ==="
EXTRA_PKGS=()
for pkg in "${AAR_PKGS[@]}"; do EXTRA_PKGS+=(--extra-packages "$pkg"); done
FLAT_ARGS=()
# AAR resources first (sorted), app resources last so they win overlays.
for f in $(find "$BUILD/compiled" -name "*.flat" -not -path "*/app/*" | sort); do FLAT_ARGS+=(-R "$f"); done
for f in $(find "$BUILD/compiled/app" -name "*.flat" | sort); do FLAT_ARGS+=(-R "$f"); done
"$BT/aapt2" link -o "$BUILD/app-unaligned.apk" \
  --manifest "$BUILD/AndroidManifest.xml" \
  -I "$ANDROID_JAR" \
  --java "$BUILD/gen" \
  --auto-add-overlay \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code 10 --version-name 4.0 \
  "${EXTRA_PKGS[@]}" \
  "${FLAT_ARGS[@]}"
echo "link OK"
find "$BUILD/gen" -name "R.java" | head -20

echo "=== 7a. javac R.java (kotlinc CLI does not accept .java sources) ==="
CP="$ANDROID_JAR:$(IFS=:; echo "${CP_JARS[*]}")"
javac -encoding UTF-8 -cp "$CP" -d "$BUILD/classes" $(find "$BUILD/gen" -name "*.java")
echo "R classes compiled: $(find "$BUILD/classes" -name "R*.class" | wc -l)"

echo "=== 7b. kotlinc (all .kt sources) ==="
"$KOTLINC/bin/kotlinc" -jvm-target 1.8 -cp "$CP:$BUILD/classes" -d "$BUILD/classes" \
  $(find "$APP/app/src/main/java" -name "*.kt")
echo "kotlinc OK, classes:"
find "$BUILD/classes" -name "*.class" | wc -l

echo "=== 7c. drop non-class files (d8 rejects .kotlin_module) ==="
find "$BUILD/classes" -type f ! -name "*.class" -delete

echo "=== 8. d8 -> dex ==="
# d8 rejects a raw directory of .class files here; jar them first.
(cd "$BUILD/classes" && jar cf "$BUILD/classes.jar" .)
# R8 8.2.2-dev NPEs on MethodParameters with a null (synthetic) parameter
# name; strip that attribute from every input jar first (it is optional
# reflection metadata only). Use a cleaned copy of the Kotlin stdlib.
cp "$KOTLINC/lib/kotlin-stdlib.jar" "$BUILD/kotlin-stdlib.jar"
python3 ~/workspace/android-build/strip_method_params.py \
  "$BUILD/classes.jar" "$BUILD/kotlin-stdlib.jar" "${CP_JARS[@]}" > /tmp/strip.log 2>&1
grep -c stripped /tmp/strip.log | xargs echo "jars stripped:"
"$BT/d8" --min-api 24 --lib "$ANDROID_JAR" --output "$BUILD/dex" \
  "$BUILD/classes.jar" "${CP_JARS[@]}" "$BUILD/kotlin-stdlib.jar"
ls -lh "$BUILD/dex/"

echo "=== 9. add dex, align, sign ==="
cd "$BUILD/dex" && zip -q "$BUILD/app-unaligned.apk" classes*.dex && cd -
"$BT/zipalign" -f -p 4 "$BUILD/app-unaligned.apk" "$BUILD/app-aligned.apk"
if [ ! -f "$APP/debug.keystore" ]; then
  keytool -genkeypair -keystore "$APP/debug.keystore" -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" 2>/dev/null
fi
"$BT/apksigner" sign --ks "$APP/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$BUILD/app-debug.apk" "$BUILD/app-aligned.apk"
"$BT/apksigner" verify --verbose "$BUILD/app-debug.apk"
echo "=== 10. verify ==="
"$BT/aapt2" dump badging "$BUILD/app-debug.apk" | head -12
ls -lh "$BUILD/app-debug.apk"
echo "MANUAL_BUILD_DONE"
