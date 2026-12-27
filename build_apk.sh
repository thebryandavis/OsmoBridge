#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT_DIR"

# Prefer OpenJDK 17/20/21 over newer JDKs for Android CLI tooling compatibility
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/javac" ]] || \
   [[ "$("${JAVA_HOME}/bin/javac" -version 2>&1)" =~ ^javac\ 2[5-9] ]]; then
  for candidate in \
    "${HOME}"/Library/Java/JavaVirtualMachines/openjdk-21*/Contents/Home \
    "${HOME}"/Library/Java/JavaVirtualMachines/openjdk-20*/Contents/Home \
    "${HOME}"/Library/Java/JavaVirtualMachines/openjdk-17*/Contents/Home \
    "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" \
    "/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" \
    "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" \
    "/usr/lib/jvm/java-21-openjdk-amd64" \
    "/usr/lib/jvm/java-17-openjdk-amd64"; do
    if [[ -x "${candidate}/bin/javac" ]]; then
      JAVA_HOME="$candidate"
      break
    fi
  done
  if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/javac" ]] && [[ -x "/usr/libexec/java_home" ]]; then
    for ver in 21 20 17; do
      detected="$(/usr/libexec/java_home -v "${ver}" 2>/dev/null || true)"
      if [[ -n "${detected}" && -x "${detected}/bin/javac" ]]; then
        JAVA_HOME="${detected}"
        break
      fi
    done
  fi
fi
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/javac" ]]; then
  echo "ERROR: Could not locate a compatible JDK (17/20/21)." >&2
  exit 1
fi
export JAVA_HOME
export PATH="${JAVA_HOME}/bin:${PATH}"

# Locate Android SDK
SDK_ROOT=""
for candidate in \
  "${ANDROID_HOME:-}" \
  "${ANDROID_SDK_ROOT:-}" \
  "/opt/homebrew/share/android-commandlinetools" \
  "${HOME}/Library/Android/sdk" \
  "${HOME}/Android/Sdk"; do
  if [[ -n "$candidate" && -d "${candidate}/build-tools" && -d "${candidate}/platforms" ]]; then
    SDK_ROOT="$candidate"
    break
  fi
done
if [[ -z "$SDK_ROOT" ]]; then
  echo "ERROR: Android SDK not found (checked ANDROID_HOME, ANDROID_SDK_ROOT, Homebrew, ~/Library/Android/sdk)." >&2
  exit 1
fi

BUILD_TOOLS="$(ls -1 "${SDK_ROOT}/build-tools" | sort -V | tail -n 1)"
PLATFORM_DIR="$(ls -1 "${SDK_ROOT}/platforms" | sort -V | tail -n 1)"
ANDROID_JAR="${SDK_ROOT}/platforms/${PLATFORM_DIR}/android.jar"
BT="${SDK_ROOT}/build-tools/${BUILD_TOOLS}"

echo "Using JAVA_HOME=${JAVA_HOME}"
echo "Using SDK_ROOT=${SDK_ROOT} (${PLATFORM_DIR}, build-tools ${BUILD_TOOLS})"

BUILD_DIR="${ROOT_DIR}/build"
rm -rf "${BUILD_DIR}/gen" "${BUILD_DIR}/obj" "${BUILD_DIR}/dex" "${BUILD_DIR}/res.zip" \
       "${BUILD_DIR}/unaligned.apk" "${BUILD_DIR}/aligned.apk" "${BUILD_DIR}/OsmoBridge-debug.apk"
mkdir -p "${BUILD_DIR}/gen" "${BUILD_DIR}/obj" "${BUILD_DIR}/dex"

# 1. Compile resources with aapt2
"${BT}/aapt2" compile --dir "${ROOT_DIR}/res" -o "${BUILD_DIR}/res.zip"

# 2. Link resources + manifest and generate R.java
"${BT}/aapt2" link \
  -I "${ANDROID_JAR}" \
  --manifest "${ROOT_DIR}/AndroidManifest.xml" \
  --java "${BUILD_DIR}/gen" \
  -o "${BUILD_DIR}/unaligned.apk" \
  "${BUILD_DIR}/res.zip"

# 3. Compile Java sources targeting Java 11 bytecode (bash 3.2 compatible)
JAVA_FILES=()
while IFS= read -r f; do
  JAVA_FILES+=("$f")
done < <(find "${ROOT_DIR}/src" "${BUILD_DIR}/gen" -name "*.java" | sort)
javac --release 11 \
  -classpath "${ANDROID_JAR}" \
  -d "${BUILD_DIR}/obj" \
  "${JAVA_FILES[@]}"

# 4. Dex with d8
CLASS_FILES=()
while IFS= read -r f; do
  CLASS_FILES+=("$f")
done < <(find "${BUILD_DIR}/obj" -name "*.class" | sort)
"${BT}/d8" \
  --release \
  --min-api 29 \
  --lib "${ANDROID_JAR}" \
  --output "${BUILD_DIR}/dex" \
  "${CLASS_FILES[@]}"

# 5. Package classes.dex into APK
zip -j -q "${BUILD_DIR}/unaligned.apk" "${BUILD_DIR}/dex/classes.dex"

# 6. Align APK
"${BT}/zipalign" -f -p 4 "${BUILD_DIR}/unaligned.apk" "${BUILD_DIR}/aligned.apk"

# 7. Generate debug.keystore on first run and sign APK
KEYSTORE="${ROOT_DIR}/debug.keystore"
if [[ ! -f "${KEYSTORE}" ]]; then
  echo "Generating debug.keystore..."
  keytool -genkeypair -v \
    -keystore "${KEYSTORE}" \
    -storepass android \
    -alias androiddebugkey \
    -keypass android \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=OsmoBridge Debug,O=Local,C=US" >/dev/null 2>&1
fi

OUT_APK="${BUILD_DIR}/OsmoBridge-debug.apk"
"${BT}/apksigner" sign \
  --ks "${KEYSTORE}" \
  --ks-pass pass:android \
  --ks-key-alias androiddebugkey \
  --key-pass pass:android \
  --out "${OUT_APK}" \
  "${BUILD_DIR}/aligned.apk"

# 8. Verify signature
"${BT}/apksigner" verify "${OUT_APK}"

BYTES="$(wc -c < "${OUT_APK}" | tr -d ' ')"
KB="$(awk "BEGIN { printf \"%.1f\", ${BYTES}/1024 }")"
echo "BUILD OK: ${OUT_APK} (${BYTES} bytes / ${KB} KB)"
