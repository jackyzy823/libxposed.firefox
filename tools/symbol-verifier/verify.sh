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

if ! command -v java >/dev/null 2>&1; then
  echo "ERROR: 'java' (JDK 21+) is required but was not found in PATH." >&2
  exit 1
fi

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

# Check host build prerequisites only when DexKit is not already built. Never install anything
# automatically; print what is missing and let the user install it themselves.
check_host_build_deps() {
  src_dir=$1
  missing=""

  if [ ! -d "$src_dir/.git" ] && ! command -v git >/dev/null 2>&1; then
    missing="$missing git"
  fi
  if ! command -v cmake >/dev/null 2>&1; then
    missing="$missing cmake"
  fi
  if ! command -v ninja >/dev/null 2>&1; then
    missing="$missing ninja"
  fi

  cxx=${CXX:-""}
  if [ -z "$cxx" ]; then
    for candidate in c++ g++ clang++; do
      if command -v "$candidate" >/dev/null 2>&1; then
        cxx=$candidate
        break
      fi
    done
  fi

  if [ -z "$cxx" ] || ! command -v "$cxx" >/dev/null 2>&1; then
    missing="$missing c++-compiler"
  else
    if ! printf 'int main() { return 0; }\n' | "$cxx" -std=c++20 -x c++ - -o /dev/null >/dev/null 2>&1; then
      missing="$missing c++20-support"
    fi
    if ! printf '#include <zlib.h>\nint main() { return zlibVersion() == 0; }\n' | "$cxx" -x c++ - -lz -o /dev/null >/dev/null 2>&1; then
      missing="$missing zlib-dev"
    fi
  fi

  sdk_dir=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-""}}
  if [ -z "$sdk_dir" ] && [ ! -f "$src_dir/local.properties" ]; then
    missing="$missing android-sdk"
  fi

  if [ -z "$missing" ]; then
    return 0
  fi

  echo "ERROR: Missing dependencies required to build DexKit on the host:" >&2
  for dep in $missing; do
    case "$dep" in
      git) echo "  - git (to clone LuckyPray/DexKit)" >&2 ;;
      cmake) echo "  - cmake (DexKit native build generator)" >&2 ;;
      ninja) echo "  - ninja (DexKit's CMake build uses the Ninja generator)" >&2 ;;
      c++-compiler) echo "  - C++ compiler (g++ or clang++)" >&2 ;;
      c++20-support) echo "  - C++20-capable compiler (DexKit Core requires -std=c++20; upgrade GCC/Clang)" >&2 ;;
      zlib-dev) echo "  - zlib development headers and library (zlib.h and -lz, used by DexKit's ZIP/DEX reader)" >&2 ;;
      android-sdk) echo "  - Android SDK path (DexKit's root Gradle build configures :dexkit-android even for :dexkit:jar)" >&2 ;;
    esac
  done

  need_git=0; need_cmake=0; need_ninja=0; need_cxx=0; need_zlib=0
  for dep in $missing; do
    case "$dep" in
      git) need_git=1 ;;
      cmake) need_cmake=1 ;;
      ninja) need_ninja=1 ;;
      c++-compiler|c++20-support) need_cxx=1 ;;
      zlib-dev) need_zlib=1 ;;
    esac
  done

  if [ $((need_git + need_cmake + need_ninja + need_cxx + need_zlib)) -gt 0 ]; then
    pkgs=""
    if [ "$(uname -s)" = "Darwin" ]; then
      [ "$need_git" -eq 1 ] && pkgs="$pkgs git"
      [ "$need_cmake" -eq 1 ] && pkgs="$pkgs cmake"
      [ "$need_ninja" -eq 1 ] && pkgs="$pkgs ninja"
      [ "$need_cxx$need_zlib" != "00" ] && pkgs="$pkgs llvm zlib"
      echo "" >&2
      echo "Please install the missing packages manually, then re-run this script:" >&2
      echo "  brew install$pkgs" >&2
      if [ "$need_cxx" -eq 1 ] || [ "$need_zlib" -eq 1 ]; then
        echo "  xcode-select --install   # alternatively provides clang++ and zlib headers" >&2
      fi
    else
      [ "$need_git" -eq 1 ] && pkgs="$pkgs git"
      [ "$need_cmake" -eq 1 ] && pkgs="$pkgs cmake"
      if [ "$need_ninja" -eq 1 ]; then
        if command -v apt-get >/dev/null 2>&1 || command -v dnf >/dev/null 2>&1; then
          pkgs="$pkgs ninja-build"
        else
          pkgs="$pkgs ninja"
        fi
      fi
      if [ "$need_cxx" -eq 1 ]; then
        if [ -f /etc/alpine-release ] || command -v apt-get >/dev/null 2>&1; then pkgs="$pkgs g++"
        elif command -v pacman >/dev/null 2>&1; then pkgs="$pkgs gcc"
        else pkgs="$pkgs gcc-c++"
        fi
        pkgs="$pkgs make"
      fi
      if [ "$need_zlib" -eq 1 ]; then
        if [ -f /etc/alpine-release ]; then pkgs="$pkgs zlib-dev linux-headers"
        elif command -v apt-get >/dev/null 2>&1; then pkgs="$pkgs zlib1g-dev"
        elif command -v dnf >/dev/null 2>&1; then pkgs="$pkgs zlib-devel"
        else pkgs="$pkgs zlib"
        fi
      fi
      echo "" >&2
      echo "Please install the missing packages manually, then re-run this script:" >&2
      if [ -f /etc/alpine-release ]; then echo "  apk add$pkgs" >&2
      elif command -v apt-get >/dev/null 2>&1; then echo "  sudo apt-get install$pkgs" >&2
      elif command -v dnf >/dev/null 2>&1; then echo "  sudo dnf install$pkgs" >&2
      elif command -v pacman >/dev/null 2>&1; then echo "  sudo pacman -S$pkgs" >&2
      else echo "  Install:$pkgs" >&2
      fi
    fi
  fi

  case " $missing " in
    *" android-sdk "*)
      echo "" >&2
      echo "Set ANDROID_HOME to your Android SDK directory (or create $src_dir/local.properties with sdk.dir=...):" >&2
      echo "  export ANDROID_HOME=/path/to/Android/Sdk" >&2
      ;;
  esac

  echo "" >&2
  echo "Alternatively, point DEXKIT_JAR and DEXKIT_NATIVE_DIR to a prebuilt DexKit host library." >&2
  return 1
}

if [ -z "$DEXKIT_JAR" ] || [ ! -f "$DEXKIT_JAR" ] || [ -z "$DEXKIT_NATIVE_DIR" ] || [ ! -f "$DEXKIT_NATIVE_DIR/$LIB_NAME" ]; then
  BOOTSTRAP_DIR="$SCRIPT_DIR/build/dexkit-host"
  SRC_DIR="$BOOTSTRAP_DIR/src"
  check_host_build_deps "$SRC_DIR"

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
