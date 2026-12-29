#!/bin/bash
# Compiles the app on the host with the tree's Kotlin compiler and Compose plugin, against the
# prebuilt androidx jars and the framework, connectivity, bluetooth, coroutines, protobuf-lite and
# ukey2_jni jars of a previous build (out/soong/.intermediates). The Nearby protos are generated
# with the tree's aprotoc from external/nearby. A quick check before a full build; it builds no APK.
# Only run it when building is allowed.
#   tools/typecheck.sh [WORK_DIR]
set -e
HERE=$(cd "$(dirname "$0")/.." && pwd)
TOP=${ANDROID_BUILD_TOP:-$(cd "$HERE/../../.." && pwd)}
WORK=${1:-$HERE/build/typecheck}
NEARBY=${NEARBY_DIR:-$TOP/external/nearby}
M=$TOP/prebuilts/sdk/current/androidx/m2repository/androidx
INTER=$TOP/out/soong/.intermediates
rm -rf "$WORK" && mkdir -p "$WORK/libs" "$WORK/gen" "$WORK/proto"

for a in $(cd "$M" && ls -d compose/*/* lifecycle/* activity/* savedstate/* navigationevent/* core/core \
           collection/collection-jvm annotation/annotation-jvm annotation/annotation-experimental); do
  v=$(ls "$M/$a" | sort -V | tail -1)
  for f in "$M/$a/$v"/*; do
    case "$f" in
      *sources*) ;;
      *.aar) unzip -p "$f" classes.jar > "$WORK/libs/$(echo "$a" | tr / _).jar" 2>/dev/null || true ;;
      *.jar) cp "$f" "$WORK/libs/" ;;
    esac
  done
done

# The lite Java classes of the Nearby frames, as external/nearby/Android.bp builds them.
"$TOP/out/host/linux-x86/bin/aprotoc" --java_out=lite:"$WORK/proto" \
  -I "$NEARBY" -I "$TOP/external/protobuf/src" -I "$TOP/external/protobuf/java" \
  "$NEARBY/connections/implementation/proto/offline_wire_formats.proto" \
  "$NEARBY/proto/sharing_enums.proto" \
  "$NEARBY/sharing/proto/wire_format.proto" \
  "$TOP/external/protobuf/src/google/protobuf/timestamp.proto"

# R with every resource name the code may use.
python3 - "$HERE/res" "$WORK/gen/R.kt" <<'PY'
import os, sys, xml.etree.ElementTree as ET
res, out = sys.argv[1], sys.argv[2]
kinds = {}
for e in ET.parse(os.path.join(res, "values/strings.xml")).getroot():
    kind = {"string": "string", "plurals": "plurals"}.get(e.tag)
    if kind: kinds.setdefault(kind, []).append(e.get("name"))
for d in os.listdir(res):
    kind = d.split("-")[0]
    if kind in ("drawable", "mipmap", "xml"):
        kinds.setdefault(kind, []).extend(f.rsplit(".", 1)[0] for f in os.listdir(os.path.join(res, d)))
n = 0
body = []
for kind, names in kinds.items():
    lines = []
    for name in sorted(set(names)):
        n += 1
        lines.append(f"        const val {name} = {n}")
    body.append(f"    object {kind} {{\n" + "\n".join(lines) + "\n    }")
open(out, "w").write("package org.lineageos.pcquickshare\n\nobject R {\n" + "\n".join(body) + "\n}\n")
PY

CP=$(ls "$WORK"/libs/*.jar | tr '\n' ':')
CP=$CP$INTER/external/kotlinx.coroutines/kotlinx_coroutines/linux_glibc_common/combined/kotlinx_coroutines.jar
CP=$CP:$INTER/frameworks/base/framework-minus-apex/android_common/combined/framework.jar
CP=$CP:$(ls "$INTER"/libcore/core-libart/android_common*/combined/core-libart.jar | head -1)
CP=$CP:$INTER/external/protobuf/libprotobuf-java-lite/android_common/javac/libprotobuf-java-lite.jar
CP=$CP:$INTER/external/rust/beto-rust/nearby/ukey2_jni/android_common/javac/ukey2_jni.jar
CP=$CP:$(ls "$INTER"/external/jsr305/jsr305/android_common*/javac/jsr305.jar | head -1)
# NsdManager, ConnectivityManager and BluetoothLeAdvertiser live in their mainline modules.
CP=$CP:$INTER/packages/modules/Connectivity/framework/framework-connectivity.impl/android_common/combined/framework-connectivity.jar
CP=$CP:$INTER/packages/modules/Connectivity/framework-t/framework-connectivity-t.impl/android_common/turbine-combined/framework-connectivity-t.jar
CP=$CP:$INTER/packages/modules/Wifi/framework/framework-wifi.impl/android_common/turbine-combined/framework-wifi.jar
CP=$CP:$INTER/packages/modules/Bluetooth/framework/framework-bluetooth.impl/android_common/turbine-combined/framework-bluetooth.jar
CP=$CP:$INTER/packages/providers/MediaProvider/apex/framework/framework-mediaprovider.impl/android_common/turbine-combined/framework-mediaprovider.jar

# The generated protos are Java: compile them first, then the Kotlin sources against them.
mkdir -p "$WORK/proto-classes"
find "$WORK/proto" -name '*.java' > "$WORK/proto-sources.txt"
nice -n 19 javac -nowarn -d "$WORK/proto-classes" -cp "$CP" @"$WORK/proto-sources.txt"
JAVA_OPTS="-Xmx1536m" nice -n 19 "$TOP/external/kotlinc/bin/kotlinc" -no-reflect -jvm-target 21 \
  -Xplugin="$TOP/external/kotlinc/lib/compose-compiler-plugin.jar" \
  -cp "$CP:$WORK/proto-classes" -d "$WORK/out" "$HERE/src" "$WORK/gen"
echo "typecheck: ok"
