# Fenix Symbol Verifier (Host-Side)

Verifies that the module's DexKit obfuscation workaround resolves the **correct** classes, methods,
and fields on any Firefox for Android (Fenix) APK — including future releases.

It compiles the **exact same** [`FenixDexQueries.kt`](../../app/src/main/java/io/github/libxposed/firefox/FenixDexQueries.kt)
used by the Android module (no duplicated query logic) and runs it on the host JVM via DexKit.

## How it confirms correctness

1. **Structural invariants (always run, works with `--offline`)**
   - Every expected symbol resolves uniquely (with R8 inlining/merging fallbacks).
   - Field types, method signatures, `public static` modifiers, `copy$default` trailing mask counts,
     `Action` interface hierarchy, and the `RemoveAllPrivateTabsAction` singleton read by
     `AbstractPrivateNotificationService.onTaskRemoved` are checked.

2. **R8 mapping ground truth (automatic via Mozilla Taskcluster)**
   - Reads `r8.pg_map_hash` from the APK's `assets/build-metadata.properties`.
   - Extracts Gecko's 14-digit build ID (`mzbldid`) from `lib/<abi>/libxul.so`.
   - Looks up the exact build via Taskcluster's index:
     `gecko.v2.<branch>.pushdate.<yyyy>.<mm>.<dd>.<buildId>.mobile.fenix-<channel>`
     (falling back to `gecko.v2.<branch>.latest.mobile.fenix-<channel>`), following the
     `signing-apk-fenix-*` task to its `build-apk-fenix-*` dependency.
   - Streams `public/build/mapping.txt` (gzip-compressed on the wire) and verifies its
     `# pg_map_hash: SHA-256` header matches the APK's `r8.pg_map_hash` before trusting any entry.
     Mismatched candidate builds are aborted after the first few lines.
   - Parses R8 v2.x mapping entries (including inline frames and classes merged into unrelated
     hosts, e.g. `BrowserStateWriter.write` merged into Lottie classes) and checks that every
     resolved obfuscated class, field, and method maps back to its expected original name and
     residual JVM signature.

## Requirements

- JDK 21+ (`java` in `PATH`) and POSIX `sh`
- `DEXKIT_JAR` + `DEXKIT_NATIVE_DIR` pointing to a host-built DexKit 2.x (`:dexkit:jar`), or a
  prebuilt copy inside the `libxposed.firefox` project tree.

All paths are resolved relative to the `libxposed.firefox` project root (no parent-workspace
assumptions). `verify.sh` looks for DexKit in this order:

1. Explicit `DEXKIT_JAR` / `DEXKIT_NATIVE_DIR` environment overrides (authoritative: setting only
   `DEXKIT_JAR` also checks its directory and sibling `../library/` for `libdexkit.so`; setting
   only `DEXKIT_NATIVE_DIR` expects `dexkit.jar` inside it).
2. `tools/symbol-verifier/build/dexkit-host/` (previously bootstrapped copy).
3. `DexKit/dexkit/build/` inside the `libxposed.firefox` project root (optional local checkout,
   gitignored).

`JAVA_HOME` is derived automatically from `java` on `PATH` (or `/usr/libexec/java_home` on macOS)
when unset, so CMake's `FindJNI` can locate `jni.h`.

If DexKit is not already built, `verify.sh` runs a preflight check before cloning/building into
`tools/symbol-verifier/build/dexkit-host` and reports anything missing **without installing or downloading packages**:

- JDK development headers (`jni.h`; set `JAVA_HOME` to a full JDK 21+ if missing)
- `git` (only if DexKit has not been cloned yet)
- `cmake`
- `ninja` (DexKit's CMake build uses the Ninja generator)
- A C++20-capable compiler (`c++`, `g++`, or `clang++`)
- `zlib` development headers and library (`zlib.h` and `-lz`, probed via the compiler)

No Android SDK or NDK is needed: DexKit is built with `:dexkit:jar --configure-on-demand`, which
skips configuring `:dexkit-android` (the subproject that otherwise requires an SDK/NDK at
configuration time).

When anything is missing, the script prints the exact items plus the package-manager command
(`apt-get`, `dnf`, `pacman`, `apk`, or `brew`) for you to run manually, then exits.

## Usage

```sh
./verify.sh <apk-path-or-url> [<apk-path-or-url> ...]
```

Example (release, beta, and nightly):

```sh
./verify.sh \
  "https://archive.mozilla.org/pub/fenix/releases/162.0/android/fenix-162.0-android-arm64-v8a/fenix-162.0.multi.android-arm64-v8a.apk" \
  "https://archive.mozilla.org/pub/fenix/releases/163.0b3/android/fenix-163.0b3-android-arm64-v8a/fenix-163.0b3.multi.android-arm64-v8a.apk" \
  "https://archive.mozilla.org/pub/fenix/nightly/2026/12/2026-12-12-09-16-10-fenix-164.0a1-android-arm64-v8a/fenix-164.0a1.multi.android-arm64-v8a.apk"
```

Options:

- `--mapping <file>` — verify against a local `mapping.txt` instead of querying Taskcluster
- `--offline` — skip network mapping lookup (structural checks only)
- `--json` — print a machine-readable JSON report
- `--cache-dir <dir>` — directory for caching downloaded APKs (default: `build/verify-cache`)

Exit code is `0` only when all checks pass for all APKs; `1` otherwise (suitable for CI or
pre-release checks).
