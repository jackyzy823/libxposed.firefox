#!/usr/bin/env sh
# Host-side verifier for Fenix DexKit symbol resolution.
#
# Bootstraps DexKit's host JVM library (auto-detecting an existing checkout/build when present),
# compiles the verifier together with the Android module's shared FenixDexQueries.kt, and runs it.
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROJECT_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd)
WORKSPACE_ROOT=$(CDPATH= cd -- "$PROJECT_ROOT/.." && pwd)

case "$(uname -s)" in
  Darwin*) LIB_NAME="libdexkit.dylib" ;;
  *) LIB_NAME="libdexkit.so" ;;
esac

DEXKIT_JAR=${DEXKIT_JAR:-""}
DEXKIT_NATIVE_DIR=${DEXKIT_NATIVE_DIR:-""}

if [ -z "$DEXKIT_JAR" ] || [ -z "$DEXKIT_NATIVE_DIR" ]; then
  for candidate in "$WORKSPACE_ROOT/DexKit" "$PROJECT_ROOT/DexKit" "$HOME/DexKit"; do
    if [ -f "$candidate/dexkit/build/libs/dexkit.jar" ] && [ -f "$candidate/dexkit/build/library/$LIB_NAME" ]; then
      DEXKIT_JAR="$candidate/dexkit/build/libs/dexkit.jar"
      DEXKIT_NATIVE_DIR="$candidate/dexkit/build/library"
      break
    fi
  done
fi

if [ -z "$DEXKIT_JAR" ] || [ ! -f "$DEXKIT_JAR" ] || [ -z "$DEXKIT_NATIVE_DIR" ] || [ ! -f "$DEXKIT_NATIVE_DIR/$LIB_NAME" ]; then
  BOOTSTRAP_DIR="$SCRIPT_DIR/build/dexkit-host"
  SRC_DIR="$BOOTSTRAP_DIR/src"
  echo "Host DexKit build not found; bootstrapping into $BOOTSTRAP_DIR ..."
  mkdir -p "$BOOTSTRAP_DIR"
  if [ ! -d "$SRC_DIR/.git" ]; then
    git clone --depth 1 https://github.com/LuckyPray/DexKit.git "$SRC_DIR"
  fi
  (
    cd "$SRC_DIR"
    sh gradlew :dexkit:jar --no-daemon
  )
  cp "$SRC_DIR/dexkit/build/libs/dexkit.jar" "$BOOTSTRAP_DIR/dexkit.jar"
  cp "$SRC_DIR/dexkit/build/library/$LIB_NAME" "$BOOTSTRAP_DIR/$LIB_NAME"
  DEXKIT_JAR="$BOOTSTRAP_DIR/dexkit.jar"
  DEXKIT_NATIVE_DIR="$BOOTSTRAP_DIR"
fi

export DEXKIT_JAR DEXKIT_NATIVE_DIR
echo "Using DexKit jar: $DEXKIT_JAR"
echo "Using DexKit native dir: $DEXKIT_NATIVE_DIR"

GRADLEW="$PROJECT_ROOT/gradlew"
if [ ! -f "$GRADLEW" ]; then
  GRADLEW="gradlew"
fi

sh "$GRADLEW" -p "$SCRIPT_DIR" -PdexkitJar="$DEXKIT_JAR" installDist --quiet

exec java -Djava.library.path="$DEXKIT_NATIVE_DIR" \
  -cp "$SCRIPT_DIR/build/install/fenix-symbol-verifier/lib/*" \
  io.github.libxposed.firefox.verifier.VerifyMainKt "$@"
