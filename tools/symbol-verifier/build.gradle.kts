plugins {
  kotlin("jvm") version "2.1.0"
  application
}

group = "io.github.libxposed.firefox"
version = "1.0"

// Resolve DexKit strictly within the libxposed.firefox project tree (or explicit overrides).
val dexkitJarFile: File =
    (findProperty("dexkitJar") as String?)?.let { file(it) }
        ?: System.getenv("DEXKIT_JAR")?.let { file(it) }
        ?: listOf(
            rootDir.resolve("build/dexkit-host/dexkit.jar"),
            rootDir.resolve("../../DexKit/dexkit/build/libs/dexkit.jar"),
        ).firstOrNull { it.isFile }
        ?: rootDir.resolve("build/dexkit-host/dexkit.jar")

if (!dexkitJarFile.isFile) {
  throw GradleException(
      "DexKit JVM jar not found at ${dexkitJarFile.path}. Run ./verify.sh to bootstrap DexKit " +
          "into tools/symbol-verifier/build/dexkit-host, or pass -PdexkitJar=/path/to/dexkit.jar."
  )
}

val dexkitNativeDir: String =
    System.getenv("DEXKIT_NATIVE_DIR")
        ?: listOf(
            rootDir.resolve("build/dexkit-host"),
            rootDir.resolve("../../DexKit/dexkit/build/library"),
        ).firstOrNull { it.isDirectory }?.path
        ?: rootDir.resolve("build/dexkit-host").path

sourceSets.main {
  kotlin {
    // Compile the exact same DexKit query source used by the Android module.
    srcDir("../../app/src/main/java")
    include("io/github/libxposed/firefox/verifier/**")
    include("io/github/libxposed/firefox/FenixDexQueries.kt")
  }
}

dependencies {
  implementation(files(dexkitJarFile))
  implementation("com.google.flatbuffers:flatbuffers-java:23.5.26")
  implementation("com.google.code.gson:gson:2.11.0")
}

application {
  mainClass.set("io.github.libxposed.firefox.verifier.VerifyMainKt")
}

kotlin {
  jvmToolchain(21)
}

tasks.withType<JavaExec>().configureEach {
  systemProperty("java.library.path", dexkitNativeDir)
}
